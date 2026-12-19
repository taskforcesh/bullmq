# BullMQ Java

Java port of BullMQ - a robust, fast, and reliable queue system built on Redis.

## Modules

| Module | Description |
|--------|-------------|
| `bullmq-core` | Core library with Redis backend, serialization, and job queue implementation |
| `bullmq-spring-boot-starter` | Spring Boot auto-configuration and integration |
| `bullmq-test-support` | Test utilities including Testcontainers-based Redis container |
| `bullmq-bom` | Bill of Materials for dependency management |

## Requirements

- Java 17+
- Maven 3.9+
- Docker (for integration tests with Testcontainers)

## Building

### Compile all modules
```bash
mvn -f java/pom.xml clean compile
```

### Run unit tests
```bash
mvn -f java/pom.xml test
```

### Run integration tests
```bash
mvn -f java/pom.xml verify -DskipITs=false
```

### Full build with all checks
```bash
mvn -f java/pom.xml clean verify
```

## Code Quality

### Checkstyle
```bash
mvn -f java/pom.xml checkstyle:check
```

### Spotless (formatting)
```bash
# Check formatting
mvn -f java/pom.xml spotless:check

# Apply formatting
mvn -f java/pom.xml spotless:apply
```

## IDE Setup

### IntelliJ IDEA
1. Import as Maven project: File → Open → select `java/pom.xml`
2. Enable annotation processing: Settings → Build → Compiler → Annotation Processors → Enable annotation processing
3. Set JDK 17 for the project: File → Project Structure → Project → SDK 17

### Eclipse
1. Import → Maven → Existing Maven Projects → select `java/` directory
2. Ensure Java 17 is configured in Preferences → Java → Installed JREs

### VS Code
1. Install "Extension Pack for Java"
2. Open `java/` folder
3. Maven will auto-detect the multi-module project

## Lua Scripts

Lua scripts are copied from `src/commands` (at repository root) to `bullmq-core/target/classes/lua/` during the `generate-resources` phase.

## Running with Testcontainers

Integration tests use Testcontainers with Redis 7.2 Alpine. Ensure Docker is running:

```bash
# Start Docker daemon if not running
sudo systemctl start docker

# Run integration tests
mvn -f java/pom.xml verify -DskipITs=false
```

## Dependency Management

Use the BOM in your project's `dependencyManagement`:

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

Then add dependencies without versions:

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

## Spring Boot Integration

Add the starter to your Spring Boot application:

```xml
<dependency>
    <groupId>io.github.taskforcesh.bullmq</groupId>
    <artifactId>bullmq-spring-boot-starter</artifactId>
</dependency>
```

Enable BullMQ in your configuration:

```yaml
bullmq:
  redis:
    host: localhost
    port: 6379
  queues:
    my-queue:
      default-job-options:
        attempts: 3
        backoff:
          type: exponential
          delay: 1000
```

## Quick Start

### 1. Add dependencies (Maven)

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

<dependencies>
  <dependency>
    <groupId>io.github.taskforcesh.bullmq</groupId>
    <artifactId>bullmq-core</artifactId>
  </dependency>
</dependencies>
```

### 2. Create a queue and add jobs

```java
import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;

import java.time.Duration;
import java.util.concurrent.CompletionStage;

public class QuickStart {
    public static void main(String[] args) {
        // Configure connection
        var connectionOpts = ConnectionOptions.builder()
            .host("localhost")
            .port(6379)
            .build();

        var queueOpts = QueueBaseOptions.builder()
            .name("my-queue")
            .prefix("bull")
            .connection(connectionOpts)
            .build();

        // Build backend
        var backend = BackendBuilder.create(connectionOpts, queueOpts)
            .buildAndWaitReady(Duration.ofSeconds(30), Duration.ofSeconds(1));

        var queue = new Queue(backend, "my-queue", queueOpts.prefix);

        // Add a job (AddJobOptions.builder() accepts every option)
        CompletionStage<String> jobIdFuture =
            queue.addJob("send-email", "{\"to\":\"user@example.com\",\"subject\":\"Hello\"}");

        String jobId = jobIdFuture.toCompletableFuture().join();
        System.out.println("Job added: " + jobId);

        // Process jobs with a worker (see Worker example below)
        // ...

        // Clean shutdown
        backend.close();
    }
}
```

### 3. Process jobs with a Worker

```java
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;
import io.github.taskforcesh.bullmq.opts.RateLimiterOptions;

// Create a queue and backend first (see section 2)
var queue = new Queue(backend, "my-queue", backend.getPrefix());

// Create worker with options
var workerOpts = WorkerOptions.builder()
    .concurrency(10)                          // Process up to 10 jobs concurrently
    .lockDuration(30000)                      // Lock job for 30 seconds
    .lockRenewalInterval(10000)               // Renew lock every 10 seconds
    .stalledInterval(30000)                   // Check for stalled jobs every 30 seconds
    .maxStalledCount(2)                       // Max times a job can be stalled before moving back to wait
    .limiter(RateLimiterOptions.builder()     // Rate limiting (optional)
        .max(100)
        .duration(60000)
        .groupKey("my-queue")
        .build())
    .build();

var worker = Worker.create(queue, job -> {
    String data = job.getDataString();
    System.out.println("Processing: " + data);
    
    // Your job logic here
    sendEmail(data);
    
    // Return result (will be stored as job return value)
    return CompletableFuture.completedFuture("email sent");
}, workerOpts);

worker.start();

// Graceful shutdown
Runtime.getRuntime().addShutdownHook(new Thread(() -> {
    worker.close(Duration.ofSeconds(30)).toCompletableFuture().join();
    backend.close();
}));
```

#### Worker with virtual threads (Java 21+)
```java
// Worker automatically uses virtual threads on Java 21+
// For high concurrency workloads, just increase the concurrency setting:
var workerOpts = WorkerOptions.builder()
    .concurrency(1000)  // Virtual threads handle this efficiently
    .build();
```

### 4. Use QueueEvents for real-time event consumption

```java
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.model.EventEntry;

// Create a QueueEvents consumer
var queueEvents = queue.createQueueEvents();

// Listen for specific events
queueEvents.on("completed", event -> {
    System.out.println("Job completed: " + event.jobId + " - " + event.jobName);
});

queueEvents.on("failed", event -> {
    System.out.println("Job failed: " + event.jobId + " - " + event.failedReason);
});

// Listen for all events
queueEvents.on(event -> {
    System.out.println("Event: " + event.event + " - Job: " + event.jobId);
});

// Start consuming events
queueEvents.start();

// Graceful shutdown
Runtime.getRuntime().addShutdownHook(new Thread(() -> {
    queueEvents.close(Duration.ofSeconds(10)).toCompletableFuture().join();
}));
```

#### QueueEvents with options
```java
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;

var queueEventsOpts = QueueEventsOptions.builder()
    .lastEventId("0-0")  // Resume from a saved stream ID
    .build();

var queueEvents = queue.createQueueEvents(queueEventsOpts);

queueEvents.on("added", event -> System.out.println("Job added: " + event.jobId));
queueEvents.on("progress", event -> System.out.println("Progress: " + event.jobId + " = " + event.progress));
queueEvents.on("stalled", event -> System.out.println("Job stalled: " + event.jobId));

queueEvents.start();
```

### 5. Use FlowProducer for job dependencies

```java
import io.github.taskforcesh.bullmq.FlowProducer;
import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.AddParentJobOptions;

var flowProducer = new FlowProducer(backend);

// Add a parent job
String parentId = backend.addJob(AddJobOptions.builder()
    .name("parent-job")
    .data("{\"orderId\": 123}")
    .build()).toCompletableFuture().join();

// Add child job that depends on parent
String childId = backend.addJob(AddJobOptions.builder()
    .name("child-job")
    .data("{\"email\": \"user@example.com\"}")
    .build()).toCompletableFuture().join();

// Create dependency
flowProducer.addParentJob(new AddParentJobOptions(
    parentId, "my-queue", childId, "my-queue", 
    "child-job", "{\"email\": \"user@example.com\"}", null
)).toCompletableFuture().join();

// Or use flow helpers for common patterns
List<String> jobIds = flowProducer.addFlow(List.of(
    AddJobOptions.builder().name("step1").data("{}").build(),
    AddJobOptions.builder().name("step2").data("{}").build(),
    AddJobOptions.builder().name("step3").data("{}").build()
)).toCompletableFuture().join();
```

### 6. Use JobScheduler for repeatable/cron jobs

```java
import io.github.taskforcesh.bullmq.JobScheduler;
import io.github.taskforcesh.bullmq.opts.RepeatOptions;

var scheduler = new JobScheduler(backend, "my-queue");

// Add a job that runs every 5 minutes
scheduler.addRepeatableJob(
    "cleanup-job",
    "{\"retentionDays\": 30}",
    5 * 60 * 1000, // 5 minutes in ms
    RepeatOptions.builder().build()
).toCompletableFuture().join();

// Add a cron job (daily at midnight)
scheduler.addCronJob(
    "daily-report",
    "{\"reportType\": \"daily\"}",
    "0 0 * * *", // Cron expression
    RepeatOptions.builder().tz("UTC").build()
).toCompletableFuture().join();

// Add a one-time delayed job (runs once after 1 hour)
scheduler.addDelayedJob(
    "delayed-notification",
    "{\"userId\": 456}",
    60 * 60 * 1000, // 1 hour in ms
    RepeatOptions.builder().build()
).toCompletableFuture().join();

// List all schedulers
List<SchedulerData> schedulers = scheduler.getJobSchedulers(0, 10).toCompletableFuture().join();

// Remove a scheduler
scheduler.removeJobScheduler("cleanup-job:every:300000").toCompletableFuture().join();
```

### 7. Spring Boot Integration

Add the starter:
```xml
<dependency>
  <groupId>io.github.taskforcesh.bullmq</groupId>
  <artifactId>bullmq-spring-boot-starter</artifactId>
</dependency>
```

Configure in `application.yml`:
```yaml
bullmq:
  redis:
    host: localhost
    port: 6379
    password: ""  # optional
    database: 0
    client-name: "bullmq-java"
    timeout: 5s
    use-ssl: false
  prefix: "bull"
  queues:
    my-queue:
      default-job-options:
        attempts: 3
        backoff:
          type: exponential
          delay: 1000
      settings:
        max-jobs-per-dispatch: 100
      limiter:
        max: 1000
        duration: 60000
        group-key: "my-queue"
    emails:
      default-job-options:
        attempts: 5
        priority: 1
```

#### 7.1. Using `@BullWorker` annotation

```java
@Component
public class EmailWorker {
    
    @BullWorker(
        queue = "emails",
        concurrency = 10,
        lockDuration = 30000,
        lockRenewalInterval = 10000,
        stalledInterval = 30000,
        maxStalledCount = 2
    )
    public String processEmail(Job job) {
        String emailData = job.getDataString();
        // process email logic here
        return "email sent";
    }
}
```

**@BullWorker attributes:**
| Attribute | Default | Description |
|-----------|---------|-------------|
| `queue` | "default" | Queue name to process |
| `concurrency` | 1 | Max concurrent jobs |
| `lockDuration` | 30000 | Job lock duration (ms) |
| `lockRenewalInterval` | 10000 | Lock renewal interval (ms) |
| `stalledInterval` | 30000 | Stalled check interval (ms) |
| `maxStalledCount` | 2 | Max stalled before retry |
| `skipStalledCheck` | false | Skip stalled detection |
| `limiterMax` | 0 | Rate limiter max jobs |
| `limiterDuration` | 0 | Rate limiter window (ms) |
| `limiterGroupKey` | "" | Rate limiter group key |

#### 7.2. Using `@BullListener` for event consumption

```java
@Component
public class JobEventListener {
    
    @BullListener(queue = "my-queue", events = {"completed", "failed"})
    public void onJobEvent(EventEntry event) {
        System.out.println("Event: " + event.event + " - Job: " + event.jobId);
    }
    
    @BullListener(queue = "emails", events = {"progress"})
    public void onProgress(EventEntry event) {
        System.out.println("Job progress: " + event.jobId + " = " + event.progress);
    }
}
```

**@BullListener attributes:**
| Attribute | Default | Description |
|-----------|---------|-------------|
| `queue` | "default" | Queue name to listen to |
| `events` | {} | Event types (empty = all) |
| `startFromBeginning` | false | Start from stream beginning |

#### 7.3. Programmatic Worker/QueueEvents creation

```java
@Service
public class QueueService {
    
    private final io.github.taskforcesh.bullmq.spring.lifecycle.BullMQLifecycleAutoConfiguration.WorkerFactory workerFactory;
    private final io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.BullMQMetricsBinder metricsBinder;
    private final io.github.taskforcesh.bullmq.spring.BullMQProperties properties;
    
    public QueueService(
        io.github.taskforcesh.bullmq.spring.lifecycle.BullMQLifecycleAutoConfiguration.WorkerFactory workerFactory,
        io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.BullMQMetricsBinder metricsBinder,
        io.github.taskforcesh.bullmq.spring.BullMQProperties properties
    ) {
        this.workerFactory = workerFactory;
        this.metricsBinder = metricsBinder;
        this.properties = properties;
    }
    
    public void setupWorker() {
        var queueOpts = io.github.taskforcesh.bullmq.opts.QueueBaseOptions.builder()
            .name("my-queue")
            .prefix(properties.getPrefix())
            .connection(properties.getRedis().toConnectionOptions())
            .build();
        
        Worker worker = workerFactory.createWorker("my-queue", queueOpts, job -> {
            String data = job.getDataString();
            // process job
            return CompletableFuture.completedFuture("done");
        });
        
        // Register metrics
        metricsBinder.registerWorkerMetrics("my-worker", worker);
    }
}
```

#### 7.4. Distributed Tracing with OpenTelemetry

```java
@Service
public class TracedQueueService {
    
    private final io.github.taskforcesh.bullmq.spring.tracing.BullMQTracingAutoConfiguration.BullMQTracer tracer;
    
    public TracedQueueService(io.github.taskforcesh.bullmq.spring.tracing.BullMQTracingAutoConfiguration.BullMQTracer tracer) {
        this.tracer = tracer;
    }
    
    public void addTracedJob(String queueName, String jobName, String data) {
        Span span = tracer.startJobEnqueueSpan(queueName, jobName);
        try (Scope scope = span.makeCurrent()) {
            // Add job - span automatically captures queue/job attributes
        } finally {
            span.end();
        }
    }
    
    public Worker createTracedWorker(Queue queue, Function<Job, CompletionStage<String>> processor) {
        return tracer.createTracedWorker(queue, processor, WorkerOptions.builder().build());
    }
}
```

Enable tracing in `application.yml`:
```yaml
management:
  tracing:
    sampling:
      probability: 1.0
  otlp:
    tracing:
      endpoint: http://localhost:4318/v1/traces
```

### 8. Testing with Testcontainers

```xml
<dependency>
  <groupId>io.github.taskforcesh.bullmq</groupId>
  <artifactId>bullmq-test-support</artifactId>
  <scope>test</scope>
</dependency>
```

```java
@SpringBootTest
@Testcontainers
class MyQueueTest {
    
    @Container
    static RedisTestContainer redis = new RedisTestContainer("redis:7.2-alpine");
    
    @Autowired
    IQueueBackend backend;
    
    @Test
    void testAddJob() {
        var queue = new Queue(backend, "test-queue", backend.getPrefix());
        String jobId = queue.addJob("test-job", "test-data").toCompletableFuture().join();
        
        assertNotNull(jobId);
    }
}
```

#### 8.1. Testing Workers with `@BullWorker`

```java
@SpringBootTest
@Testcontainers
class WorkerIntegrationTest {
    
    @Container
    static RedisTestContainer redis = new RedisTestContainer("redis:7.2-alpine");
    
    @Autowired
    IQueueBackend backend;
    
    @Autowired
    BullMQLifecycleAutoConfiguration.SmartLifecycleRegistry lifecycleRegistry;
    
    @Test
    void testWorkerProcessing() throws Exception {
        // Add test job
        var queue = new Queue(backend, "test-queue", backend.getPrefix());
        String jobId = queue.addJob("test-job", "{\"message\": \"hello\"}").toCompletableFuture().join();
        
        // Wait for processing
        Thread.sleep(2000);
        
        // Verify job completed
        JobState state = queue.getState(jobId).toCompletableFuture().join();
        assertEquals(JobState.COMPLETED, state);
    }
}
```

#### 8.2. Testing with QueueEvents

```java
@SpringBootTest
@Testcontainers
class QueueEventsTest {
    
    @Container
    static RedisTestContainer redis = new RedisTestContainer("redis:7.2-alpine");
    
    @Autowired
    IQueueBackend backend;
    
    @Test
    void testQueueEvents() throws Exception {
        Queue queue = new Queue(backend, "test-queue", backend.getPrefix());
        QueueEvents queueEvents = queue.createQueueEvents();
        
        CountDownLatch latch = new CountDownLatch(1);
        EventEntry receivedEvent = new AtomicReference<>();
        
        queueEvents.on("added", event -> {
            receivedEvent.set(event);
            latch.countDown();
        });
        
        queueEvents.start();
        
        // Add a job
        queue.addJob("event-job", "test").toCompletableFuture().join();
        
        // Wait for event
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals("added", receivedEvent.get().event);
        
        queueEvents.close(Duration.ofSeconds(5)).toCompletableFuture().join();
    }
}
```

#### 8.3. Testing Metrics

```java
@SpringBootTest
@Testcontainers
class MetricsTest {
    
    @Container
    static RedisTestContainer redis = new RedisTestContainer("redis:7.2-alpine");
    
    @Autowired
    MeterRegistry meterRegistry;
    
    @Autowired
    BullMQMetricsAutoConfiguration.BullMQMetricsBinder metricsBinder;
    
    @Test
    void testMetricsRegistered() {
        Queue queue = new Queue(backend, "metrics-queue", backend.getPrefix());
        metricsBinder.registerQueueMetrics("metrics-queue", queue);
        
        // Verify metrics exist
        assertNotNull(meterRegistry.get("bullmq.queue.metrics_queue.jobs.waiting").gauge());
        assertNotNull(meterRegistry.get("bullmq.queue.metrics_queue.size").gauge());
    }
}
```

## License

MIT License - see LICENSE file for details.