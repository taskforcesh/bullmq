# Architecture

## Modules

The Maven reactor under `java/` contains six modules:

| Module | Responsibility |
|--------|----------------|
| `bullmq-core` | Public queue/worker API, backend abstraction, Redis/Lua implementation, serialization, flows, schedulers, events and lock management |
| `bullmq-spring-boot-starter` | Spring Boot 3 auto-configuration, lifecycle management, annotations, metrics and tracing |
| `bullmq-test-support` | Testcontainers Redis fixture (`RedisTestContainer`, `RedisTestBase`) |
| `bullmq-test-fixtures` | Test helpers (`TestQueue`, `TestWorker`, `TestQueueEvents`) |
| `bullmq-bom` | Bill of Materials for the BullMQ modules and their dependencies |
| Parent POM | Dependency management, compiler settings, Surefire/Failsafe, JaCoCo, Checkstyle, Spotless and Enforcer rules |

`bullmq-core` has no Spring dependency. The Spring starter and test modules depend on the core
through the reactor; consumers can import the BOM to align versions.

## Core layers

```text
Queue / Worker / Job / FlowProducer / JobScheduler / QueueEvents
                          │
                          ▼
                     IQueueBackend
                          │
                          ▼
              RedisBackend (bullmq-core)
                          │
          ┌───────────────┴────────────────┐
          ▼                                ▼
LettuceScriptExecutor              RedisConnection
          │                                │
          ▼                                ▼
LuaScriptRegistry ── shared Lua ──► Redis (standalone / Sentinel / Cluster)
```

- **`Queue`** is a facade over `IQueueBackend`. It exposes producer, inspection, maintenance,
  scheduler, deduplication, metrics and relay operations, all returning `CompletionStage`.
- **`IQueueBackend`** decouples the high-level API from Redis. `RedisBackend` implements the
  contract by invoking the shared Lua scripts through `LettuceScriptExecutor`.
- **`Worker`** acquires jobs atomically with `moveToActive`, runs processors concurrently, renews
  locks through `LockManager`, handles retries/backoff, refuses stalled jobs and promotes due
  delayed jobs.
- **`Job`** wraps `JobData` and delegates lifecycle transitions (complete, fail, progress, logs,
  delayed/retry, dependencies) to the backend.
- **`FlowProducer`** creates parent/child dependency trees atomically using the shared Lua scripts.
- **`JobScheduler`** manages repeatable jobs and cron/interval scheduling through scheduler scripts
  and `RepeatStrategy`.
- **`QueueEvents`** consumes the queue's Redis event stream with `XREAD BLOCK` on a dedicated
  blocking connection and dispatches events to registered listeners asynchronously.

## Redis protocol and Lua scripts

The Lua scripts are not duplicated in Java. During the `generate-resources` phase, the core module
copies `src/commands/**/*.lua` from the repository root into
`bullmq-core/target/classes/lua/`. `LuaScriptRegistry` scans that classpath directory, expands
`@include` directives, computes SHA1 digests and records the expected key count encoded in each
script filename (for example `moveToActive-11.lua` has 11 keys). `LettuceScriptExecutor` executes
scripts with `EVALSHA` and transparently falls back to `EVAL` after invalidating the registry entry
when Redis replies with `NOSCRIPT`.

`QueueKeys` derives all 19 queue key types from `<prefix>:<name>`, including `active`, `wait`,
`paused`, `delayed`, `prioritized`, `completed`, `failed`, `stalled`, `repeat`, `limiter`, `meta`,
`events`, `pc`, `marker` and `de`. Per-job keys are derived from the queue base key, for example
`<prefix>:<name>:<jobId>` for the job hash and `<prefix>:<name>:<jobId>:lock` for its lock.

## Serialization

- **Job payloads** are stored as JSON strings in the job hash.
- **Job options** use `OptsCodec`, which encodes the MessagePack layout expected by Node.js and C#
  for compatibility with workers in other runtimes, with a JSON path for formats that do not use
  MessagePack. `JsonSerializer` and `MessagePackSerializer` are covered by parity fixtures under
  `bullmq-core/src/test/resources/parity/`.
- **Event entries** are decoded from Redis stream fields into `EventEntry`; listeners receive
  `EventEntry` values with event name, job id, optional name/data/return value/failure reason,
  attempts, delay, progress, cleaned count and deduplication identifiers where present. Event
  types emitted by the Lua scripts carry only their relevant fields, so absent values stay `null`
  or `0`; `added` populates `jobName` from `name`, `progress` populates `progress` from `data`,
  and `returnValue`/`progress` retain the raw stream string (JSON content is not re-parsed).

## Worker execution model

A `Worker` owns four executors:

| Executor | Threads | Purpose |
|----------|---------|---------|
| `fetchExecutor` | Single daemon thread | Runs `processingLoop`, acquires a semaphore slot, fetches the next job and schedules processing |
| `jobExecutor` | Fixed pool sized to `concurrency`, or virtual threads on JDK 21+ | Runs processor completion callbacks and scheduler rescheduling |
| `scheduler` | Two daemon threads | Runs periodic stalled-job checks, delayed-job promotion and lock renewal |
| `LockManager` scheduler | One daemon thread | Renews locks for active jobs before `lockDuration` expires |

The processing loop enforces concurrency with a fair `Semaphore` whose permits equal
`concurrency`. For each fetched job it:

1. Increments `activeJobs` and records the job in `LockManager`.
2. If the job came from a scheduler, asynchronously advances the scheduler for the next iteration.
3. Invokes the processor, wrapping synchronous exceptions as failed futures.
4. On completion, calls `Job.complete`/`fail`/`moveToDelayed`/retry or manual rate-limit handling
   depending on the result or exception type.
5. Releases the semaphore permit only when the slot finishes, including when the completion script
   returns a next job for the same slot.

`LockManager` renews locks periodically and notifies `onLockRenewalFailed` listeners when renewal
fails. Jobs whose locks cannot be renewed are left for stalled recovery by another worker.

### Retries, backoff and rate limiting

- Failure handling checks the job's attempt count. Retries use `Backoffs.calculate` with fixed,
  exponential or custom `BackoffStrategy` implementations, plus optional jitter, or retry
  immediately through the `retryActiveJob` backend method.
- `UnrecoverableException` fails the job without retrying.
- `DelayedException` means the processor already moved the job to a delayed state.
- `RateLimitException` triggers manual rate limiting: the job returns to `wait` without consuming an
  attempt and the worker pauses the queue until the limiter TTL expires. Queue-level limiters are
  evaluated atomically in the `moveToActive` script.

### Stalled recovery and delayed promotion

When `skipStalledCheck` is false, the worker periodically runs `moveStalledJobsToWait` with the
configured `stalledInterval` and `maxStalledCount`. A separate guard loop moves due delayed jobs
back to `wait`. Both loops are disabled during shutdown.

## Flows and schedulers

`FlowProducer` posts a tree of jobs in a single Lua invocation when possible, creating dependencies
between parent and child jobs. Parents begin in `waiting-children` and are moved to `wait` when
their dependencies complete. `Queue.getFlow` reconstructs the dependency graph for inspection.

`JobScheduler` supports fixed intervals (`every`) and cron expressions (`pattern`) with time zone,
start/end dates, immediate execution, offset and maximum job count. `RepeatStrategy` computes next
execution timestamps in Java so the worker can reschedule the next iteration when consuming a job
produced by a scheduler.

## Events

`QueueEvents` opens a dedicated Redis connection for its blocking stream reads, which keeps
`QueueEvents.close()` from interrupting a queue's command connection or a worker's blocking wait.
It starts from `lastEventId` (default `0-0`; `$` can be passed to consume only new events),
advances the stored ID as entries are read, and submits listener callbacks to its event executor.
Listener exceptions, consumer-loop failures and rejected listener submissions are routed to the
configurable error handler (`setErrorHandler`, defaulting to a stack-trace printer) so a failing
listener cannot break consumption. `QueueEvents` is single-use: `start()` after `close()` throws
`IllegalStateException`.

The Spring annotation processor bridges `EventEntry` events to annotated listener methods. When a
listener requires job data or job name that is absent from the stream entry, it fetches the job hash
from Redis with a bounded (two-second) timeout and logs a warning on timeout before invocation;
events that already carry the fields skip the lookup. Listeners share the queue consumer unless
`startFromBeginning = true` registers a dedicated consumer reading from `0-0` and managed by
`SmartLifecycleRegistry`. `BullMQComponentFactory` installs the SLF4J error handler on every
consumer it creates.

## Spring Boot starter

`BullMQAutoConfiguration` and its companion auto-configurations provide:

- `ConnectionOptions`, `IQueueBackend` and `Queue` beans for every configured queue, created through
  `BullMQComponentFactory` so connection and option construction is shared.
- `SmartLifecycleRegistry`, a `SmartLifecycle` that starts queues, event consumers and workers late
  and stops them early so workers drain while the rest of the application is still alive.
- `BullMQAnnotationProcessor`, a `BeanPostProcessor` and `SmartInitializingSingleton` that discovers
  `@BullWorker`, `@BullListener` and `@OnAdded`/`@OnCompleted`/`@OnFailed`/`@OnStalled`/`@OnDelayed`/
  `@OnActive`/`@OnWaiting` methods and registers workers or event listeners.
- `BullMQProcessorDecorator`, which adds MDC keys (`queue`, `jobId`, `workerId`, `attempt`), error
  logging, optional Micrometer timers and optional OpenTelemetry spans around processors.
- `BullMQMetricsAutoConfiguration` and `BullMQTracingAutoConfiguration`, activated when Micrometer
  or OpenTelemetry classes/beans are available.
- `BullMQProperties`, binding `bullmq.*` settings with validation for Redis, queues, worker,
  events and lifecycle.

Shutdown order is workers (drain up to `bullmq.lifecycle.shutdown-timeout`, then cancel tokens and
optionally force-close), event consumers, queues, and finally backends.
