package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/**
 * Stress integration test: 10,000 jobs processed by 50 workers without loss, failures or stalls.
 *
 * <p>System properties:
 *
 * <ul>
 *   <li>{@code bullmq.stress.timeoutSeconds} - overall deadline in seconds (default 180)
 *   <li>{@code bullmq.stress.p99LatencyMs} - maximum allowed p99 processing latency in ms (default
 *       100)
 *   <li>{@code bullmq.stress.workerConcurrency} - concurrency per worker (default 4)
 *   <li>{@code bullmq.stress.workMs} - simulated processing work per job in ms (default 1)
 * </ul>
 */
class StressIntegrationTest extends RedisTestSupport {

  private static final int JOB_COUNT = 10_000;
  private static final int WORKER_COUNT = 50;
  private static final int BATCH_SIZE = 500;

  @Test
  void processesTenThousandJobsAcrossFiftyWorkers() throws Exception {
    int workerConcurrency = Math.max(1, Integer.getInteger("bullmq.stress.workerConcurrency", 4));
    long p99ThresholdMs = Math.max(0L, Long.getLong("bullmq.stress.p99LatencyMs", 100L));
    long timeoutSeconds = Math.max(1L, Long.getLong("bullmq.stress.timeoutSeconds", 180L));
    long workMs = Math.max(0L, Long.getLong("bullmq.stress.workMs", 1L));
    long workNanos = TimeUnit.MILLISECONDS.toNanos(workMs);

    String queueName = "stress-" + UUID.randomUUID();
    RedisBackend backend = createBackend(queueName);
    Queue queue = new Queue(backend, queueName, PREFIX);
    List<Worker> workers = new ArrayList<>();

    long[] latenciesNanos = new long[JOB_COUNT];
    Map<String, Integer> indexById = new ConcurrentHashMap<>();
    AtomicInteger processedCount = new AtomicInteger();
    AtomicInteger processorFailures = new AtomicInteger();
    AtomicInteger workerErrors = new AtomicInteger();
    AtomicReference<Throwable> firstWorkerError = new AtomicReference<>();
    CountDownLatch allProcessed = new CountDownLatch(JOB_COUNT);

    long startedNanos = System.nanoTime();
    long deadlineNanos = startedNanos + TimeUnit.SECONDS.toNanos(timeoutSeconds);
    try {
      for (int offset = 0; offset < JOB_COUNT; offset += BATCH_SIZE) {
        int end = Math.min(JOB_COUNT, offset + BATCH_SIZE);
        List<AddJobOptions> batch = new ArrayList<>(end - offset);
        for (int i = offset; i < end; i++) {
          batch.add(AddJobOptions.builder().name("stress-" + i).data("{\"i\":" + i + "}").build());
        }
        List<String> ids = await(queue.addBulk(batch));
        assertThat(ids).hasSize(end - offset);
        for (int i = 0; i < ids.size(); i++) {
          indexById.put(ids.get(i), offset + i);
        }
      }

      WorkerOptions options =
          WorkerOptions.builder()
              .concurrency(workerConcurrency)
              .skipStalledCheck(true)
              .lockRenewalInterval(0)
              .guardInterval(60_000)
              .build();
      for (int i = 0; i < WORKER_COUNT; i++) {
        Worker worker =
            Worker.create(
                queue,
                job -> {
                  long jobStarted = System.nanoTime();
                  try {
                    if (workNanos > 0) {
                      LockSupport.parkNanos(workNanos);
                    }
                    long elapsed = System.nanoTime() - jobStarted;
                    Integer index = indexById.get(job.getId());
                    if (index == null) {
                      processorFailures.incrementAndGet();
                    } else {
                      latenciesNanos[index] = elapsed;
                      processedCount.incrementAndGet();
                    }
                    return CompletableFuture.completedFuture("ok");
                  } catch (Throwable t) {
                    processorFailures.incrementAndGet();
                    return CompletableFuture.failedFuture(t);
                  } finally {
                    allProcessed.countDown();
                  }
                },
                options);
        worker.setErrorHandler(
            error -> {
              workerErrors.incrementAndGet();
              firstWorkerError.compareAndSet(null, error);
            });
        workers.add(worker);
      }
      workers.forEach(Worker::start);

      long remainingMs =
          Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
      boolean processedInTime = allProcessed.await(remainingMs, TimeUnit.MILLISECONDS);
      assertThat(processedInTime)
          .as(
              "all %d jobs processed within %d seconds (processed=%d)",
              JOB_COUNT, timeoutSeconds, processedCount.get())
          .isTrue();

      long completed = awaitCompletedCount(queue, JOB_COUNT, deadlineNanos);
      long finishedNanos = System.nanoTime();
      long failed = await(queue.getFailedCount());

      assertThat(processedCount.get()).isEqualTo(JOB_COUNT);
      assertThat(processorFailures.get()).isZero();
      assertThat(completed).isEqualTo(JOB_COUNT);
      assertThat(failed).isZero();
      assertThat(await(queue.getWaitingCount())).isZero();
      assertThat(await(queue.getActiveCount())).isZero();
      assertThat(await(queue.getDelayedCount())).isZero();

      long[] sorted = latenciesNanos.clone();
      Arrays.sort(sorted);
      double p50Ms = percentileMs(sorted, 50.0);
      double p95Ms = percentileMs(sorted, 95.0);
      double p99Ms = percentileMs(sorted, 99.0);
      double maxMs = sorted.length == 0 ? 0.0 : sorted[sorted.length - 1] / 1_000_000.0;
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(finishedNanos - startedNanos);
      double elapsedSeconds = Math.max(1e-9, (finishedNanos - startedNanos) / 1_000_000_000.0);
      double throughput = JOB_COUNT / elapsedSeconds;

      System.out.printf(
          Locale.ROOT,
          "Stress summary: jobs=%d workers=%d concurrency=%d processed=%d completed=%d"
              + " failed=%d elapsedMs=%d throughputJobsPerSec=%.1f p50Ms=%.3f p95Ms=%.3f"
              + " p99Ms=%.3f maxMs=%.3f p99ThresholdMs=%d workerErrors=%d%n",
          JOB_COUNT,
          WORKER_COUNT,
          workerConcurrency,
          processedCount.get(),
          completed,
          failed,
          elapsedMs,
          throughput,
          p50Ms,
          p95Ms,
          p99Ms,
          maxMs,
          p99ThresholdMs,
          workerErrors.get());
      Throwable workerError = firstWorkerError.get();
      if (workerError != null) {
        System.err.println(
            "Stress first worker error: "
                + workerError.getClass().getName()
                + ": "
                + workerError.getMessage());
      }

      assertThat(p99Ms)
          .as("p99 job processing latency in ms (override with -Dbullmq.stress.p99LatencyMs=...)")
          .isLessThanOrEqualTo((double) p99ThresholdMs);
    } finally {
      for (Worker worker : workers) {
        try {
          await(worker.close(true));
        } catch (Exception | AssertionError ignored) {
          // Keep closing the remaining workers.
        }
      }
      try {
        backend.getConnection().flushAll();
      } catch (Exception ignored) {
        // Best-effort cleanup.
      }
      try {
        queue.close();
      } catch (Exception ignored) {
        // Best-effort cleanup; closing the queue also closes the backend.
      }
      try {
        backend.close();
      } catch (Exception ignored) {
        // Connection already closed.
      }
    }
  }

  private static long awaitCompletedCount(Queue queue, long expected, long deadlineNanos)
      throws Exception {
    long last = await(queue.getCompletedCount());
    while (last < expected && System.nanoTime() < deadlineNanos) {
      Thread.sleep(25);
      last = await(queue.getCompletedCount());
    }
    return last;
  }

  private static double percentileMs(long[] sortedNanos, double percentile) {
    if (sortedNanos.length == 0) {
      return 0.0;
    }
    int index = (int) Math.ceil(percentile / 100.0 * sortedNanos.length) - 1;
    index = Math.max(0, Math.min(sortedNanos.length - 1, index));
    return sortedNanos[index] / 1_000_000.0;
  }
}
