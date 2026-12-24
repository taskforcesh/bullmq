package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Covers worker state getters and idempotent close paths without starting a worker. */
class WorkerCoverageTest {

  @Test
  void gettersAndClosePathsForStoppedWorker() {
    IQueueBackend backend =
        (IQueueBackend)
            Proxy.newProxyInstance(
                IQueueBackend.class.getClassLoader(),
                new Class<?>[] {IQueueBackend.class},
                (proxy, method, args) -> {
                  if (method.getReturnType() == void.class) return null;
                  if (method.getReturnType() == boolean.class) return false;
                  if (method.getReturnType() == long.class) return 0L;
                  if (method.getReturnType() == int.class) return 0;
                  if (method.getReturnType() == String.class) return "worker-q";
                  return CompletableFuture.completedFuture(null);
                });
    Queue queue = new Queue(backend, "worker-q");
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
  }
}
