# Operations Guide

## Connection configuration

`ConnectionOptions` configures the Redis connection used by a backend. Supported fields:

| Option | Default | Notes |
|--------|---------|-------|
| `host` / `port` | `localhost` / `6379` | Standalone, Sentinel or Cluster entry point |
| `password` | none | Applied to standalone, Sentinel and Cluster URIs |
| `database` | `0` | Applied to standalone and Cluster node URIs; Redis Cluster only supports database 0 |
| `clientName` | `bullmq-java` | Sent through `CLIENT SETNAME`; failures are ignored for compatibility with proxies |
| `timeout` | 5 seconds | Connection URI timeout; must be positive |
| `useSsl` | `false` | Enables TLS on Redis URIs (including Sentinel) |
| `sentinelMaster` / `sentinelNodes` | none | Enables Sentinel master discovery; both a master name and at least one sentinel node are required, and supplying only one is rejected |
| `clusterNodes` | none | Enables Redis Cluster; takes precedence over standalone/Sentinel settings when non-empty |

`BackendBuilder` translates these fields into Lettuce `RedisURI` values, validates sentinel and
retry settings, and creates command and blocking connections. `QueueEvents` opens a dedicated
blocking connection that inherits the same client options and retry configuration.
`RedisConnection.close()` closes its connections and shuts down the Lettuce client and
`ClientResources`.

### Lettuce client option mapping

`BackendBuilder` maps the connection tuning fields onto Lettuce `ClientOptions` (or
`ClusterClientOptions` for cluster connections):

| `ConnectionOptions` field | Lettuce mapping | Notes |
|---------------------------|-----------------|-------|
| `enableOfflineQueue` | `ClientOptions.disconnectedBehavior` | `true` maps to `ACCEPT_COMMANDS`, `false` to `REJECT_COMMANDS` |
| `enableReadyCheck` | `pingBeforeActivateConnection` | Approximates the Node.js ready check |
| `retryStrategy.retryDelay` | `ClientResources` reconnect delay | Fixed delay between reconnect attempts |
| `retryStrategy.maxRetries` | `autoReconnect` / bounded delay | `0` calls `autoReconnect(false)`, `> 0` treats attempts above the bound as postponed by `2,000,000,000` ms because Lettuce has no reconnect-stop callback; negative values or a non-positive `retryDelay` are rejected |
| `maxRetriesPerRequest` | Not mapped | Only the compatibility default `3` is accepted; any other value makes `BackendBuilder` throw `IllegalArgumentException` and point to `retryStrategy` |

The Spring properties expose `bullmq.redis.enable-offline-queue`, `enable-ready-check`,
`max-retries-per-request` and `bullmq.redis.retry-strategy.max-retries`/`retry-delay`; they convert
to the same core `ConnectionOptions` fields.

### Standalone, Sentinel and Redis Cluster

Standalone connections use one command connection and at most one blocking connection. Sentinel
mode builds a sentinel `RedisURI` with the supplied sentinel nodes; `sentinelMaster` and at least
one `sentinelNode` must be configured together. Supplying only one of them fails fast with
`IllegalArgumentException` instead of falling back to standalone. Cluster mode creates a
`RedisClusterClient` and routes commands through Lettuce's cluster connection; blocking reads for
`QueueEvents` use a dedicated connection.

Sentinel and Cluster configuration paths are covered by builder/unit tests, not by live-topology
integration tests. Validate them in a staging environment before production use.

## Queue and worker tuning

Recommended starting points:

| Setting | Guideline |
|---------|-----------|
| `WorkerOptions.concurrency` | Match downstream resource limits; each permit fetches one job |
| `lockDuration` | Longer than the expected worst-case processing time per job |
| `lockRenewalInterval` | Comfortably less than `lockDuration` (for example one third); lock renewal runs on a scheduler thread |
| `stalledInterval` | Balance detection latency against Redis load; must be meaningful for your job duration |
| `maxStalledCount` | Allow enough retries for transient worker crashes |
| `drainDelay` | Waiting slice when the queue is empty; workers wake immediately on new jobs |
| `maximumRateLimitDelay` | Caps each rate-limit sleep slice so shutdown remains responsive |
| `backoffStrategy` | Custom strategy receives attempt count, backoff type, error and the failed `Job` |

Workers process jobs with `concurrency` permits. If processors return futures, completion callbacks
run on the worker's job executor; keep them non-blocking and avoid blocking the event loop of a
completion stage that needs another stage on the same executor.

### Shutdown semantics

- `worker.close()` marks the worker closing, waits up to 30 seconds for active jobs to finish, lets
  the processing loop stop, then shuts down executors.
- If a job fetch completes while the worker is closing, the worker returns that job to `wait` with
  its lock token (`moveJobFromActiveToWait`) instead of starting processing during shutdown.
- `worker.close(timeout)` waits for the given timeout. Jobs still unfinished may be left active for
  stalled recovery depending on the timeout and executor termination.
- `worker.close(true)` or `close(Duration.ZERO, true)` forces shutdown immediately, closes the Redis
  blocking connection, interrupts executors and leaves active jobs for stalled recovery. Rejected
  task submissions observed while closing are suppressed rather than reported as worker errors.
- Closing a `Worker` or `QueueEvents` before it was started is a no-op and leaves it usable.
- Once a `Worker` or `QueueEvents` has been closed, calling `start()` again throws
  `IllegalStateException`; its executors are terminated and a new instance must be created.
- `QueueEvents.close()` closes its dedicated blocking connection to interrupt an in-flight
  `XREAD BLOCK` immediately and shuts down its scheduler and listener executor.

## Retries, backoff and stalled jobs

- Set `JobsOptions.attempts` to allow retries. With `attempts(1)` (the default), the first failure
  is final.
- Use `BackoffOptions.fixed`, `BackoffOptions.exponential` or a custom `BackoffStrategy` on worker
  options for backoff. Exponential backoff can include jitter.
- Throw `UnrecoverableException` to skip retries and fail immediately.
- Throw `DelayedException` (or move the job to delayed yourself) to avoid double-finishing the job.
- Use `RateLimitException` or `worker.rateLimitAndThrow(ms)` to pause the queue without consuming an
  attempt.
- Monitor `onLockRenewalFailed` and stalled counts. Jobs left active by crashed or force-closed
  workers are moved back to `wait` by stalled checks, up to `maxStalledCount`.

## Deduplication

Use `DeduplicationOptions` to deduplicate jobs by key with configurable TTL and a
`keepLastIfActive` behavior. Deduplication is managed atomically by the shared Lua scripts, and
`README.md` documents the high-level API.

## Observability

### Spring Boot

The starter registers:

- **Micrometer metrics** when Micrometer is on the classpath: queue and worker timing counters and
  gauges exposed through the configured registry.
- **OpenTelemetry tracing** when OpenTelemetry is on the classpath: spans around job processing with
  queue, job and worker attributes.
- **MDC logging context** for processors and listeners: `queue`, `jobId`, `workerId`, `attempt`.
  MDC is cleared when the processor invocation returns; asynchronous continuations need their own
  context propagation if they log later.
- **Error logging** for processor failures and worker errors. Install a custom `errorHandler` on
  core workers to route operational errors to your logging/monitoring pipeline.
- **QueueEvents error handling:** `QueueEvents.setErrorHandler(...)` receives exceptions thrown by
  event listeners, rejected listener submissions and stream-consumer failures. The default prints
  stack traces; the Spring starter installs an SLF4J error handler on the consumers it creates. The
  consumer keeps running even if the handler itself throws.
- **Spring listener payload lookups:** events with missing `@JobName` or job data trigger a bounded
  two-second `queue.getJob` lookup during listener dispatch and log a warning on timeout. Keep such
  listeners fast or ensure the consumed event carries the needed fields.
- **Event start position:** `QueueEvents` defaults to `0-0`; set `bullmq.events.last-event-id=$` to
  consume only new events. `@BullListener(startFromBeginning = true)` registers a dedicated consumer
  from `0-0` so that listener replays history even when the shared consumer starts at `$`.

Recommended alerts:

- Failed job rate and retries exhausted.
- Stalled job count and lock renewal failures.
- Worker active job count near concurrency for sustained periods.
- Redis latency, memory usage and evictions (no eviction policy should target BullMQ keys).
- Queue backlogs (`wait`, `delayed`, `prioritized`, `waiting-children`) and age of the oldest
  waiting job.

## Production checklist

1. Pin `bullmq-bom` and module versions; use the BOM for dependency management.
2. Use a dedicated Redis deployment with persistence (AOF/RDB) and no key eviction for BullMQ
   namespaces.
3. Set `prefix` per environment/tenant and keep it consistent across Java, Node.js and C#
   producers/workers sharing a queue.
4. Tune `lockDuration`, `lockRenewalInterval`, `stalledInterval` and `drainDelay` for job runtime.
5. Configure graceful shutdown and verify that deploy termination grace periods exceed
   `bullmq.lifecycle.shutdown-timeout`.
6. Monitor stalled recovery, retry exhaustion and queue depth; test failover behavior for your
   connection mode.
7. Load-test with concurrency comparable to production to understand Redis and downstream throughput.
8. When sharing queues across runtimes, run the cross-runtime parity tests in CI with pinned Node.js
   harness dependencies.

## Known limitations

- **Bounded retry approximation:** Lettuce has no callback to stop reconnecting after
  `retryStrategy.maxRetries`, so Java postpones attempts beyond the bound instead of terminating
  the reconnect loop; `maxRetriesPerRequest` values other than the default `3` are rejected.
- **Forced shutdown recovery:** jobs left active by `close(true)` are recovered by stalled-job
  processing from another worker; graceful shutdown should be preferred.
- **One-shot lifecycle:** `Worker` and `QueueEvents` throw `IllegalStateException` on `start()`
  after `close()`; create new instances instead.
- **Distributed Redis topologies:** Sentinel and Cluster paths are not integration-tested against
  live clusters; incomplete Sentinel configuration (master without nodes or nodes without master)
  is rejected at build time.
- **MessagePack integer edge:** integers above `2^32` may encode as different MessagePack numeric
  widths than Node's `msgpackr` (IEEE-754 float64). BullMQ option fields used today round-trip
  identically.
- **Coverage gate is informational:** test-support and test-fixtures modules fall below configured
  line/branch minimums but the build does not fail because `haltOnFailure=false`.
- **C# runtime execution:** the .NET SDK is not installed in the local test environment; C#
  compatibility is covered by fixtures derived from reference source, not live .NET execution.
- **Spring annotation payload fetches:** listener methods needing job data absent from stream events
  perform a synchronous job lookup with a short timeout inside the listener dispatch path.
- **Coverage and stress results vary by machine:** benchmark figures in `README.md` are local
  measurements, not service-level guarantees.
