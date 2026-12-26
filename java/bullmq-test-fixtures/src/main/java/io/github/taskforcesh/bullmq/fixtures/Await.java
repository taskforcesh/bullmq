package io.github.taskforcesh.bullmq.fixtures;

import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Internal blocking and polling helpers shared by the test fixtures. */
final class Await {

  private static final long POLL_INTERVAL_MS = 10L;

  private Await() {}

  /**
   * Blocks until the given stage completes or the timeout elapses.
   *
   * @param stage asynchronous operation
   * @param timeout maximum time to wait
   * @param description human-readable operation description used in failure messages
   * @param <T> result type
   * @return the stage result
   */
  static <T> T join(CompletionStage<T> stage, Duration timeout, String description) {
    try {
      return stage.toCompletableFuture().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      throw new AssertionError("Timed out after " + timeout + " waiting for " + description, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while waiting for " + description, e);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      throw new AssertionError("Failed while waiting for " + description, cause);
    }
  }

  /**
   * Polls a value until it satisfies the predicate or the timeout elapses.
   *
   * @param supplier value supplier evaluated on every poll
   * @param predicate condition the value must satisfy
   * @param timeout maximum time to wait
   * @param description human-readable condition description used in failure messages
   * @param <T> value type
   * @return the first value satisfying the predicate
   */
  static <T> T awaitValue(
      Supplier<T> supplier, Predicate<T> predicate, Duration timeout, String description) {
    long deadlineNanos = System.nanoTime() + timeout.toNanos();
    T last = supplier.get();
    while (!predicate.test(last)) {
      if (System.nanoTime() >= deadlineNanos) {
        throw new AssertionError(
            "Timed out after " + timeout + " waiting for " + description + ", last=" + last);
      }
      sleepPollInterval();
      last = supplier.get();
    }
    return last;
  }

  private static void sleepPollInterval() {
    try {
      Thread.sleep(POLL_INTERVAL_MS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while polling", e);
    }
  }
}
