package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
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

/** Integration tests for stalled recovery and the maximum stalled count. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class M4StalledRecoveryIntegrationTest extends M3RedisTestSupport {

  private static final String QUEUE_NAME = "m4-stalled-test";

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
  void expiredLockIsRecoveredByAnotherWorkerAndEmitsStalledEvent() throws Exception {
    CountDownLatch originalStarted = new CountDownLatch(1);
    CountDownLatch releaseOriginal = new CountDownLatch(1);
    AtomicReference<EventEntry> stalledEvent = new AtomicReference<>();

    QueueEvents events =
        queue.createQueueEvents(QueueEventsOptions.builder().blockingTimeout(500).build());
    events.on("stalled", stalledEvent::set);
    events.start();

    Job job = await(queue.add("stalled-job", "{}"));
    Worker original =
        Worker.create(
            queue,
            ignored -> {
              originalStarted.countDown();
              try {
                releaseOriginal.await(15, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return CompletableFuture.completedFuture("original");
            },
            WorkerOptions.builder()
                .skipStalledCheck(true)
                .lockDuration(300)
                .lockRenewalInterval(0)
                .build());
    Worker recovery =
        Worker.create(
            queue,
            ignored -> CompletableFuture.completedFuture("recovered"),
            WorkerOptions.builder()
                .stalledInterval(150)
                .lockDuration(30_000)
                .lockRenewalInterval(0)
                .build());
    original.start();
    try {
      assertThat(originalStarted.await(10, TimeUnit.SECONDS)).isTrue();
      recovery.start();
      long deadline = System.currentTimeMillis() + 15_000;
      while (await(queue.getState(job.getId())) != JobState.COMPLETED
          && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
      assertThat(await(queue.getState(job.getId()))).isEqualTo(JobState.COMPLETED);
      assertThat(await(queue.getJob(job.getId())).attemptsMade).isEqualTo(1);
      deadline = System.currentTimeMillis() + 3_000;
      while (stalledEvent.get() == null && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
      assertThat(stalledEvent.get()).isNotNull();
      assertThat(stalledEvent.get().jobId).isEqualTo(job.getId());
    } finally {
      await(original.close(true));
      await(recovery.close(true));
      await(events.close(Duration.ofSeconds(5)));
      releaseOriginal.countDown();
    }
  }

  @Test
  void repeatedlyStalledJobIsFailedAfterMaxStalledCount() throws Exception {
    Job job = await(queue.add("repeat-stall", "{}"));
    Worker worker =
        Worker.create(
            queue,
            ignored -> {
              try {
                Thread.sleep(6_000);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return CompletableFuture.completedFuture("ok");
            },
            WorkerOptions.builder()
                .lockDuration(120)
                .lockRenewalInterval(0)
                .stalledInterval(100)
                .maxStalledCount(1)
                .build());
    worker.start();
    try {
      long deadline = System.currentTimeMillis() + 15_000;
      while (await(queue.getState(job.getId())) != JobState.FAILED
          && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
      assertThat(await(queue.getState(job.getId()))).isEqualTo(JobState.FAILED);
      assertThat(await(queue.getJob(job.getId())).failedReason)
          .isEqualTo("job stalled more than allowable limit");
    } finally {
      await(worker.close(true));
    }
  }
}
