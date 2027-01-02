package io.github.taskforcesh.bullmq;

import java.util.concurrent.CompletionStage;

/**
 * A custom backoff strategy for jobs whose backoff type is not one of the built-in strategies
 * ({@code "fixed"} or {@code "exponential"}). Mirrors the reference C# worker option {@code
 * BackoffStrategy}.
 */
@FunctionalInterface
public interface BackoffStrategy {

  /**
   * Computes the delay before the next attempt.
   *
   * @param attemptsMade the attempt that just failed (1 for the first failure)
   * @param type the job's backoff type
   * @param error the error thrown by the processor
   * @param job the failed job
   * @return delay in milliseconds before retrying; {@code 0} (or any non-positive value) retries
   *     immediately, and {@code -1} moves the job to the failed state
   */
  CompletionStage<Long> compute(int attemptsMade, String type, Throwable error, Job job);
}
