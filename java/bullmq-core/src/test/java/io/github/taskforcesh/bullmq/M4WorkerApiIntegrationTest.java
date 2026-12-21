package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.exception.DelayedException;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Covers M4 worker API helpers and the manual-delayed control-flow exception. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class M4WorkerApiIntegrationTest extends M3RedisTestSupport {

  private static final String QUEUE_NAME = "m4-worker-api-test";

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
  void workerApiHelpersAcceptListenersAndNullErrorHandler() throws Exception {
    Worker worker =
        Worker.create(
            queue,
            ignored -> CompletableFuture.completedFuture("ok"),
            WorkerOptions.builder().skipStalledCheck(true).build());
    AtomicReference<Throwable> errors = new AtomicReference<>();
    worker.setErrorHandler(errors::set);
    worker.setErrorHandler(null);
    assertThat(worker.onLockRenewalFailed(ids -> {}).onLocksRenewed(ids -> {})).isSameAs(worker);
    assertThat(worker.isRunning()).isFalse();
    await(worker.close(true));
    assertThat(errors.get()).isNull();
  }

  @Test
  @SuppressWarnings("unchecked")
  void expiredRateLimitIsClearedWithoutSleeping() throws Exception {
    Worker worker =
        Worker.create(
            queue,
            ignored -> CompletableFuture.completedFuture("ok"),
            WorkerOptions.builder().skipStalledCheck(true).build());
    try {
      Field limitUntil = Worker.class.getDeclaredField("limitUntil");
      limitUntil.setAccessible(true);
      ((AtomicLong) limitUntil.get(worker)).set(System.currentTimeMillis() - 1);
      Method waitForRateLimit = Worker.class.getDeclaredMethod("waitForRateLimit");
      waitForRateLimit.setAccessible(true);
      waitForRateLimit.invoke(worker);
      assertThat(((AtomicLong) limitUntil.get(worker)).get()).isZero();
    } finally {
      await(worker.close(true));
    }
  }

  @Test
  void queueEventsDefaultConstructorStartsOnlyOnceAndClosesCleanly() throws Exception {
    QueueEvents events = new QueueEvents(queue);
    try {
      events.start();
      events.start();
      assertThat(events.isRunning()).isTrue();
    } finally {
      await(events.close(Duration.ofSeconds(5)));
    }
    assertThat(events.isRunning()).isFalse();
  }

  @Test
  void delayedControlFlowExceptionKeepsJobDelayedWithoutFailingIt() throws Exception {
    await(queue.add("manual-delayed", "{}"));
    AtomicInteger calls = new AtomicInteger();
    Worker worker =
        Worker.create(
            queue,
            ignored -> {
              calls.incrementAndGet();
              throw new RuntimeException(DelayedException.DEFAULT_MESSAGE);
            },
            WorkerOptions.builder().skipStalledCheck(true).build());
    worker.setErrorHandler(error -> assertThat(error).hasMessage(DelayedException.DEFAULT_MESSAGE));
    worker.start();
    try {
      long deadline = System.currentTimeMillis() + 10_000;
      while (calls.get() == 0 && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
      assertThat(calls.get()).isGreaterThanOrEqualTo(1);
      assertThat(await(queue.getFailedCount())).isZero();
    } finally {
      await(worker.close(true));
    }
  }
}
