package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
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
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Verifies that the dedicated lock manager keeps long-running jobs out of stalled recovery. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class M4LockRenewalIntegrationTest extends M3RedisTestSupport {

  private static final String QUEUE_NAME = "m4-lock-renewal-test";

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
  void longRunningJobKeepsItsLockAndCompletesWithoutStalling() throws Exception {
    List<String> stalledIds = new CopyOnWriteArrayList<>();
    CountDownLatch renewals = new CountDownLatch(3);
    AtomicReference<Throwable> errors = new AtomicReference<>();

    QueueEvents events =
        queue.createQueueEvents(QueueEventsOptions.builder().blockingTimeout(500).build());
    events.on("stalled", id -> stalledIds.add(id.jobId));
    events.start();

    Job job = await(queue.add("long-running", "{}"));
    Worker worker =
        Worker.create(
            queue,
            ignored -> {
              CompletableFuture<String> result = new CompletableFuture<>();
              Thread processor =
                  new Thread(
                      () -> {
                        try {
                          Thread.sleep(1200);
                          result.complete("ok");
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                          result.completeExceptionally(e);
                        }
                      },
                      "m4-long-processor");
              processor.setDaemon(true);
              processor.start();
              return result;
            },
            WorkerOptions.builder()
                .lockDuration(400)
                .lockRenewalInterval(120)
                .stalledInterval(150)
                .concurrency(1)
                .build());
    worker.onLocksRenewed(ids -> ids.forEach(ignored -> renewals.countDown()));
    worker.setErrorHandler(errors::set);
    worker.start();
    try {
      long deadline = System.currentTimeMillis() + 15_000;
      while (await(queue.getState(job.getId())) != JobState.COMPLETED
          && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
      assertThat(await(queue.getState(job.getId()))).isEqualTo(JobState.COMPLETED);
      assertThat(renewals.await(1, TimeUnit.SECONDS)).isTrue();
      assertThat(stalledIds).doesNotContain(job.getId());
      assertThat(await(queue.getJob(job.getId())).attemptsMade).isEqualTo(1);
      assertThat(errors.get()).isNull();
    } finally {
      await(worker.close(true));
      await(events.close(Duration.ofSeconds(5)));
    }
  }
}
