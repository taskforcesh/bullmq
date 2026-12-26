package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.model.NextJobData;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Covers worker state getters, close paths and shutdown/restart race handling. */
class WorkerCoverageTest {

  private static IQueueBackend proxyBackend(java.lang.reflect.InvocationHandler handler) {
    return (IQueueBackend)
        Proxy.newProxyInstance(
            IQueueBackend.class.getClassLoader(), new Class<?>[] {IQueueBackend.class}, handler);
  }

  private static Object defaultReply(java.lang.reflect.Method method) {
    if (method.getReturnType() == void.class) return null;
    if (method.getReturnType() == boolean.class) return false;
    if (method.getReturnType() == long.class) return 0L;
    if (method.getReturnType() == int.class) return 0;
    if (method.getReturnType() == String.class) return "worker-q";
    return CompletableFuture.completedFuture(null);
  }

  private static IQueueBackend idleBackend() {
    return proxyBackend((proxy, method, args) -> defaultReply(method));
  }

  @Test
  void gettersAndClosePathsForStoppedWorker() {
    Queue queue = new Queue(idleBackend(), "worker-q");
    WorkerOptions options = WorkerOptions.builder().concurrency(2).build();
    Worker worker = new Worker(queue, job -> CompletableFuture.completedFuture("ok"), options);

    assertThat(worker.isRunning()).isFalse();
    assertThat(worker.isClosing()).isFalse();
    assertThat(worker.getActiveJobCount()).isZero();
    assertThat(worker.isRateLimited()).isFalse();
    assertThat(worker.getQueue()).isSameAs(queue);
    assertThat(worker.getOptions()).isSameAs(options);
    assertThat(worker.toString())
        .contains("Worker{queue=worker-q", "running=false", "activeJobs=0", "concurrency=2");

    // Force close before starting is a no-op.
    assertThat(worker.close(true).toCompletableFuture().join()).isNull();
    // Non-force close on a stopped worker returns a completed future and caches it.
    assertThat(worker.close().toCompletableFuture().join()).isNull();
    assertThat(worker.close().toCompletableFuture().join()).isNull();
    assertThat(worker.close(true).toCompletableFuture().join()).isNull();
    assertThat(worker.isClosing()).isFalse();

    // A no-op close before start does not consume the worker's single lifecycle.
    worker.start();
    assertThat(worker.isRunning()).isTrue();
    worker.close(Duration.ofSeconds(1)).toCompletableFuture().join();
    assertThat(worker.isRunning()).isFalse();
    assertThat(worker.isClosing()).isTrue();
    assertThatThrownBy(worker::start)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("closed");
  }

  @Test
  void forceCloseMarksWorkerClosedAndRejectsRestart() {
    Queue queue = new Queue(idleBackend(), "worker-q");
    Worker worker =
        new Worker(
            queue, job -> CompletableFuture.completedFuture("ok"), WorkerOptions.builder().build());
    worker.start();
    worker.close(true).toCompletableFuture().join();
    assertThat(worker.isRunning()).isFalse();
    assertThat(worker.isClosing()).isTrue();
    assertThatThrownBy(worker::start)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("closed");
  }

  @Test
  void gracefulCloseRequeuesJobFetchedWhileShuttingDown() throws Exception {
    CountDownLatch fetchStarted = new CountDownLatch(1);
    CountDownLatch releaseFetch = new CountDownLatch(1);
    AtomicReference<String> requeuedJobId = new AtomicReference<>();
    AtomicReference<String> requeuedToken = new AtomicReference<>();
    AtomicInteger processed = new AtomicInteger();
    AtomicReference<Throwable> workerError = new AtomicReference<>();

    IQueueBackend backend =
        proxyBackend(
            (proxy, method, args) -> {
              switch (method.getName()) {
                case "moveToActive" -> {
                  fetchStarted.countDown();
                  return CompletableFuture.supplyAsync(
                      () -> {
                        try {
                          releaseFetch.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                        return NextJobData.builder()
                            .id("fetched-during-close")
                            .name("job")
                            .data("{}")
                            .opts("{}")
                            .build();
                      });
                }
                case "moveJobFromActiveToWait" -> {
                  requeuedJobId.set((String) args[0]);
                  requeuedToken.set((String) args[1]);
                  return CompletableFuture.completedFuture(1L);
                }
                default -> {
                  return defaultReply(method);
                }
              }
            });
    Queue queue = new Queue(backend, "worker-q");
    Worker worker =
        new Worker(
            queue,
            job -> {
              processed.incrementAndGet();
              return CompletableFuture.completedFuture("ok");
            },
            WorkerOptions.builder().skipStalledCheck(true).build());
    worker.setErrorHandler(workerError::set);

    worker.start();
    try {
      assertThat(fetchStarted.await(5, TimeUnit.SECONDS)).isTrue();
      CompletionStage<Void> closing = worker.close(Duration.ofSeconds(5));
      releaseFetch.countDown();
      closing.toCompletableFuture().get(10, TimeUnit.SECONDS);
    } finally {
      releaseFetch.countDown();
    }

    assertThat(processed.get()).isZero();
    assertThat(requeuedJobId.get()).isEqualTo("fetched-during-close");
    assertThat(requeuedToken.get()).isNotBlank();
    assertThat(workerError.get()).isNull();
    assertThat(worker.getActiveJobCount()).isZero();
    assertThat(worker.isRunning()).isFalse();
  }
}
