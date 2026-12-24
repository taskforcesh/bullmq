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
  90% lines and 70% branches (informational, `haltOnFailure=false`).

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
fixtures independently of Node.js.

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
processed id via `QueueEventsOptions.builder().lastEventId(events.getLastEventId())`.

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
| `bullmq.redis.*` | Standalone, Sentinel and Cluster connection settings |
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

## IDE setup

- **IntelliJ IDEA**: open `java/pom.xml` as a Maven project, set the project SDK to JDK 17, and
  enable annotation processing for Spring configuration metadata.
- **VS Code**: open the `java/` directory with the Extension Pack for Java; Maven imports all
  modules.
- **Eclipse**: import existing Maven projects from `java/`.

## License

MIT License — see the repository `LICENSE` file for details.
