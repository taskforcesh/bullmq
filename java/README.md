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
import io.github.taskforcesh.bullmq.opts.QueueOptions;

import java.time.Duration;
import java.util.concurrent.CompletionStage;

public class QuickStart {
    public static void main(String[] args) {
        // Configure connection
        var connectionOpts = ConnectionOptions.builder()
            .host("localhost")
            .port(6379)
            .build();

        var queueOpts = QueueOptions.builder()
            .name("my-queue")
            .prefix("bull")
            .connection(connectionOpts)
            .build();

        // Build backend
        var backend = BackendBuilder.create(connectionOpts, queueOpts)
            .buildAndWaitReady(Duration.ofSeconds(30), Duration.ofSeconds(1));

        // Add a job
        CompletionStage<String> jobIdFuture = backend.addJob(AddJobOptions.builder()
            .name("send-email")
            .data("{\"to\":\"user@example.com\",\"subject\":\"Hello\"}")
            .priority(1)
            .attempts(3)
            .backoff(BackoffOptions.exponential(1000))
            .build());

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
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.WorkerOptions;
import io.github.taskforcesh.bullmq.opts.RateLimiterOptions;

// Create a queue and backend first (see section 2)
var queue = new Queue(backend, "my-queue");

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

var worker = Worker.create(queue, workerOpts, job -> {
    String data = job.getData();
    System.out.println("Processing: " + data);
    
    // Your job logic here
    sendEmail(data);
    
    // Return result (will be stored as job return value)
    return CompletableFuture.completedFuture("email sent");
});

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
    System.out.println("Job completed: " + event.getJobId() + " - " + event.getJobName());
});

queueEvents.on("failed", event -> {
    System.out.println("Job failed: " + event.getJobId() + " - " + event.getFailedReason());
});

// Listen for all events
queueEvents.on(event -> {
    System.out.println("Event: " + event.getEvent() + " - Job: " + event.getJobId());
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
    .startFrom("0-0")  // Start from beginning of stream
    .build();

var queueEvents = queue.createQueueEvents(queueEventsOpts);

queueEvents.on("added", event -> System.out.println("Job added: " + event.getJobId()));
queueEvents.on("progress", event -> System.out.println("Progress: " + event.getJobId() + " = " + event.getJobData()));
queueEvents.on("stalled", event -> System.out.println("Job stalled: " + event.getJobId()));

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
  queues:
    my-queue:
      default-job-options:
        attempts: 3
        backoff:
          type: exponential
          delay: 1000
```

Use `@BullWorker` annotation:
```java
@Component
public class EmailWorker {
    
    @BullWorker(queue = "my-queue")
    public void processEmail(JobData job) {
        String email = job.getData();
        // process email
    }
}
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
    static RedisContainer redis = new RedisContainer("redis:7-alpine");
    
    @Autowired
    IQueueBackend backend;
    
    @Test
    void testAddJob() {
        String jobId = backend.addJob(AddJobOptions.builder()
            .name("test-job")
            .data("test-data")
            .build()).toCompletableFuture().join();
        
        assertNotNull(jobId);
    }
}
```

## License

MIT License - see LICENSE file for details.