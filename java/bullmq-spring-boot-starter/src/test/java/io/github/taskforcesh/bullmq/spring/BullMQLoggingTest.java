package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.spring.annotation.BullWorker;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

@SpringBootTest(
    classes = {SpringBootTestApplication.class, BullMQLoggingTest.LoggingConfig.class},
    properties = {
      "bullmq.prefix=logging",
      "bullmq.events.blocking-timeout=300",
      "bullmq.worker.lock-renewal-interval=0",
      "bullmq.queues.logging.default-job-options.attempts=1"
    })
class BullMQLoggingTest extends SpringTestSupport {

  @Autowired
  @Qualifier("bullMQQueues")
  private Map<String, Queue> queues;

  @Autowired private LoggingWorker worker;

  private final Logger workerLogger = (Logger) LoggerFactory.getLogger(LoggingWorker.class);
  private final Logger decoratorLogger =
      (Logger) LoggerFactory.getLogger(BullMQProcessorDecorator.class);
  private final ListAppender<ILoggingEvent> workerAppender = new ListAppender<>();
  private final ListAppender<ILoggingEvent> decoratorAppender = new ListAppender<>();

  @BeforeEach
  void attachAppenders() {
    workerAppender.start();
    decoratorAppender.start();
    workerLogger.addAppender(workerAppender);
    decoratorLogger.addAppender(decoratorAppender);
  }

  @AfterEach
  void detachAppenders() {
    workerLogger.detachAppender(workerAppender);
    decoratorLogger.detachAppender(decoratorAppender);
  }

  @Test
  void populatesMdcDuringProcessorInvocation() throws Exception {
    Queue queue = queues.get("logging");
    Job job = queue.add("log-job", "{}").toCompletableFuture().get(10, TimeUnit.SECONDS);
    assertThat(awaitState(queue, job.getId(), JobState.COMPLETED)).isTrue();

    ILoggingEvent event = awaitWorkerLog(job.getId());
    Map<String, String> mdc = event.getMDCPropertyMap();
    assertThat(mdc.get(BullMQMdc.QUEUE)).isEqualTo("logging");
    assertThat(mdc.get(BullMQMdc.JOB_ID)).isEqualTo(job.getId());
    assertThat(mdc.get(BullMQMdc.WORKER_ID)).isNotBlank();
    assertThat(mdc.get(BullMQMdc.ATTEMPT)).isEqualTo("1");

    // MDC must not leak onto the test thread after processing.
    assertThat(org.slf4j.MDC.get(BullMQMdc.JOB_ID)).isNull();
  }

  @Test
  void logsFailuresWithMdcAndIncrementingAttempts() throws Exception {
    Queue queue = queues.get("logging");
    Job job =
        queue
            .add(
                "fail-log", "{}", JobsOptions.builder().attempts(2).delay(0L).backoff(null).build())
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
    assertThat(awaitState(queue, job.getId(), JobState.FAILED)).isTrue();

    List<ILoggingEvent> failures = awaitDecoratorLogs(job.getId(), 2);
    assertThat(failures).hasSize(2);
    assertThat(failures)
        .extracting(event -> event.getMDCPropertyMap().get(BullMQMdc.ATTEMPT))
        .containsExactly("1", "2");
    assertThat(failures)
        .allSatisfy(
            event -> {
              assertThat(event.getMDCPropertyMap().get(BullMQMdc.QUEUE)).isEqualTo("logging");
              assertThat(event.getMDCPropertyMap().get(BullMQMdc.JOB_ID)).isEqualTo(job.getId());
              assertThat(event.getMDCPropertyMap().get(BullMQMdc.WORKER_ID)).isNotBlank();
              assertThat(event.getThrowableProxy()).isNotNull();
              assertThat(event.getThrowableProxy().getMessage()).contains("log-boom");
            });
  }

  private ILoggingEvent awaitWorkerLog(String jobId) throws Exception {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline) {
      for (ILoggingEvent event : workerAppender.list) {
        if (jobId.equals(event.getMDCPropertyMap().get(BullMQMdc.JOB_ID))) {
          return event;
        }
      }
      Thread.sleep(25);
    }
    throw new AssertionError("No worker log with jobId " + jobId);
  }

  private List<ILoggingEvent> awaitDecoratorLogs(String jobId, int count) throws Exception {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline) {
      List<ILoggingEvent> matching =
          decoratorAppender.list.stream()
              .filter(event -> jobId.equals(event.getMDCPropertyMap().get(BullMQMdc.JOB_ID)))
              .collect(Collectors.toList());
      if (matching.size() >= count) {
        return matching;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("Expected " + count + " decorator logs for jobId " + jobId);
  }

  private static boolean awaitState(Queue queue, String jobId, JobState expected) throws Exception {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline) {
      JobState state = queue.getState(jobId).toCompletableFuture().get(5, TimeUnit.SECONDS);
      if (state == expected) {
        return true;
      }
      Thread.sleep(25);
    }
    return false;
  }

  @Configuration
  static class LoggingConfig {

    @Bean
    LoggingWorker loggingWorker() {
      return new LoggingWorker();
    }
  }

  public static class LoggingWorker {

    private static final org.slf4j.Logger log = LoggerFactory.getLogger(LoggingWorker.class);
    private final AtomicInteger invocations = new AtomicInteger();

    @BullWorker(queue = "logging")
    public String process(Job job) {
      invocations.incrementAndGet();
      log.info("Processing job {}", job.getName());
      if ("fail-log".equals(job.getName())) {
        throw new IllegalStateException("log-boom");
      }
      return "ok";
    }
  }
}
