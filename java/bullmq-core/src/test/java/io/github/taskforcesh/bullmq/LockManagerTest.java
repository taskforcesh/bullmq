package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.ExtendLocksOptions;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;

/** Unit tests for the generation-aware lock renewal loop. */
class LockManagerTest {

  @Test
  void lateFailedRenewalDoesNotUntrackSameTokenRetry() throws Exception {
    CountDownLatch firstEntered = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    CountDownLatch secondEntered = new CountDownLatch(1);
    AtomicInteger calls = new AtomicInteger();
    AtomicReference<ExtendLocksOptions> last = new AtomicReference<>();

    IQueueBackend backend =
        backend(
            options -> {
              int call = calls.incrementAndGet();
              last.set(options);
              if (call == 1) {
                firstEntered.countDown();
                try {
                  releaseFirst.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                return CompletableFuture.completedFuture(List.of("job"));
              }
              secondEntered.countDown();
              return CompletableFuture.completedFuture(List.of());
            });

    LockManager manager =
        new LockManager(backend, 20, 1000, error -> {}, failed -> {}, renewed -> {});
    try {
      manager.start();
      long firstGeneration = manager.trackJob("job", "same-token", 1);
      assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();

      manager.untrackJob("job", "same-token", firstGeneration);
      long retryGeneration = manager.trackJob("job", "same-token", 0);
      assertThat(retryGeneration).isNotEqualTo(firstGeneration);

      releaseFirst.countDown();
      assertThat(secondEntered.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(manager.activeJobCount()).isEqualTo(1);
      assertThat(last.get().jobIds()).containsExactly("job");
      assertThat(last.get().tokens()).containsExactly("same-token");
    } finally {
      releaseFirst.countDown();
      manager.close();
    }
  }

  @Test
  void untrackWithWrongTokenOrGenerationKeepsNewerRegistration() {
    IQueueBackend backend = backend(options -> CompletableFuture.completedFuture(List.of()));
    LockManager manager =
        new LockManager(backend, 0, 1000, error -> {}, failed -> {}, renewed -> {});
    try {
      long first = manager.trackJob("job", "token-1", 1);
      long second = manager.trackJob("job", "token-2", 1);

      manager.untrackJob("job", "token-1", first);
      assertThat(manager.activeJobCount()).isEqualTo(1);
      manager.untrackJob("job", "token-2", first);
      assertThat(manager.activeJobCount()).isEqualTo(1);
      manager.untrackJob("job", "token-2", second);
      assertThat(manager.activeJobCount()).isZero();

      assertThat(manager.trackJob(null, "token", 0)).isZero();
      assertThat(manager.trackJob("job", "token", 0)).isPositive();
      manager.close();
      assertThat(manager.trackJob("job", "token", 0)).isZero();
    } finally {
      manager.close();
    }
  }

  @Test
  void callbacksReportRenewedAndFailedJobs() throws Exception {
    CountDownLatch called = new CountDownLatch(2);
    AtomicReference<List<String>> renewed = new AtomicReference<>();
    AtomicReference<List<String>> failed = new AtomicReference<>();
    AtomicReference<Throwable> error = new AtomicReference<>();
    IQueueBackend backend =
        backend(options -> CompletableFuture.completedFuture(List.of("failed-job")));
    LockManager manager =
        new LockManager(
            backend,
            20,
            1000,
            error::set,
            ids -> {
              failed.set(ids);
              called.countDown();
            },
            ids -> {
              renewed.set(ids);
              called.countDown();
            });
    try {
      manager.start();
      manager.trackJob("renewed-job", "t1", 1);
      manager.trackJob("failed-job", "t2", 1);
      assertThat(called.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(failed.get()).containsExactly("failed-job");
      assertThat(renewed.get()).containsExactly("renewed-job");
      assertThat(error.get()).isNull();
      assertThat(manager.activeJobCount()).isEqualTo(1);
    } finally {
      manager.close();
    }
  }

  @Test
  void nullCallbacksAreReplacedWithNoOpsAndBackendErrorsAreReported() throws Exception {
    AtomicReference<Throwable> error = new AtomicReference<>();
    IQueueBackend failing =
        backend(options -> CompletableFuture.failedFuture(new RuntimeException("boom")));
    LockManager manager = new LockManager(failing, 20, 1000, error::set, null, null);
    try {
      manager.start();
      manager.trackJob("failing-job", "token", 1);
      long deadline = System.currentTimeMillis() + 5_000;
      while (error.get() == null && System.currentTimeMillis() < deadline) {
        Thread.sleep(10);
      }
      assertThat(error.get()).hasMessage("boom");
    } finally {
      manager.close();
    }

    // Null callbacks must be safe on every notification path (error, failed and renewed).
    assertNoOpCallbacks(
        backend(options -> CompletableFuture.failedFuture(new RuntimeException("ignored"))));
    assertNoOpCallbacks(
        backend(options -> CompletableFuture.completedFuture(List.of("failed-job"))));
    assertNoOpCallbacks(backend(options -> CompletableFuture.completedFuture(List.of())));
  }

  private static void assertNoOpCallbacks(IQueueBackend backend) throws Exception {
    LockManager manager = new LockManager(backend, 20, 1000, null, null, null);
    try {
      manager.start();
      manager.trackJob("job", "token", 1);
      Thread.sleep(200);
    } finally {
      manager.close();
    }
  }

  private static IQueueBackend backend(
      Function<ExtendLocksOptions, CompletableFuture<List<String>>> extendLocks) {
    return (IQueueBackend)
        Proxy.newProxyInstance(
            IQueueBackend.class.getClassLoader(),
            new Class<?>[] {IQueueBackend.class},
            (proxy, method, args) -> {
              if ("extendLocks".equals(method.getName())) {
                return extendLocks.apply((ExtendLocksOptions) args[0]);
              }
              throw new UnsupportedOperationException(
                  "Unexpected backend call: " + method.getName());
            });
  }
}
