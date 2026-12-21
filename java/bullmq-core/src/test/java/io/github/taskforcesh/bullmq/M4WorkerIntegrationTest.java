package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Integration tests for the M4 worker loop, delayed promotion, concurrency and shutdown. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class M4WorkerIntegrationTest extends M3RedisTestSupport {

  private static final String QUEUE_NAME = "m4-worker-test";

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
  void idleWorkerWakesImmediatelyWhenAJobIsAdded() throws Exception {
    CountDownLatch processed = new CountDownLatch(1);
    Worker worker =
        Worker.create(
            queue,
            ignored -> {
              processed.countDown();
              return CompletableFuture.completedFuture("ok");
            },
            WorkerOptions.builder().skipStalledCheck(true).build());
    worker.start();
    try {
      Thread.sleep(300);
      long started = System.nanoTime();
      await(queue.add("wake", "{}"));
      assertThat(processed.await(5, TimeUnit.SECONDS)).isTrue();
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      assertThat(elapsedMs).as("idle worker wake-up latency").isLessThan(1000);
    } finally {
      await(worker.close(true));
    }
  }

  @Test
  void respectsGlobalConcurrencyAcrossWorkers() throws Exception {
    List<AddJobOptions> jobs = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      jobs.add(AddJobOptions.builder().name("concurrent").data("{\"i\":" + i + "}").build());
    }
    await(queue.addBulk(jobs));

    AtomicInteger active = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger();
    WorkerOptions options =
        WorkerOptions.builder().skipStalledCheck(true).lockRenewalInterval(0).build();
    List<Worker> workers = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      workers.add(
          Worker.create(
              queue,
              ignored -> {
                int current = active.incrementAndGet();
                maxActive.accumulateAndGet(current, Math::max);
                try {
                  Thread.sleep(60);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                } finally {
                  active.decrementAndGet();
                }
                return CompletableFuture.completedFuture("ok");
              },
              options));
    }
    workers.forEach(Worker::start);
    try {
      awaitCompletionCount(8, 15_000);
      assertThat(maxActive.get()).isLessThanOrEqualTo(4);
      assertThat(await(queue.getJobCounts()).failed()).isZero();
    } finally {
      closeWorkers(workers);
    }
  }

  @Test
  void promotesDueDelayedJobsWithinTheExpectedWindow() throws Exception {
    long started = System.currentTimeMillis();
    Job job = await(queue.add("delayed", "{}", JobsOptions.builder().delay(400L).build()));
    Worker worker =
        Worker.create(
            queue,
            ignored -> CompletableFuture.completedFuture("ok"),
            WorkerOptions.builder().skipStalledCheck(true).guardInterval(100).build());
    worker.start();
    try {
      awaitState(job.getId(), JobState.COMPLETED, 10_000);
      long elapsed = System.currentTimeMillis() - started;
      assertThat(elapsed).isGreaterThanOrEqualTo(350).isLessThan(10_000);
    } finally {
      await(worker.close(true));
    }
  }

  @Test
  void gracefulCloseWaitsForInflightJobs() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    Job job = await(queue.add("graceful", "{}"));
    Worker worker =
        Worker.create(
            queue,
            ignored -> {
              started.countDown();
              sleepQuietly(150);
              return CompletableFuture.completedFuture("ok");
            },
            WorkerOptions.builder().skipStalledCheck(true).build());
    worker.start();
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    await(worker.close(Duration.ofSeconds(10)));
    assertThat(worker.isRunning()).isFalse();
    assertThat(await(queue.getState(job.getId()))).isEqualTo(JobState.COMPLETED);
  }

  @Test
  void forcedCloseReturnsQuicklyAndLeavesJobActiveForStallRecovery() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Job job = await(queue.add("forced", "{}"));
    Worker worker =
        Worker.create(
            queue,
            ignored -> {
              started.countDown();
              try {
                release.await(10, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return CompletableFuture.completedFuture("ok");
            },
            WorkerOptions.builder().skipStalledCheck(true).build());
    worker.start();
    try {
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      long before = System.currentTimeMillis();
      await(worker.close(true));
      assertThat(System.currentTimeMillis() - before).isLessThan(1500);
      assertThat(await(queue.getState(job.getId()))).isEqualTo(JobState.ACTIVE);
    } finally {
      release.countDown();
    }
  }

  @Test
  @Timeout(120)
  void processesOneThousandJobsWithTenWorkersWithoutLossOrStalls() throws Exception {
    Set<String> processed = ConcurrentHashMap.newKeySet();
    AtomicInteger stalled = new AtomicInteger();
    QueueEvents events =
        queue.createQueueEvents(QueueEventsOptions.builder().blockingTimeout(5000).build());
    events.on("stalled", ignored -> stalled.incrementAndGet());
    events.start();

    List<AddJobOptions> jobs = new ArrayList<>();
    for (int i = 0; i < 1000; i++) {
      jobs.add(AddJobOptions.builder().name("stress").data("{\"i\":" + i + "}").build());
    }
    await(queue.addBulk(jobs));

    List<Worker> workers = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      workers.add(
          Worker.create(
              queue,
              job -> {
                processed.add(job.getId());
                return CompletableFuture.completedFuture("ok");
              }));
    }
    workers.forEach(Worker::start);
    try {
      long deadline = System.currentTimeMillis() + 60_000;
      while (await(queue.getCompletedCount()) < 1000 && System.currentTimeMillis() < deadline) {
        Thread.sleep(25);
      }
      assertThat(await(queue.getCompletedCount())).isEqualTo(1000);
      assertThat(await(queue.getFailedCount())).isZero();
      assertThat(processed).hasSize(1000);
      assertThat(stalled.get()).isZero();
    } finally {
      closeWorkers(workers);
      await(events.close(Duration.ofSeconds(5)));
    }
  }

  private void awaitCompletionCount(long expected, long timeoutMillis) throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMillis;
    while (await(queue.getCompletedCount()) < expected && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertThat(await(queue.getCompletedCount())).isEqualTo(expected);
  }

  private JobState awaitState(String jobId, JobState expected, long timeoutMillis)
      throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMillis;
    JobState last = null;
    while (System.currentTimeMillis() < deadline) {
      last = await(queue.getState(jobId));
      if (last == expected) {
        return last;
      }
      Thread.sleep(15);
    }
    throw new AssertionError(
        "Timed out waiting for " + jobId + " to reach " + expected + ", last=" + last);
  }

  private void closeWorkers(List<Worker> workers) {
    for (Worker worker : workers) {
      try {
        await(worker.close(true));
      } catch (AssertionError e) {
        // Keep closing the remaining workers even if one failed.
      }
    }
  }

  private static void sleepQuietly(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
