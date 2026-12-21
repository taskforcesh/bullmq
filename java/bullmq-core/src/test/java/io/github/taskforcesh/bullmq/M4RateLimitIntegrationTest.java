package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Integration tests for manual and limiter-based rate limiting. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class M4RateLimitIntegrationTest extends M3RedisTestSupport {

  private static final String QUEUE_NAME = "m4-rate-limit-test";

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

  @Test
  void queueRateLimitSetsAndRemovesTheWindow() {
    await(queue.rateLimit(5_000));
    long ttl = await(queue.getRateLimitTtl(1, 1000));
    assertThat(ttl).isPositive().isLessThanOrEqualTo(5_000);

    assertThat(await(backend.isRateLimited(queue.getKeys().getLimiterKey(), 1, 1000))).isTrue();
    assertThat(await(queue.removeRateLimitKey())).isTrue();
    assertThat(await(queue.getRateLimitTtl(1, 1000))).isLessThanOrEqualTo(0L);
    assertThat(await(queue.removeRateLimitKey())).isFalse();
  }

  @Test
  void rateLimitExceptionRequeuesWithoutConsumingAnAttempt() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    AtomicReference<Worker> workerRef = new AtomicReference<>();
    AtomicReference<JobState> stateWhileLimited = new AtomicReference<>();
    AtomicInteger failures = new AtomicInteger();
    AtomicReference<Throwable> errors = new AtomicReference<>();

    Worker worker =
        Worker.create(
            queue,
            job -> {
              int call = calls.incrementAndGet();
              if (call == 1) {
                workerRef.get().rateLimitAndThrow(600);
              }
              return CompletableFuture.completedFuture("done");
            },
            WorkerOptions.builder().skipStalledCheck(true).build());
    workerRef.set(worker);
    worker.setErrorHandler(errors::set);

    Job job = await(queue.add("limited", "{}", JobsOptions.builder().attempts(1).build()));
    worker.start();
    try {
      long deadline = System.currentTimeMillis() + 5_000;
      while (calls.get() == 0 && System.currentTimeMillis() < deadline) {
        Thread.sleep(10);
      }
      assertThat(calls.get()).isEqualTo(1);

      long requeueDeadline = System.currentTimeMillis() + 5_000;
      JobData waiting = null;
      while (stateWhileLimited.get() != JobState.WAITING
          && System.currentTimeMillis() < requeueDeadline) {
        stateWhileLimited.set(await(queue.getState(job.getId())));
        if (stateWhileLimited.get() == JobState.WAITING) {
          waiting = await(queue.getJob(job.getId()));
        }
        Thread.sleep(10);
      }
      assertThat(stateWhileLimited.get()).isEqualTo(JobState.WAITING);
      assertThat(waiting).isNotNull();
      assertThat(waiting.attemptsMade).isZero();
      assertThat(waiting.failedReason).isNull();

      deadline = System.currentTimeMillis() + 10_000;
      while (await(queue.getState(job.getId())) != JobState.COMPLETED
          && System.currentTimeMillis() < deadline) {
        Thread.sleep(15);
      }
      assertThat(await(queue.getState(job.getId()))).isEqualTo(JobState.COMPLETED);
      assertThat(calls).hasValue(2);
      assertThat(await(queue.getJob(job.getId())).attemptsMade).isEqualTo(1);
      assertThat(failures.get()).isZero();
      assertThat(errors.get()).isNull();
    } finally {
      await(worker.close(true));
    }
  }

  @Test
  void limiterCapsThroughput() throws Exception {
    List<AddJobOptions> jobs = new java.util.ArrayList<>();
    for (int i = 0; i < 6; i++) {
      jobs.add(AddJobOptions.builder().name("limited").data("{\"i\":" + i + "}").build());
    }
    await(queue.addBulk(jobs));

    CountDownLatch allDone = new CountDownLatch(6);
    WorkerOptions options =
        WorkerOptions.builder()
            .skipStalledCheck(true)
            .concurrency(4)
            .limiter(
                io.github.taskforcesh.bullmq.opts.RateLimiterOptions.builder()
                    .max(2)
                    .duration(1000)
                    .build())
            .build();
    Worker worker =
        Worker.create(
            queue,
            ignored -> {
              allDone.countDown();
              return CompletableFuture.completedFuture("ok");
            },
            options);
    long started = System.currentTimeMillis();
    worker.start();
    try {
      assertThat(allDone.await(20, TimeUnit.SECONDS)).isTrue();
      assertThat(System.currentTimeMillis() - started).isGreaterThanOrEqualTo(1800);
    } finally {
      await(worker.close(true));
    }
  }
}
