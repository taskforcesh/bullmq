package io.github.taskforcesh.bullmq;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import io.github.taskforcesh.bullmq.backend.ExtendLocksOptions;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;

/**
 * Tracks every job currently being processed by a worker and periodically renews their locks via
 * {@link IQueueBackend#extendLocks(ExtendLocksOptions)} so other workers do not consider them
 * stalled while they are still running.
 *
 * <p>Port of the reference {@code LockManager}. The renewal loop wakes every {@code lockRenewTime /
 * 2} ms and renews any tracked job whose stored timestamp is older than half the renewal window.
 */
final class LockManager {

  private final IQueueBackend backend;
  private final long lockRenewTime;
  private final long lockDuration;
  private final Consumer<Throwable> onError;
  private final Consumer<List<String>> onRenewalFailed;
  private final Consumer<List<String>> onRenewed;

  private final ConcurrentHashMap<String, TrackedJob> tracked = new ConcurrentHashMap<>();
  private final AtomicLong generation = new AtomicLong();
  private final AtomicBoolean closed = new AtomicBoolean(false);

  private ScheduledExecutorService scheduler;
  private ScheduledFuture<?> loop;

  LockManager(
      IQueueBackend backend,
      long lockRenewTime,
      long lockDuration,
      Consumer<Throwable> onError,
      Consumer<List<String>> onRenewalFailed,
      Consumer<List<String>> onRenewed) {
    this.backend = backend;
    this.lockRenewTime = lockRenewTime;
    this.lockDuration = lockDuration;
    this.onError = onError != null ? onError : ignored -> {};
    this.onRenewalFailed = onRenewalFailed != null ? onRenewalFailed : ignored -> {};
    this.onRenewed = onRenewed != null ? onRenewed : ignored -> {};
  }

  /** Starts the background renewal loop. Idempotent. */
  void start() {
    if (closed.get() || loop != null || lockRenewTime <= 0) {
      return;
    }

    scheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "bullmq-lock-manager");
              t.setDaemon(true);
              return t;
            });
    long interval = Math.max(1, lockRenewTime / 2);
    loop =
        scheduler.scheduleWithFixedDelay(
            this::renewalTick, interval, interval, TimeUnit.MILLISECONDS);
  }

  /**
   * Registers a job for lock renewal, replacing any earlier attempt's registration.
   *
   * @param jobId job identifier
   * @param token lock token
   * @param timestamp registration timestamp (0 uses the current time)
   * @return the registration generation, or 0 when the manager is closed or the id is empty
   */
  long trackJob(String jobId, String token, long timestamp) {
    if (closed.get() || jobId == null || jobId.isEmpty()) {
      return 0;
    }

    long next = generation.incrementAndGet();
    tracked.put(jobId, new TrackedJob(token, timestamp == 0 ? now() : timestamp, next));
    return next;
  }

  /**
   * Stops renewing the lock for the given job, but only while it is still registered with {@code
   * token} and {@code generation}. A newer attempt of the same job keeps its registration even when
   * it reuses the same token.
   *
   * @param jobId job identifier
   * @param token lock token
   * @param registrationGeneration generation returned by {@link #trackJob(String, String, long)}
   */
  void untrackJob(String jobId, String token, long registrationGeneration) {
    while (true) {
      TrackedJob current = tracked.get(jobId);
      if (current == null
          || !current.token.equals(token)
          || current.generation != registrationGeneration) {
        return;
      }
      if (tracked.remove(jobId, current)) {
        return;
      }
    }
  }

  /** Number of jobs currently tracked for lock renewal. */
  int activeJobCount() {
    return tracked.size();
  }

  /** Stops the renewal loop and clears tracked jobs. */
  void close() {
    close(Duration.ofSeconds(5));
  }

  /**
   * Stops the renewal loop and clears tracked jobs.
   *
   * @param timeout maximum time to wait for the loop to stop
   */
  void close(Duration timeout) {
    if (!closed.compareAndSet(false, true)) {
      return;
    }

    if (loop != null) {
      loop.cancel(false);
    }
    if (scheduler != null) {
      scheduler.shutdown();
      try {
        if (!scheduler.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
          scheduler.shutdownNow();
        }
      } catch (InterruptedException e) {
        scheduler.shutdownNow();
        Thread.currentThread().interrupt();
      }
    }

    tracked.clear();
  }

  private void renewalTick() {
    if (closed.get()) {
      return;
    }

    long now = now();
    double threshold = lockRenewTime / 2.0;
    List<Map.Entry<String, TrackedJob>> toExtend = new ArrayList<>();

    for (Map.Entry<String, TrackedJob> entry : tracked.entrySet()) {
      TrackedJob current = entry.getValue();
      if (current.timestamp + threshold < now) {
        TrackedJob renewed = new TrackedJob(current.token, now, current.generation);
        // Compare-and-swap: a plain write could overwrite a newer attempt's
        // registration or restore an untracked one.
        if (tracked.replace(entry.getKey(), current, renewed)) {
          toExtend.add(Map.entry(entry.getKey(), renewed));
        }
      }
    }

    if (!toExtend.isEmpty()) {
      extendLocks(toExtend);
    }
  }

  private void extendLocks(List<Map.Entry<String, TrackedJob>> registrations) {
    List<String> ids = new ArrayList<>(registrations.size());
    List<String> tokens = new ArrayList<>(registrations.size());
    for (Map.Entry<String, TrackedJob> registration : registrations) {
      ids.add(registration.getKey());
      tokens.add(registration.getValue().token);
    }

    backend
        .extendLocks(new ExtendLocksOptions(ids, tokens, lockDuration))
        .whenComplete(
            (failed, error) -> {
              if (error != null) {
                onError.accept(error);
                return;
              }

              List<String> failedIds = failed != null ? failed : List.of();
              if (!failedIds.isEmpty()) {
                for (String jobId : failedIds) {
                  int index = ids.indexOf(jobId);
                  if (index >= 0) {
                    untrackJob(
                        jobId, tokens.get(index), registrations.get(index).getValue().generation);
                  }
                }
                onRenewalFailed.accept(failedIds);
              }

              List<String> renewed = new ArrayList<>();
              for (String id : ids) {
                if (!failedIds.contains(id)) {
                  renewed.add(id);
                }
              }
              if (!renewed.isEmpty()) {
                onRenewed.accept(renewed);
              }
            });
  }

  private static long now() {
    return System.currentTimeMillis();
  }

  private record TrackedJob(String token, long timestamp, long generation) {}
}
