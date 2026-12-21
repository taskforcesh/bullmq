package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.EventEntry;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Integration tests for QueueEvents consumption, immediate close and lastEventId resume. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class M4QueueEventsIntegrationTest extends M3RedisTestSupport {

  private static final String QUEUE_NAME = "m4-queue-events-test";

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
  void consumesCompletedFailedAddedAndCatchAllEvents() throws Exception {
    CountDownLatch added = new CountDownLatch(2);
    CountDownLatch completed = new CountDownLatch(1);
    CountDownLatch failed = new CountDownLatch(1);
    CountDownLatch all = new CountDownLatch(4);
    AtomicReference<Throwable> errors = new AtomicReference<>();
    List<EventEntry> events = new CopyOnWriteArrayList<>();

    QueueEvents queueEvents =
        queue.createQueueEvents(QueueEventsOptions.builder().blockingTimeout(5000).build());
    queueEvents.on("added", entry -> added.countDown());
    queueEvents.on("completed", entry -> completed.countDown());
    queueEvents.on("failed", entry -> failed.countDown());
    queueEvents.on(
        entry -> {
          events.add(entry);
          all.countDown();
        });
    queueEvents.start();
    try {
      Job ok = await(queue.add("ok", "{}"));
      Job bad = await(queue.add("bad", "{}"));
      Worker worker =
          Worker.create(
              queue,
              job -> {
                if ("bad".equals(job.getName())) {
                  return CompletableFuture.failedFuture(new RuntimeException("boom"));
                }
                return CompletableFuture.completedFuture("done");
              },
              WorkerOptions.builder().skipStalledCheck(true).build());
      worker.setErrorHandler(errors::set);
      worker.start();
      try {
        assertThat(added.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(completed.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(failed.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(all.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(events)
            .extracting(entry -> entry.event)
            .contains("added", "completed", "failed");
        assertThat(events).anySatisfy(entry -> assertThat(entry.jobId).isEqualTo(ok.getId()));
        assertThat(events).anySatisfy(entry -> assertThat(entry.jobId).isEqualTo(bad.getId()));
        assertThat(queueEvents.getLastEventId()).isNotBlank();
        assertThat(await(queue.getState(ok.getId()))).isEqualTo(JobState.COMPLETED);
      } finally {
        await(worker.close(true));
      }
    } finally {
      await(queueEvents.close(Duration.ofSeconds(5)));
    }
  }

  @Test
  void closeInterruptsAnInFlightBlockingRead() throws Exception {
    QueueEvents queueEvents =
        queue.createQueueEvents(QueueEventsOptions.builder().blockingTimeout(5000).build());
    queueEvents.start();
    Thread.sleep(200);
    long before = System.currentTimeMillis();
    await(queueEvents.close(Duration.ofSeconds(5)));
    long elapsed = System.currentTimeMillis() - before;
    assertThat(elapsed).as("close with XREAD in flight").isLessThan(2000);
    assertThat(queueEvents.isRunning()).isFalse();
  }

  @Test
  void resumesFromLastEventIdAfterClose() throws Exception {
    List<String> firstIds = new CopyOnWriteArrayList<>();
    CountDownLatch firstBatch = new CountDownLatch(2);
    QueueEvents first =
        queue.createQueueEvents(QueueEventsOptions.builder().blockingTimeout(1000).build());
    first.on(
        "added",
        entry -> {
          firstIds.add(entry.id);
          firstBatch.countDown();
        });
    first.start();
    try {
      await(queue.add("first-1", "{}"));
      await(queue.add("first-2", "{}"));
      assertThat(firstBatch.await(10, TimeUnit.SECONDS)).isTrue();
    } finally {
      await(first.close(Duration.ofSeconds(5)));
    }
    String resumeId = first.getLastEventId();
    assertThat(resumeId).isNotBlank();

    List<String> secondIds = new ArrayList<>();
    CountDownLatch secondBatch = new CountDownLatch(2);
    QueueEvents second =
        queue.createQueueEvents(
            QueueEventsOptions.builder().blockingTimeout(1000).lastEventId(resumeId).build());
    second.on(
        "added",
        entry -> {
          secondIds.add(entry.id);
          secondBatch.countDown();
        });
    second.start();
    try {
      await(queue.add("second-1", "{}"));
      await(queue.add("second-2", "{}"));
      assertThat(secondBatch.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(secondIds).hasSize(2).doesNotContainAnyElementsOf(firstIds);
    } finally {
      await(second.close(Duration.ofSeconds(5)));
    }
  }
}
