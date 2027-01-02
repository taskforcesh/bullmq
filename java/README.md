# BullMQ Java

Java 17 port of [BullMQ](https://bullmq.io) — a fast, reliable job queue for Redis. The Java
implementation shares the Redis protocol used by the Node.js and C# runtimes: the same Lua
scripts from `src/commands` at the repository root, the same Redis key layout and MessagePack
job-options encoding.

Implemented areas include the core queue/producer API, workers with retries and backoff,
atomic flows, job schedulers (cron and fixed intervals), repeat/backoff strategies, and Spring
Boot auto-configuration.

## Modules

| Module | Description |
|--------|-------------|
| `bullmq-core` | Core library: `Queue`, `Worker`, `Job`, `FlowProducer`, `JobScheduler`, `QueueEvents`, Redis backend, Lua script execution, and JSON/MessagePack serialization |
| `bullmq-spring-boot-starter` | Spring Boot 3 auto-configuration: `IQueueBackend` beans, lifecycle management, `@BullWorker`/`@BullListener`, Micrometer metrics, OpenTelemetry tracing |
| `bullmq-test-support` | Test utilities: `RedisTestContainer` (Testcontainers, `redis:7.2-alpine` with AOF) and `RedisTestBase` |
| `bullmq-test-fixtures` | Fluent integration-test helpers: `TestQueue`, `TestWorker` and `TestQueueEvents` |
| `bullmq-bom` | Bill of Materials for the BullMQ modules and their dependencies |

## Documentation

Detailed maintainer and operator guides live under [`docs/`](docs/README.md):

- [Architecture](docs/architecture.md) — module layout, Redis/Lua protocol, serialization, worker
  execution model, flows, events and Spring Boot internals
- [Operations](docs/operations.md) — connection modes, tuning, retries, rate limiting, shutdown,
  observability, production checklist and known limitations
- [Development and testing](docs/development.md) — build commands, test layers, Testcontainers,
  cross-runtime parity harness, quality gates and troubleshooting

## Requirements

- JDK 17+ (enforced by `maven-enforcer-plugin`)
- Maven 3.9+
- Docker daemon for integration tests (Testcontainers pulls `redis:7.2-alpine`)
- A running Redis instance when using the library outside tests

## Building and testing

Run commands from the repository root with `-f java/pom.xml`, or from the `java/` directory.

```bash
# Compile all modules
mvn -o -f java/pom.xml clean compile

# Unit tests only (Surefire)
mvn -o -f java/pom.xml test

# Unit tests + Redis integration tests (Failsafe)
mvn -o -f java/pom.xml verify -DskipITs=false

# Full verification of a single module and its dependencies
mvn -o -f java/pom.xml -pl bullmq-core -am verify -DskipITs=false

# Run one unit test
mvn -o -f java/pom.xml -pl bullmq-core -am test \
  -Dtest=RepeatStrategyTest -Dsurefire.failIfNoSpecifiedTests=false

# Run one integration test
mvn -o -f java/pom.xml -pl bullmq-core -am verify -DskipITs=false \
  -Dtest=NoSuchUnitTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dfailsafe.failIfNoSpecifiedTests=false -Dit.test=FlowProducerIntegrationTest
```

- Surefire runs `*Test`/`*Tests` and excludes `*IT`/`*IntegrationTest`.
- Failsafe runs `*IT`/`*IntegrationTest` during `verify`. Integration tests require a working
  Docker daemon; Testcontainers starts and reuses the Redis container automatically.
- The `-o` flag runs Maven offline; omit it if dependencies need to be downloaded.
- JaCoCo reports are generated under `target/site/jacoco/index.html` per module (for example
  `java/bullmq-core/target/site/jacoco/index.html`). The build configures coverage limits of
  90% lines and 70% branches (informational, `haltOnFailure=false`). See
  [Stress and performance](#stress-and-performance) for benchmark results and
  [Limitations and follow-ups](#limitations-and-follow-ups) for current caveats.

### Code quality

```bash
# Check formatting
mvn -o -f java/pom.xml spotless:check

# Apply formatting (google-java-format, XML, Markdown, YAML)
mvn -o -q -f java/pom.xml spotless:apply

# Checkstyle (see java/checkstyle.xml)
mvn -o -f java/pom.xml checkstyle:check
```

## Lua scripts

All Redis commands are implemented as Lua scripts in `src/commands/*.lua` at the repository root.
The `bullmq-core` module copies `src/commands/**/*.lua` into
`bullmq-core/target/classes/lua/` during the `generate-resources` phase, so the Java runtime
loads the same scripts as the other BullMQ implementations. Edit the shared scripts in
`src/commands`, not copies inside `java/`.

## Cross-runtime parity (Node.js)

The harness under `java/cross-runtime/` runs the Node.js `bullmq` implementation against the same
Redis instance as Java tests. It also generates the golden MessagePack/JSON fixtures stored in
`bullmq-core/src/test/resources/parity/`.

```bash
# Install the Node.js harness (node_modules is git-ignored)
npm install --prefix java/cross-runtime

# Run the Node.js <-> Java integration tests (fails instead of skipping if prerequisites are missing)
mvn -o -f java/pom.xml -pl bullmq-core -am verify -DskipITs=false -Pcross-runtime \
  -Dit.test='NodeProducerJavaWorkerIT,JavaProducerNodeWorkerIT,JavaQueueEventsForeignEventsIT'

# Regenerate the golden fixtures from the Node.js runtime
cd java/cross-runtime && npm run golden
```

Without `-Pcross-runtime`, the cross-runtime tests run when `node` and the installed harness are
available and skip via JUnit assumptions otherwise. `GoldenFileParityTest` verifies the golden
fixtures independently of Node.js. See [Stress and performance](#stress-and-performance) for the
stress benchmark and [Limitations and follow-ups](#limitations-and-follow-ups) for current
parity and coverage caveats.

## Test fixtures

Add `bullmq-test-fixtures` in test scope to use blocking helpers around queues and workers:

```xml
<dependency>
  <groupId>io.github.taskforcesh.bullmq</groupId>
  <artifactId>bullmq-test-fixtures</artifactId>
  <scope>test</scope>
</dependency>
```

```java
TestQueue queue = TestQueue.create(backend, "emails");
Job job = queue.add("welcome-email", "{\"userId\":\"42\"}");
assertThat(job.getId()).isNotBlank();
```

`TestWorker` and `TestQueueEvents` wrap workers and event consumers with start/stop helpers and
polling methods for asynchronous integration assertions.

## Dependency management

Import the BOM in your consumer project's `dependencyManagement`:

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.taskforcesh.bullmq</groupId>
      <artifactId>bullmq-bom</artifactId>
      <version>1.0.0-SNAPSHOT</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
```

Then add the modules without explicit versions:

```xml
<dependencies>
  <dependency>
    <groupId>io.github.taskforcesh.bullmq</groupId>
    <artifactId>bullmq-core</artifactId>
  </dependency>
  <dependency>
    <groupId>io.github.taskforcesh.bullmq</groupId>
    <artifactId>bullmq-spring-boot-starter</artifactId>
  </dependency>
</dependencies>
```

## Quick start

### Create a backend and queue

```java
import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import java.time.Duration;

ConnectionOptions connection = ConnectionOptions.builder()
    .host("localhost")
    .port(6379)
    .timeout(Duration.ofSeconds(5))
    .build();

QueueBaseOptions queueBase = QueueBaseOptions.builder()
    .name("emails")
    .prefix("bull")
    .connection(connection)
    .build();

IQueueBackend backend = BackendBuilder.create(connection, queueBase)
    .buildAndWaitReady(Duration.ofSeconds(30), Duration.ofMillis(100));

Queue emails = new Queue(backend, "emails", queueBase.getPrefix());

Job job = emails.add(
        "welcome-email",
        "{\"to\":\"user@example.com\"}",
        JobsOptions.builder()
            .attempts(3)
            .backoff(BackoffOptions.exponential(1_000))
            .removeOnComplete(100)
            .removeOnFail(500)
            .build())
    .toCompletableFuture()
    .join();

System.out.println("Queued job " + job.getId() + " in state " + job.getState().toCompletableFuture().join());
```

### Process jobs with a Worker

```java
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;
import java.util.concurrent.CompletableFuture;

Worker worker = Worker.create(
    emails,
    j -> {
      System.out.println("Processing " + j.getId() + ": " + j.getDataString());
      return CompletableFuture.completedFuture("email sent");
    },
    WorkerOptions.builder()
        .concurrency(5)
        .lockDuration(30_000)
        .lockRenewalInterval(10_000)
        .stalledInterval(30_000)
        .backoffStrategy(
            (attemptsMade, type, error, failedJob) ->
                CompletableFuture.completedFuture(1_000L * attemptsMade))
        .build());

worker.setErrorHandler(error -> error.printStackTrace());
worker.start();

// Graceful shutdown
worker.close(Duration.ofSeconds(30)).toCompletableFuture().join();
backend.close();
```

`BackoffOptions.fixed(delay)` and `BackoffOptions.exponential(delay)` are built in. Custom
backoff options created with `BackoffOptions.custom(type, delay)` are resolved through
`WorkerOptions.backoffStrategy`, which receives the failed attempt count, backoff type, error and
job, and returns a delay in milliseconds (`-1` fails the job immediately, non-positive retries
immediately).

#### Locks, stalled jobs and shutdown

`Worker` renews active-job locks in the background using `LockManager`. The interval is controlled
by `lockRenewalInterval` (set it to `0` to renew manually). A job whose lock cannot be renewed is
left for stalled recovery, which moves it back to `wait` and emits a `stalled` event (subject to
`maxStalledCount`). You can observe both outcomes:

```java
worker.onLockRenewalFailed(ids -> log.warn("Lost locks for {}", ids));
worker.onLocksRenewed(ids -> log.debug("Renewed locks for {}", ids));
```

An idle worker waits on a Redis blocking pop instead of polling, so new jobs wake it immediately.
Due delayed jobs are promoted every `guardInterval` milliseconds.

Shutdown has three modes: `close()` / `close(Duration)` wait for in-flight jobs, while
`close(true)` (or `close(Duration, true)`) returns immediately and leaves active jobs in place for
stalled recovery by another worker.

#### Rate limiting

Configure `limiter(...)` on `WorkerOptions` to cap throughput, or rate limit from a processor:

```java
import io.github.taskforcesh.bullmq.exception.DelayedException;
import io.github.taskforcesh.bullmq.exception.RateLimitException;

// Inside a processor:
worker.rateLimitAndThrow(5_000); // requeues without consuming an attempt
```

`RateLimitException` (and `DelayedException`, thrown after a processor explicitly moves the job to
delayed) suppresses automatic failure handling. The worker sleeps until the limit lifts, capped by
`maximumRateLimitDelay` (default 30 s). Queue-wide limits can also be set with
`queue.rateLimit(ttlMs)` and removed with `queue.removeRateLimitKey()`.

### Flows (parent/child dependencies)

```java
import io.github.taskforcesh.bullmq.FlowProducer;
import io.github.taskforcesh.bullmq.model.FlowJob;
import io.github.taskforcesh.bullmq.model.FlowJobNode;
import io.github.taskforcesh.bullmq.model.GetFlowOptions;
import java.util.List;

FlowProducer flows = new FlowProducer(backend, "bull");

FlowJob child = new FlowJob("generate-report", "reports", "{\"orderId\":42}");
FlowJob parent = FlowJob.builder()
    .name("send-report")
    .queueName("emails")
    .data("{\"orderId\":42}")
    .children(List.of(child))
    .build();

FlowJobNode tree = flows.addFlow(parent).toCompletableFuture().join();

// Fetch the persisted tree (depth defaults to 10)
FlowJobNode fetched = flows.getFlow(
        new GetFlowOptions(tree.id(), "emails"))
    .toCompletableFuture()
    .join();
```

`addFlow` inserts the whole tree atomically; parents wait in `waiting-children` until their
children complete. `add(FlowJob)` is an alias for `addFlow(FlowJob)`. Deduplication is validated
on flow nodes: deduplication cannot be used with children, with `replace`, or with a parent.

### Repeatable and cron jobs

```java
import io.github.taskforcesh.bullmq.JobScheduler;
import io.github.taskforcesh.bullmq.model.SchedulerData;
import io.github.taskforcesh.bullmq.model.SchedulerResult;
import io.github.taskforcesh.bullmq.opts.RepeatOptions;
import java.util.List;

JobScheduler scheduler = new JobScheduler(backend, "emails", "bull");

SchedulerResult every = scheduler.addRepeatableJob(
        "cleanup",
        "{}",
        300_000L,
        RepeatOptions.builder().limit(10).build())
    .toCompletableFuture()
    .join();

SchedulerResult cron = scheduler.addCronJob(
        "daily-report",
        "{\"kind\":\"daily\"}",
        "0 0 * * *",
        RepeatOptions.builder().tz("UTC").build())
    .toCompletableFuture()
    .join();

SchedulerResult delayed = scheduler.addDelayedJob(
        "reminder",
        "{}",
        3_600_000L,
        RepeatOptions.builder().build())
    .toCompletableFuture()
    .join();

List<SchedulerData> schedulers =
    scheduler.getJobSchedulers(0, -1).toCompletableFuture().join();

// Scheduler ids follow the same convention as the other runtimes:
// "<name>:every:<ms>" or "<name>:cron:<expression>" (sanitized for Redis keys)
scheduler.removeJobScheduler("cleanup:every:300000").toCompletableFuture().join();
```

Repeat schedules use UTC by default; set `RepeatOptions.tz(...)`, `startDate(...)`,
`endDate(...)`, `limit(...)`, `immediately(...)` and `offset(...)` as needed. Cron expressions
support 5 fields or 6 fields when seconds are included.

### Queue events

```java
import io.github.taskforcesh.bullmq.QueueEvents;

QueueEvents events = emails.createQueueEvents();
events.on("completed", event ->
    System.out.println("Completed " + event.jobId + ": " + event.returnValue));
events.on("failed", event ->
    System.out.println("Failed " + event.jobId + ": " + event.failedReason));
events.on(event -> System.out.println("Any event: " + event.event)); // catch-all listener
events.start();

events.close(Duration.ofSeconds(10)).toCompletableFuture().join();
```

`QueueEvents` uses a dedicated blocking Redis connection, so closing it never interrupts the
queue's command connection. `blockingTimeout` (default 10 s) controls how long `XREAD BLOCK`
waits; closing interrupts an in-flight read immediately. To resume after a restart, pass the last
processed id via `QueueEventsOptions.builder().lastEventId(events.getLastEventId())`. By default
consumption starts at `0-0`; pass `lastEventId("$")` to consume only new events. Install
`events.setErrorHandler(error -> ...)` to route listener and consumer failures away from the
default stack-trace printer. `EventEntry` carries the fields emitted per event type: `jobName` for
`added`, `progress` for `progress`, `returnValue` for `completed`, `failedReason`/`stackTrace` for
`failed`, `delay` for `delayed`, `prev` for transition events, `attemptsMade` for
`retries-exhausted`, `count` for `cleaned`, and deduplication ids for `deduplicated`/`duplicated`.
String fields keep the raw stream representation (JSON is not re-parsed). `QueueEvents` is
single-use: after `close()`, calling `start()` throws `IllegalStateException`; closing before
`start()` is a no-op.

## Core API guide

### Queue operations

A `Queue` is a lightweight handle over an `IQueueBackend`. Most operations return a
`CompletionStage`, so they can be composed asynchronously or joined with
`.toCompletableFuture().join()`.

| Area | Main methods | Behavior |
|------|--------------|----------|
| Add jobs | `add`, `addJob`, `addJobs`, `addBulk`, `addBulkJobs` | `add` and `addBulkJobs` return hydrated `Job` objects; `addBulk` and `addJobs` accept low-level `AddJobOptions` and return job IDs |
| Fetch jobs | `getJob`, `getJobAsJob`, `getJobFromAnyState`, `getJobs`, `getState`, `getJobsByState`, `getJobsByStatePaginated` | `getJob` returns `JobData` (or `null`); `getJobAsJob` returns a `Job`; state listing supports state filters, index ranges and ascending/descending order |
| Counts | `getJobCounts`, `getJobCountsPerPriority`, `getSize`, `getWaitingCount`, `getActiveCount`, `getCompletedCount`, `getFailedCount`, `getDelayedCount` | `JobCounts` reports waiting, active, completed, failed, delayed and paused totals |
| Queue control | `pause`, `resume`, `isPaused`, `clean`, `drain`, `obliterate`, `remove` | `clean` deletes jobs older than a grace period; `drain` removes waiting and prioritized jobs (`drain(true)` also removes delayed); `obliterate` pauses and deletes the queue in batched loops |
| Retry / promote | `retryJobs`, `promoteJobs` | `retryJobs` moves failed jobs (or another finished state) back to wait in pages; `promoteJobs` moves delayed jobs back to wait in pages |
| Job mutations | `updateJobData`, `updateJobProgress`, `changeJobPriority`, `promoteJob`, `retryJob`, `removeJob`, `changeDelay`, `moveToDelayed` | Convenience shortcuts that operate by job ID; the same operations are available on `Job` |
| Logs | `addLog`, `getLogs`, `keepLogs` | Append, read (`start = 0` is the first entry, `end = -1` the last) and trim job logs |
| Rate limiting | `rateLimit`, `removeRateLimitKey`, `getRateLimitTtl`, `isRateLimited` | Set or clear a manual queue-wide rate limit window and inspect limiter state |
| Observability | `getMetrics`, `addEvent` | Read queue metrics and emit custom stream events |
| Lifecycle | `createWorker`, `createQueueEvents`, `connect`, `waitUntilReady`, `ping`, `close` | Build workers/event consumers and manage backend readiness |

```java
import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.backend.GetJobsOptions;
import io.github.taskforcesh.bullmq.backend.JobCounts;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import java.util.List;

Queue emails = new Queue(backend, "emails", "bull");

// Batch add: addBulkJobs returns hydrated Job objects
List<Job> jobs = emails.addBulkJobs(List.of(
        new Queue.BulkJob("welcome-email", "{\"userId\":\"42\"}", null),
        new Queue.BulkJob("digest-email", "{\"userId\":\"42\"}",
            JobsOptions.builder().priority(5).build())))
    .toCompletableFuture().join();

// Fetch, count and paginate
Job job = emails.getJobAsJob(jobs.get(0).getId()).toCompletableFuture().join();
JobCounts counts = emails.getJobCounts().toCompletableFuture().join();
List<JobData> waiting = emails
    .getJobsByState(new GetJobsOptions(new String[] {"waiting", "prioritized"}, 0, 9, true))
    .toCompletableFuture().join();

// Queue maintenance
emails.pause().toCompletableFuture().join();
long removed = emails.clean(86_400_000L, 1_000, "completed").toCompletableFuture().join();
emails.retryJobs();   // failed -> wait, in pages of 1000
emails.promoteJobs(); // delayed -> wait, in pages of 1000
```

Notes:

- `addBulkJobs` validates every job before adding any; `addBulk` is the equivalent for
  `AddJobOptions`.
- Custom `jobId` values cannot be `0` or start with `0:` (both `add` and bulk APIs fail with an
  `IllegalArgumentException` wrapped by the returned stage).
- `clean(grace, limit, type)` defaults the state to `completed` when `type` is null or empty and
  maps `waiting` to `wait`; `limit` of `0` means unlimited.
- `drain()` leaves delayed jobs untouched unless `drain(true)` is used.
- `obliterate()` pauses the queue first and repeats batches until Redis reports cursor `0`. Stop
  workers or pass `obliterate(true, count)` only when forced deletion is intended.
- `retryJobs(state, count, timestamp)` and `promoteJobs(count)` control page size and the cutoff
  timestamp used when moving jobs back to wait.
- Low-level worker methods (`moveToActive`, `moveStalledJobsToWait`, `extendLock`, `extendLocks`,
  `releaseLock`, `moveToFinished`) are also public on `Queue` for custom worker implementations.

### Job lifecycle and mutations

`JobState` exposes `WAITING`, `ACTIVE`, `COMPLETED`, `FAILED`, `DELAYED`, and `UNKNOWN`. The stored
reference states `prioritized` and `waiting-children` are reported as `WAITING` by `JobState`.

A `Job` is hydrated from Redis with `Queue.getJobAsJob(id)` or
`Job.fromId(backend, queueName, jobId)`. In addition to its getters (`getId()`, `getName()`,
`getDataString()`, `getDataJson()`, `getOpts()`, `getDeduplicationId()`, `getRepeat()`), it
provides lifecycle operations:

| Method | Effect |
|--------|--------|
| `getState()` | Reads the current state from Redis |
| `updateData(String json)` | Replaces the job payload (JSON string) |
| `updateProgress(Object progress)` | Stores progress; non-string values are JSON-serialized |
| `changePriority(int priority)` | Reorders the job; lower values run first |
| `promote()` | Moves a delayed job to wait immediately |
| `retry()` / `retry(String state)` | Moves a failed job (or the given finished state, e.g. `completed`) back to wait |
| `retry(int maxJobs)` | Legacy active-job retry path for a failed job |
| `remove()` / `remove(boolean removeChildren)` | Removes the job; `remove()` also removes children by default |
| `moveToWait()` / `moveToWait(String token)` | Moves an active job back to wait |
| `moveToWaitingChildren(token[, childKey])` | Moves an active parent to `waiting-children` while dependencies remain |
| `moveToDelayed(token, delay, skipAttempt, fetchNext, failedReason, stackTrace)` | Moves an active job to delayed with an explicit lock token |
| `complete(...)` / `fail(...)` | Manually finishes a job (advanced worker/backend use) |
| `log(String row)` / `getLogs(start, end)` | Appends a log row honoring `keepLogs`, and reads log entries |
| `getChildrenValues()` | Returns processed child results keyed by child key, parsed from JSON |
| `getIgnoredChildrenFailures()` / `removeUnprocessedChildren()` | Inspects ignored child failures and removes pending children |
| `removeDeduplicationKey()` | Removes the deduplication key only if this job still owns it |
| `reprocess(String newJobId)` | Creates a new job with the same data/options |

```java
Job job = emails.getJobAsJob(jobId).toCompletableFuture().join();

job.updateProgress(50).toCompletableFuture().join();
job.updateData("{\"userId\":\"42\",\"step\":2}").toCompletableFuture().join();
job.changePriority(1).toCompletableFuture().join();
job.log("halfway done").toCompletableFuture().join();

List<String> logs = job.getLogs(0, -1).toCompletableFuture().join();
Map<String, Object> childResults = job.getChildrenValues().toCompletableFuture().join();
```

Typical transitions:

- Delayed -> waiting: `job.promote()` or `queue.promoteJobs()`.
- Failed/completed -> waiting: `job.retry()` / `job.retry("completed")`.
- Active -> waiting without consuming an attempt: throw `RateLimitException` in the processor (see
  also `worker.rateLimitAndThrow(ms)`).
- Active -> delayed: `queue.moveToDelayed(jobId, timestamp, null)` for a job by ID, or throw
  `DelayedException` after calling `Job.moveToDelayed(...)` with the active lock token inside an
  advanced processor.

### Deduplication

Attach `DeduplicationOptions` through `JobsOptions.deduplication(...)` to reject duplicate jobs
within a window or while a job is still in flight:

```java
import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;

JobsOptions dedupOpts = JobsOptions.builder()
    .deduplication(DeduplicationOptions.builder()
        .id("welcome-email:user-42")
        .ttl(60_000L)   // throttle duplicates for 60 seconds
        .extend(true)   // refresh the TTL when a duplicate is added
        .build())
    .build();

Job first = emails.add("welcome-email", "{\"userId\":\"42\"}", dedupOpts)
    .toCompletableFuture().join();
Job duplicate = emails.add("welcome-email", "{\"userId\":\"42\"}", dedupOpts)
    .toCompletableFuture().join();

assert duplicate.getId().equals(first.getId());
assert first.getDeduplicationId().equals("welcome-email:user-42");
```

While the deduplication key is active, adding another job with the same `id` returns the existing
job instead of enqueuing a new one, and emits a `deduplicated` event on the queue event stream.

| Option | Description |
|--------|-------------|
| `id` | Deduplication identifier stored in the deduplication key |
| `ttl` | Time-to-live of the deduplication key in milliseconds; without it the key is kept until the job completes or fails |
| `extend` | With `ttl`, refreshes the key's TTL when another job with the same id is added |
| `replace` | Replaces the existing deduplicated job; while the current job is active the shared script defers replacement until it finishes |
| `reschedule` | Applies the incoming job's delay to an existing delayed job with the same id, preserving its original id, data and options |
| `keepLastIfActive` | While a job is active, keeps the latest incoming payload and enqueues it after the active job finishes (debounce/at-least-once-after-active semantics); keeps the deduplication key without expiry until the job finalizes |

Validation and cleanup:

- Deduplication cannot be combined with a `parent` option.
- `FlowProducer` rejects deduplication on nodes that have children or a parent, and rejects
  `replace: true` in flows.
- `job.removeDeduplicationKey()` removes the key only if the job still owns it;
  `queue.removeDeduplicationKey(deduplicationId)` removes it unconditionally.
- A duplicate add that also carries `delay` and `reschedule: true` keeps the original job and
  updates its delay; if the original job is no longer delayed, the reschedule has no effect.

### Error handling

The core exception hierarchy lives in `io.github.taskforcesh.bullmq.exception`:

| Exception | Behavior |
|-----------|----------|
| `BullMQException` | Base runtime exception with optional `getCode()`; factories produce codes from `FinishedErrors`: `JOB_NOT_FOUND`, `JOB_LOCKED`, `JOB_NOT_ACTIVE`, `JOB_ALREADY_FINISHED`, `PARENT_NOT_FOUND`, `INVALID_JOB_STATE` |
| `UnrecoverableException` | Marks a failure that must not be retried; factories include `scriptLoadFailed`, `connectionFailed`, `serializationFailed` and `configurationError`. The legacy marker `Worker.UnrecoverableException` is also recognized as non-retryable |
| `RateLimitException` | Thrown by a processor after manually rate limiting the queue (for example via `Worker.rateLimitAndThrow(ms)`); the worker moves the job back to wait without consuming an attempt and sleeps until the limit lifts |
| `DelayedException` | Control-flow exception thrown after a processor explicitly moved the active job to delayed; suppresses automatic failure handling |
| `JsonSerializer.SerializationException`, `MessagePackSerializer.SerializationException`, `OptsCodec.SerializationException` | Runtime failures while encoding or decoding wire payloads |

Processor failure semantics:

- A synchronous throw or a failed/rejected `CompletionStage` returned by a processor marks the
  attempt as failed and records `failedReason` and the stack trace.
- If `attemptsMade + 1 >= attempts`, or the failure is an `UnrecoverableException`, the job moves
  to `failed`.
- Otherwise the worker computes the delay from the job's `backoff` option (`fixed`, `exponential`,
  or custom resolved by `WorkerOptions.backoffStrategy`): `0` retries immediately, a positive value
  moves the job to `delayed`, and a negative value fails the job immediately.
- `RateLimitException` and `DelayedException` do not consume an attempt and are not treated as
  failures.
- `worker.setErrorHandler(...)` receives infrastructure errors surfaced while completing jobs,
  promoting delayed jobs, or interacting with Redis; processor failures are handled through the
  job lifecycle.
- Invalid options fail early: `IllegalArgumentException` is thrown directly by
  `Job.validateOptions(...)` and returned as a failed stage by `Queue.add`/bulk methods. Examples
  include a `jobId` of `0` or starting with `0:`, deduplication combined with `parent`, more than
  one parent-dependency failure flag, and backoff jitter outside `[0, 1]`.

Serialization failures are wrapped in a `SerializationException` and are not swallowed. Check
`e.getCause()` when a `CompletionException` wraps one of these exceptions from `.join()`.

### Serialization and payloads

The Java port stores data in the same wire format as the Node.js and C# runtimes:

| Data | Encoding |
|------|----------|
| Job `data` | JSON string provided by the caller; `null` defaults to `{}`. `Queue.add` and `Job.updateData` do not reformat it and callers should pass valid JSON |
| `progress` | String values are stored as-is; other objects are serialized as JSON by `JsonSerializer` |
| `returnValue` | Stored verbatim as a string. Programmatic processors return `CompletionStage<String>` and annotated `@BullWorker` methods convert non-null returns with `String.valueOf`; serialize structured results to JSON explicitly |
| `failedReason`, `stackTrace`, `parent` | Strings; parent descriptors are JSON objects |
| Job `opts` | MessagePack bytes encoded by `OptsCodec` using the shared short names (`de`, `fpof`, `cpof`, `idof`, `rdof`, `kl`) and long names for all other fields. Map headers use the canonical `map16`/`map32` framing of Node `msgpackr` with `useRecords: false` |
| Job hash fields | Exact names shared with the Lua scripts and C# spec; see `QueueKeys`, `JobData` and the parity fixtures |

Helpers and extension points:

- `JsonSerializer` wraps a configured Jackson `ObjectMapper` (Java time, JDK8 and parameter-name
  modules; dates as timestamps) with `serialize`, `serializeToBytes`, `deserialize(String/byte[],
  Class)` and `deserializeToMap`; `getMapper()` exposes the underlying mapper for advanced use.
- `OptsCodec` converts between `JobsOptions` and stored MessagePack (`encodeJobOpts`,
  `decodeJobOpts`, `toStorageMap`, `encodeJson`/`decodeJson`). `attempts` and `delay` are always
  present in the storage map; the decoder accepts both long and short field names and ignores
  unknown fields.
- `MessagePackSerializer` handles maps, lists, arrays, strings, booleans and numbers; it can also
  be used directly with `serialize`/`deserialize`.
- In Spring Boot, `@BullWorker` and `@BullListener` deserialize JSON job data with the
  application's `ObjectMapper` bean (falling back to a module-registered mapper) into POJOs or
  `Map<String, Object>`; `String` parameters receive the raw JSON payload and `@JobData String` the
  raw job data.
- Golden fixtures under `bullmq-core/src/test/resources/parity/` verify byte-for-byte parity with
  Node.js for JSON job fields and MessagePack options. Known limitation: integer option values
  above `2^32` are still encoded with different numeric widths by Node `msgpackr` and Java; see
  [Limitations and follow-ups](#limitations-and-follow-ups) for details.

## Spring Boot starter

Add the starter and configure Redis:

```xml
<dependency>
  <groupId>io.github.taskforcesh.bullmq</groupId>
  <artifactId>bullmq-spring-boot-starter</artifactId>
</dependency>
```

Auto-configuration is discovered automatically. You can also enable it explicitly on a
configuration class with `@EnableBullMQ`. Set `bullmq.enabled=false` to disable all BullMQ
beans while keeping the properties bound.

```java
import io.github.taskforcesh.bullmq.spring.annotation.EnableBullMQ;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableBullMQ
public class BullMQConfiguration {}
```

### Configuration properties

```yaml
bullmq:
  enabled: true
  prefix: bull
  redis:
    host: localhost
    port: 6379
    password: ""
    database: 0
    client-name: bullmq-java
    timeout: 5s
    use-ssl: false
    enable-offline-queue: true
    enable-ready-check: true
    max-retries-per-request: 3
    # sentinel-master: mymaster
    # sentinel-nodes:
    #   - host: localhost
    #     port: 26379
    # cluster-nodes:
    #   - host: localhost
    #     port: 7000
  worker:
    concurrency: 1
    lock-duration: 30000
    lock-renewal-interval: 10000
    stalled-interval: 30000
    max-stalled-count: 2
    guard-interval: 5000
    drain-delay: 5000
    skip-stalled-check: false
    autorun: true
    maximum-rate-limit-delay: 30000
    limiter:
      max: 10
      duration: 1000
      group-key: default
  events:
    blocking-timeout: 10000
    autorun: true
    # last-event-id: 0-0
  lifecycle:
    shutdown-timeout: 30s
    force-on-timeout: true
  queues:
    emails:
      default-job-options:
        attempts: 3
        delay: 0
        backoff: exponential
        remove-on-complete: 100
        remove-on-fail: 500
      settings:
        lock-duration: 30000
        stalled-interval: 30000
        max-stalled-count: 2
        guard-interval: 5000
      limiter:
        max: 20
        duration: 1000
```

| Property | Description |
|----------|-------------|
| `bullmq.enabled` | Enables the starter beans (default `true`) |
| `bullmq.prefix` | Redis key prefix (default `bull`) |
| `bullmq.redis.*` | Standalone, Sentinel and Cluster connection settings, including `enable-offline-queue`, `enable-ready-check` and `retry-strategy.max-retries`/`retry-delay` |
| `bullmq.worker.*` | Default `WorkerOptions`; per-queue limiters act as a fallback |
| `bullmq.events.*` | `QueueEvents` blocking timeout, autorun and resume position |
| `bullmq.lifecycle.*` | Shutdown timeout and whether to force-close workers on timeout |
| `bullmq.queues.<name>.*` | Default job options, queue settings and queue limiter per queue |

`BullMQAutoConfiguration` creates one backend per configured queue in
`bullMQBackendMap`, a default `IQueueBackend` derived from that map, and `Queue`/`QueueEvents`
beans that reuse the same per-queue backends. `BullMQLifecycleAutoConfiguration` manages startup
and shutdown of queues, event consumers and workers. All beans are conditional on
`@ConditionalOnMissingBean`, so applications can replace them.

### Complete example: backend, queue and worker

The starter builds one Redis backend per configured queue and exposes them together with
`Queue` and `QueueEvents` beans. The example below is a working Spring Boot application that
produces jobs, consumes them with a programmatic worker and observes completion events.

**1. Maven dependency:**

```xml
<dependency>
  <groupId>io.github.taskforcesh.bullmq</groupId>
  <artifactId>bullmq-spring-boot-starter</artifactId>
</dependency>
```

**2. `application.yml`** — the Redis connection (`bullmq.redis.*`) is the backend
configuration; each entry under `bullmq.queues` declares one queue and therefore one backend:

```yaml
bullmq:
  prefix: bull
  redis:
    host: localhost
    port: 6379
    timeout: 5s
  lifecycle:
    shutdown-timeout: 30s
    force-on-timeout: true
  queues:
    emails:
      default-job-options:
        attempts: 3
        backoff: exponential
        remove-on-complete: 100
        remove-on-fail: 500
    reports:
      default-job-options:
        attempts: 1
```

**3. Producer** — inject the `Queue` bean for the queue you want to publish to (backends are
shared: `queue.getBackend()` returns the same `IQueueBackend` as the `bullMQBackendMap` entry):

```java
import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

@Service
public class EmailProducer {

  private final Queue emails;

  public EmailProducer(@Qualifier("bullMQQueues") Map<String, Queue> queues) {
    this.emails = queues.get("emails");
  }

  public CompletionStage<Job> sendWelcomeEmail(String userId) {
    return emails.add(
        "welcome-email",
        "{\"userId\":\"" + userId + "\"}");
  }
}
```

Default job options from `bullmq.queues.emails.default-job-options` are applied
automatically; pass a `JobsOptions` argument to `add(...)` to override them per job.

**4. Worker** — use `WorkerFactory` to create a programmatic worker. It reuses the queue's
backend (no extra Redis connections), applies metrics/tracing/MDC decoration, and registers
the worker with the lifecycle registry so it starts and stops with the application context:

```java
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.spring.lifecycle.WorkerFactory;
import java.util.concurrent.CompletableFuture;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WorkerConfig {

  @Bean
  Worker emailWorker(WorkerFactory workerFactory) {
    return workerFactory.createWorker(
        "emails",
        null,
        job -> CompletableFuture.completedFuture("sent:" + job.getId()));
  }
}
```

Pass `null` for queue options to use `bullmq.worker.*` defaults, or supply explicit
`WorkerOptions` as the fourth argument. The worker is started when the context starts and
closed gracefully on shutdown (see *Graceful shutdown* below).

**5. Consume results** — the `QueueEvents` bean for the queue delivers typed events:

```java
import io.github.taskforcesh.bullmq.QueueEvents;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

@Component
public class EmailEventWatcher {

  public EmailEventWatcher(@Qualifier("bullMQQueueEvents") Map<String, QueueEvents> events) {
    QueueEvents emails = events.get("emails");
    emails.on("completed", entry ->
        System.out.println("job " + entry.jobId + " completed"));
    emails.start();
  }
}
```

Instead of steps 4–5 you can declare an annotated worker/listener (next section); both styles
can coexist on different queues. The beans available for injection are:

| Bean | Type | Description |
|------|------|-------------|
| `bullMQBackendMap` | `Map<String, IQueueBackend>` | One backend per configured queue |
| *(default)* | `IQueueBackend` | Backend of the first configured queue |
| `bullMQQueues` | `Map<String, Queue>` | One `Queue` per configured queue, connected |
| `bullMQQueueEvents` | `Map<String, QueueEvents>` | One `QueueEvents` per configured queue |
| `bullMQWorkerFactory` | `WorkerFactory` | Creates lifecycle-managed workers |
| `bullMQLifecycleRegistry` | `SmartLifecycleRegistry` | Queues, events and workers in one place |

### Annotated workers and listeners

```java
import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.model.EventEntry;
import io.github.taskforcesh.bullmq.spring.CancellationToken;
import io.github.taskforcesh.bullmq.spring.annotation.BullListener;
import io.github.taskforcesh.bullmq.spring.annotation.BullWorker;
import io.github.taskforcesh.bullmq.spring.annotation.JobData;
import io.github.taskforcesh.bullmq.spring.annotation.JobId;
import io.github.taskforcesh.bullmq.spring.annotation.OnCompleted;
import io.github.taskforcesh.bullmq.spring.annotation.OnFailed;
import io.github.taskforcesh.bullmq.spring.annotation.QueueName;
import org.springframework.stereotype.Component;

@Component
public class EmailJobs {

  @BullWorker(queue = "emails", concurrency = 5, limiterMax = 10, limiterDuration = 1000)
  public String processEmail(
      @JobData String data,
      @JobId String jobId,
      @QueueName String queueName,
      CancellationToken token) {
    if (token.isCancellationRequested()) {
      token.throwIfCancellationRequested();
    }
    return "sent:" + jobId;
  }

  @OnCompleted(queue = "emails")
  public void onCompleted(EventEntry event, @JobId String jobId) {
    // called when a job completes
  }

  @OnFailed(queue = "emails")
  public void onFailed(EventEntry event, @JobId String jobId) {
    // called when a job fails
  }

  @BullListener(queue = "emails", events = {"added", "delayed"})
  public void onEvents(EventEntry event) {
    // filtered listener
  }

  @BullListener(queue = "emails", startFromBeginning = true)
  public void onAllEvents(EventEntry event) {
    // catch-all listener starting from the beginning of the event stream
  }
}
```

`@BullWorker` methods may declare parameters of type `Job`, `String` (raw job data),
`Map<String, Object>`, a POJO deserialized from the JSON job data, `CancellationToken`, or
parameters annotated with `@JobData`, `@JobId`, `@JobName` and `@QueueName`. Return values can be
`void`, a simple value or a `CompletionStage<?>`; exceptions thrown by the method fail the job.
Numeric attributes on the annotation override the `bullmq.worker.*` defaults when positive.

`@BullListener` handles one or more event types; an empty `events` array receives all events.
`@OnAdded`, `@OnWaiting`, `@OnActive`, `@OnDelayed`, `@OnCompleted`, `@OnFailed` and `@OnStalled`
register handlers for the corresponding queue event. Listener methods support `EventEntry`,
`@JobId`, `@JobName`, `@QueueName`, `@JobData`, `String` (job id) and `Map<String, Object>`.
Listeners share the queue's `QueueEvents` consumer unless `startFromBeginning = true` is set, in
which case the starter registers a dedicated consumer reading from `0-0` (started and closed with
the application context) so that listener still replays the stream when the shared consumer is
configured with `bullmq.events.last-event-id`. When a listener needs `@JobName` or job data that
the stream entry does not carry (for example `added` carries the job name, `progress` carries the
progress payload), the processor performs a bounded two-second `queue.getJob(jobId)` lookup during
dispatch and logs a warning if it times out; events that already include name/data skip the lookup.

### Metrics, tracing and logging

When a `MeterRegistry` bean is present, `BullMQMetricsAutoConfiguration` registers and updates
Micrometer metrics with `queue` and `worker` tags: `bullmq.jobs.enqueued`,
`bullmq.jobs.completed`, `bullmq.jobs.failed`, `bullmq.jobs.active`,
`bullmq.worker.concurrency`, `bullmq.queue.paused`, `bullmq.rate.limited` and
`bullmq.job.duration`.

When an OpenTelemetry `Tracer` bean is present, `BullMQTracingAutoConfiguration` automatically
wraps annotated and programmatic workers with `bullmq.job.process` spans carrying `bullmq.queue`,
`bullmq.job.id`, `bullmq.job.name`, `bullmq.job.attempt`, `bullmq.job.duration` and
`bullmq.job.result` attributes (and exception events on failure).

All starter logs use SLF4J. During job processing and listener invocation the MDC contains
`queue`, `jobId`, `workerId` and `attempt`; the previous values are restored afterwards. Add
these fields to the Spring log pattern, for example:

```yaml
logging:
  pattern:
    level: "%5p [%X{queue:-} %X{jobId:-} %X{workerId:-} %X{attempt:-}]"
```

### Graceful shutdown

On context close, `SmartLifecycleRegistry` stops workers first and waits up to
`bullmq.lifecycle.shutdown-timeout` for in-flight jobs to finish. When the timeout elapses, the
`CancellationToken` of active workers is cancelled; if `force-on-timeout` is `true` (default),
workers are force-closed and active jobs are left for stalled recovery. Otherwise the registry
keeps waiting until workers drain. Event consumers, queues and backends are closed afterwards in
that order.

## Testing with Testcontainers

Add the test-support module with test scope:

```xml
<dependency>
  <groupId>io.github.taskforcesh.bullmq</groupId>
  <artifactId>bullmq-test-support</artifactId>
  <scope>test</scope>
</dependency>
```

Extend `RedisTestBase` to start/reuse a Redis 7.2 Alpine container with AOF enabled:

```java
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.github.taskforcesh.bullmq.test.RedisTestBase;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class MyQueueIntegrationTest extends RedisTestBase {

  @Test
  void addsJobAgainstRedis() {
    var connection = ConnectionOptions.builder()
        .host(getRedisHost())
        .port(getRedisPort())
        .timeout(Duration.ofSeconds(30))
        .build();
    var queueBase = QueueBaseOptions.builder()
        .name("test-queue")
        .prefix("bull")
        .connection(connection)
        .build();
    IQueueBackend backend = BackendBuilder.create(connection, queueBase)
        .buildAndWaitReady(Duration.ofSeconds(30), Duration.ofMillis(100));

    try {
      Queue queue = new Queue(backend, "test-queue", "bull");
      var job = queue.add("demo", "{\"ok\":true}").toCompletableFuture().join();
      assertThat(job.getId()).isNotBlank();
    } finally {
      backend.close();
    }
  }
}
```

`RedisTestContainer` can also be used directly as a `@Container` field or instantiated
programmatically; it exposes `getRedisHost()`, `getRedisPort()` and `getRedisUri()`.

## Stress and performance

`StressIntegrationTest` enqueues 10,000 jobs and processes them with 50 workers (concurrency 4
per worker) against a Testcontainers `redis:7.2-alpine` instance with AOF enabled (measured
locally on JDK 17):

| Metric | Value |
|--------|-------|
| Jobs enqueued / processed / completed | 10,000 / 10,000 / 10,000 |
| Failed jobs | 0 |
| Worker errors | 0 |
| Elapsed | 18,204 ms |
| Throughput | 549.3 jobs/s |
| Latency p50 | 1.121 ms |
| Latency p95 | 2.243 ms |
| Latency p99 | 4.468 ms (threshold 100 ms) |
| Latency max | 16.058 ms |

No job loss, duplicate failure or stalled job was observed. The test runs as a Failsafe
integration test (`StressIntegrationTest`) when `verify` is executed with `-DskipITs=false`.

## Limitations and follow-ups

- **MessagePack integer width:** for integer values larger than `2^32`, `msgpackr` (Node) emits
  IEEE-754 float64 while the Java serializer emits uint64/integer widths. Values within the
  JavaScript safe integer range and all BullMQ option fields used today round-trip identically;
  this edge remains a known wire-level difference.
- **.NET runtime execution:** the C# SDK is not installed in the local environment and the .NET
  interop test was not run. Key names and hash fields are covered by fixtures derived from the C#
  `QueueKeys` source; binary opts/JSON compatibility is verified against Node.js (the source of
  the shared format).
- **Cross-runtime tests skip when prerequisites are missing:** regular `verify` runs skip the Node
  tests if `node` or `java/cross-runtime/node_modules` is absent. The `-Pcross-runtime` profile
  sets `bullmq.crossruntime.required=true`, turning missing prerequisites into failures; CI uses
  this profile in the `cross-runtime` job.
- **Coverage check is informational:** `haltOnFailure=false` is kept so coverage remains visible
  without blocking unrelated dependency builds; the line minimum is 0.90.
- **Distributed Redis modes:** Sentinel/Cluster connection configuration is covered by unit tests
  and builder validation but not against live Sentinel/Cluster topologies. Sentinel discovery
  requires both `sentinelMaster` and at least one `sentinelNode`; supplying only one of them is
  rejected with `IllegalArgumentException` instead of falling back to standalone.
- **Bounded reconnect approximation:** `enableOfflineQueue` maps to Lettuce `disconnectedBehavior`,
  `enableReadyCheck` maps to `pingBeforeActivateConnection`, and `retryStrategy` maps to reconnect
  delay/`autoReconnect`. Lettuce has no callback to stop reconnecting after `maxRetries`, so Java
  postpones attempts beyond the bound instead of terminating the reconnect loop; a
  `maxRetriesPerRequest` value other than the default `3` is rejected with `IllegalArgumentException`
  and callers should configure `retryStrategy` instead.
- **Forced shutdown recovery:** graceful `close()` requeues jobs fetched during shutdown;
  `close(true)` leaves active jobs for stalled recovery and suppresses task rejections observed
  while closing. Prefer graceful shutdown.
- **One-shot lifecycle:** `Worker` and `QueueEvents` throw `IllegalStateException` on `start()`
  after `close()`; create new instances instead. Closing before `start()` is a no-op.
- **Spring listener payload fetches:** listener methods that need job data or job name missing from
  the event stream entry perform a synchronous job lookup with a two-second timeout during dispatch
  and log a warning on timeout; events carrying the needed fields skip the lookup.

## IDE setup

- **IntelliJ IDEA**: open `java/pom.xml` as a Maven project, set the project SDK to JDK 17, and
  enable annotation processing for Spring configuration metadata.
- **VS Code**: open the `java/` directory with the Extension Pack for Java; Maven imports all
  modules.
- **Eclipse**: import existing Maven projects from `java/`.

## License

MIT License — see the repository `LICENSE` file for details.
