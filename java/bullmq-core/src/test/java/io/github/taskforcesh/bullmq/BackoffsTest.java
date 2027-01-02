package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.DoubleSupplier;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.exception.BullMQException;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;

/** Unit tests for {@link Backoffs}, ported from the reference C# BackoffsTests. */
class BackoffsTest {

  private static final RuntimeException ERROR = new IllegalStateException("boom");

  private static Job newJob() {
    return new Job(
        null, "job-1", "backoffs", JobData.builder().name("job").data("{}").attempts(5).build());
  }

  private static Long calculate(
      BackoffOptions backoff, int attemptsMade, BackoffStrategy custom, DoubleSupplier random) {
    return Backoffs.calculate(backoff, attemptsMade, ERROR, newJob(), custom, random)
        .toCompletableFuture()
        .join();
  }

  private static Long calculate(BackoffOptions backoff, int attemptsMade) {
    return calculate(backoff, attemptsMade, null, () -> 0.5);
  }

  @Test
  void noBackoffReturnsNull() {
    assertThat(calculate(null, 1)).isNull();
  }

  @Test
  void fixedReturnsDelayForEveryAttempt() {
    var backoff = new BackoffOptions("fixed", 1500, 0);
    assertThat(calculate(backoff, 1)).isEqualTo(1500);
    assertThat(calculate(backoff, 2)).isEqualTo(1500);
    assertThat(calculate(backoff, 7)).isEqualTo(1500);
  }

  @Test
  void exponentialDoublesPerAttempt() {
    var backoff = new BackoffOptions("exponential", 1000, 0);
    assertThat(calculate(backoff, 1)).isEqualTo(1000);
    assertThat(calculate(backoff, 2)).isEqualTo(2000);
    assertThat(calculate(backoff, 3)).isEqualTo(4000);
    assertThat(calculate(backoff, 4)).isEqualTo(8000);
    assertThat(calculate(backoff, 10)).isEqualTo(512000);
  }

  @Test
  void exponentialHugeAttemptsSaturates() {
    var backoff = new BackoffOptions("exponential", 1000, 0);
    assertThat(calculate(backoff, 200)).isEqualTo(Long.MAX_VALUE);
  }

  @Test
  void exponentialWithJitterStaysWithinBounds() {
    var backoff = new BackoffOptions("exponential", 1000, 0.5);

    // attempt 3 -> max 4000, min 4000 * (1 - 0.5) = 2000.
    assertThat(calculate(backoff, 3, null, () -> 0.0)).isEqualTo(2000);
    assertThat(calculate(backoff, 3, null, () -> 0.5)).isEqualTo(3000);
    assertThat(calculate(backoff, 3, null, () -> 0.99999)).isEqualTo(3999);

    var seen = new HashSet<Long>();
    for (int i = 0; i < 1000; i++) {
      var delay = calculate(backoff, 3, null, Math::random);
      assertThat(delay).isBetween(2000L, 3999L);
      seen.add(delay);
    }
    assertThat(seen.size()).isGreaterThan(1);
  }

  @Test
  void exponentialWithFullJitterCanBeZero() {
    var backoff = new BackoffOptions("exponential", 1000, 1);
    assertThat(calculate(backoff, 2, null, () -> 0.0)).isZero();
    assertThat(calculate(backoff, 2, null, () -> 0.99999)).isEqualTo(1999);
  }

  @Test
  void fixedWithJitterStaysWithinBounds() {
    var backoff = new BackoffOptions("fixed", 1000, 0.2);

    assertThat(calculate(backoff, 4, null, () -> 0.0)).isEqualTo(800);
    assertThat(calculate(backoff, 4, null, () -> 0.99999)).isEqualTo(999);

    for (int i = 0; i < 1000; i++) {
      assertThat(calculate(backoff, 1, null, Math::random)).isBetween(800L, 999L);
    }
  }

  @Test
  void unknownTypeWithoutCustomStrategyThrows() {
    var backoff = new BackoffOptions("linear", 100, 0);

    assertThatThrownBy(() -> calculate(backoff, 1, null, () -> 0.5))
        .isInstanceOf(java.util.concurrent.CompletionException.class)
        .hasCauseInstanceOf(BullMQException.class)
        .hasRootCauseMessage(
            "Unknown backoff strategy linear. If a custom backoff strategy is used, specify it"
                + " with WorkerOptions.BackoffStrategy when the worker is created.");
  }

  @Test
  void unknownTypeUsesCustomStrategy() {
    var backoff = new BackoffOptions("linear", 100, 0);
    var job = newJob();
    var recorded = new AtomicReference<Object[]>();

    BackoffStrategy strategy =
        (attemptsMade, type, error, j) -> {
          recorded.set(new Object[] {attemptsMade, type, error, j});
          return CompletableFuture.completedFuture(attemptsMade * 100L);
        };

    Long delay = Backoffs.calculate(backoff, 3, ERROR, job, strategy).toCompletableFuture().join();

    assertThat(delay).isEqualTo(300L);
    assertThat(recorded.get()[0]).isEqualTo(3);
    assertThat(recorded.get()[1]).isEqualTo("linear");
    assertThat(recorded.get()[2]).isSameAs(ERROR);
    assertThat(recorded.get()[3]).isSameAs(job);
  }

  @Test
  void builtInTypeIgnoresCustomStrategy() {
    var backoff = new BackoffOptions("fixed", 100, 0);

    Long delay =
        Backoffs.calculate(
                backoff,
                1,
                ERROR,
                newJob(),
                (attemptsMade, type, error, job) -> CompletableFuture.completedFuture(-1L))
            .toCompletableFuture()
            .join();

    assertThat(delay).isEqualTo(100L);
  }

  @Test
  void nullRandomFallsBackToRandomSource() {
    var backoff = new BackoffOptions("fixed", 100, 0);
    Long delay =
        Backoffs.calculate(backoff, 1, ERROR, newJob(), null, null).toCompletableFuture().join();
    assertThat(delay).isEqualTo(100L);
  }
}
