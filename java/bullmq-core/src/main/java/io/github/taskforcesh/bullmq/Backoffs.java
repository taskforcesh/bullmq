package io.github.taskforcesh.bullmq;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.DoubleSupplier;

import io.github.taskforcesh.bullmq.exception.BullMQException;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;

/** Computes retry delays for failed jobs, matching the reference runtimes. */
public final class Backoffs {

  private Backoffs() {}

  /**
   * Returns the delay before the next attempt, {@code -1} when the job must not be retried, or
   * {@code null} when the job has no backoff.
   *
   * @param backoff backoff configuration, or {@code null} when the job has no backoff
   * @param attemptsMade the attempt that just failed
   * @param error processor failure
   * @param job failed job
   * @param customStrategy strategy used for unknown backoff types, may be {@code null}
   * @return completion stage with delay/null/-1
   */
  public static CompletionStage<Long> calculate(
      BackoffOptions backoff,
      int attemptsMade,
      Throwable error,
      Job job,
      BackoffStrategy customStrategy) {
    return calculate(backoff, attemptsMade, error, job, customStrategy, Math::random);
  }

  /**
   * Returns the delay before the next attempt using an injectable random source.
   *
   * @param backoff backoff configuration, or {@code null} when the job has no backoff
   * @param attemptsMade the attempt that just failed
   * @param error processor failure
   * @param job failed job
   * @param customStrategy strategy used for unknown backoff types, may be {@code null}
   * @param random random source returning values in {@code [0, 1]}
   * @return completion stage with delay/null/-1
   */
  public static CompletionStage<Long> calculate(
      BackoffOptions backoff,
      int attemptsMade,
      Throwable error,
      Job job,
      BackoffStrategy customStrategy,
      DoubleSupplier random) {
    if (backoff == null) {
      return CompletableFuture.completedFuture(null);
    }

    DoubleSupplier nextDouble = random != null ? random : Math::random;
    double jitter = backoff.jitter;
    String type = backoff.type;

    if ("fixed".equals(type)) {
      return CompletableFuture.completedFuture(fixed(backoff.delay, jitter, nextDouble));
    }
    if ("exponential".equals(type)) {
      return CompletableFuture.completedFuture(
          exponential(backoff.delay, attemptsMade, jitter, nextDouble));
    }

    if (customStrategy == null) {
      return CompletableFuture.failedFuture(
          new BullMQException(
              "Unknown backoff strategy "
                  + type
                  + ". If a custom backoff strategy is used, specify it with"
                  + " WorkerOptions.BackoffStrategy when the worker is created."));
    }

    return customStrategy.compute(attemptsMade, type, error, job);
  }

  private static long fixed(long delay, double jitter, DoubleSupplier random) {
    if (jitter > 0) {
      double minDelay = delay * (1 - jitter);
      return toMs(Math.floor(random.getAsDouble() * delay * jitter + minDelay));
    }
    return delay;
  }

  private static long exponential(
      long delay, int attemptsMade, double jitter, DoubleSupplier random) {
    double maxDelay = Math.floor(Math.pow(2, attemptsMade - 1) * delay + 0.5d);
    if (jitter > 0) {
      double minDelay = maxDelay * (1 - jitter);
      return toMs(Math.floor(random.getAsDouble() * maxDelay * jitter + minDelay));
    }
    return toMs(maxDelay);
  }

  // Saturate instead of relying on unspecified out-of-range double -> long casts.
  private static long toMs(double value) {
    return value >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) value;
  }
}
