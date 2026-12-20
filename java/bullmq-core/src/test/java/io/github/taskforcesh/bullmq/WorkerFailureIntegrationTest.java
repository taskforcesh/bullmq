package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Integration tests for worker failure handling, backoff retries and unrecoverable errors. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkerFailureIntegrationTest extends M3RedisTestSupport {

  private static final String QUEUE_NAME = "m3-worker-failure-test";

  private RedisBackend backend;
  private Queue queue;

  @BeforeAll
  void setup() {
    backend = createBackend(QUEUE_NAME);
    queue = new Queue(backend, QUEUE_NAME, PREFIX);
  }

  @BeforeEach
  void flush() {
    backend.getConnection().flushAll();
  }

  @AfterAll
  void teardown() {
    if (backend != null) {
      backend.close();
    }
  }

  private JobData awaitState(String jobId, JobState expected, long timeoutMillis) throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMillis;
    JobData last = null;
    while (System.currentTimeMillis() < deadline) {
      JobState state = await(queue.getState(jobId));
      if (state == expected) {
        return await(queue.getJob(jobId));
      }
      last = await(queue.getJob(jobId));
      Thread.sleep(15);
    }
    throw new AssertionError(
        "Timed out waiting for " + jobId + " to reach " + expected + ", last=" + last);
  }

  @Test
  void retriesImmediatelyUntilAttemptsAreExhaustedWithoutBackoff() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    Job job = await(queue.add("no-backoff", "{}", JobsOptions.builder().attempts(2).build()));
    Worker worker =
        Worker.create(
            queue,
            ignored -> {
              calls.incrementAndGet();
              return CompletableFuture.failedFuture(new RuntimeException("boom"));
            });
    worker.start();
    try {
      JobData failed = awaitState(job.getId(), JobState.FAILED, 10_000);
      assertThat(calls).hasValue(2);
      assertThat(failed.attemptsMade).isEqualTo(2);
      assertThat(failed.failedReason).isEqualTo("boom");
    } finally {
      await(worker.close());
    }
  }

  @Test
  void fixedBackoffDelaysRetryBeforeExhaustingAttempts() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    Job job =
        await(
            queue.add(
                "fixed-backoff",
                "{}",
                JobsOptions.builder().attempts(2).backoff(BackoffOptions.fixed(300)).build()));
    Worker worker =
        Worker.create(
            queue,
            ignored -> {
              calls.incrementAndGet();
              return CompletableFuture.failedFuture(new RuntimeException("delayed-boom"));
            });
    worker.start();
    try {
      JobData delayed = awaitState(job.getId(), JobState.DELAYED, 5_000);
      assertThat(delayed.failedReason).isEqualTo("delayed-boom");
      JobData failed = awaitState(job.getId(), JobState.FAILED, 10_000);
      assertThat(calls).hasValue(2);
      assertThat(failed.attemptsMade).isEqualTo(2);
    } finally {
      await(worker.close());
    }
  }

  @Test
  void supportsNumericMapAndUnknownBackoffOptions() throws Exception {
    Job numeric =
        await(
            queue.add(
                "numeric-backoff", "{}", JobsOptions.builder().attempts(2).backoff(40L).build()));
    Job invalidJitter =
        await(
            queue.add(
                "jitter-backoff",
                "{}",
                JobsOptions.builder()
                    .attempts(2)
                    .backoff(Map.of("type", "fixed", "delay", 30, "jitter", 2.0))
                    .build()));
    Job unknown =
        await(
            queue.add(
                "unknown-backoff",
                "{}",
                JobsOptions.builder().attempts(2).backoff("custom-unknown").build()));

    AtomicInteger calls = new AtomicInteger();
    Worker worker =
        Worker.create(
            queue,
            ignored -> {
              calls.incrementAndGet();
              return CompletableFuture.failedFuture(new RuntimeException("retry-me"));
            });
    worker.start();
    try {
      awaitState(numeric.getId(), JobState.FAILED, 10_000);
      awaitState(invalidJitter.getId(), JobState.FAILED, 10_000);
      awaitState(unknown.getId(), JobState.FAILED, 10_000);
      assertThat(calls).hasValue(6);
    } finally {
      await(worker.close());
    }
  }

  @Test
  void customStrategyNegativeDelayAndUnrecoverableErrorsFailImmediately() throws Exception {
    Job custom =
        await(
            queue.add(
                "custom-backoff",
                "{}",
                JobsOptions.builder()
                    .attempts(5)
                    .backoff(BackoffOptions.builder().type("custom").delay(0).build())
                    .build()));
    Job fatal = await(queue.add("fatal", "{}", JobsOptions.builder().attempts(5).build()));

    AtomicInteger calls = new AtomicInteger();
    WorkerOptions options =
        WorkerOptions.builder()
            .backoffStrategy(
                (attemptsMade, type, error, job) -> {
                  assertThat(type).isEqualTo("custom");
                  return CompletableFuture.completedFuture(-1L);
                })
            .build();
    Worker worker =
        Worker.create(
            queue,
            job -> {
              calls.incrementAndGet();
              if ("fatal".equals(job.getName())) {
                return CompletableFuture.failedFuture(new Worker.UnrecoverableException("fatal"));
              }
              return CompletableFuture.failedFuture(new RuntimeException("custom-boom"));
            },
            options);
    worker.start();
    try {
      JobData customFailed = awaitState(custom.getId(), JobState.FAILED, 10_000);
      JobData fatalFailed = awaitState(fatal.getId(), JobState.FAILED, 10_000);
      assertThat(calls).hasValue(2);
      assertThat(customFailed.attemptsMade).isEqualTo(1);
      assertThat(fatalFailed.attemptsMade).isEqualTo(1);
    } finally {
      await(worker.close());
    }
  }
}
