package io.github.taskforcesh.bullmq.spring;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cooperative cancellation token injected into {@code @BullWorker} methods. The token is cancelled
 * when the Spring context shuts down and the configured shutdown timeout elapses.
 */
public final class CancellationToken {

  private final AtomicBoolean cancelled = new AtomicBoolean(false);

  /**
   * Returns whether cancellation has been requested.
   *
   * @return true when cancelled
   */
  public boolean isCancellationRequested() {
    return cancelled.get();
  }

  /**
   * Throws a {@link CancellationException} when cancellation has been requested.
   *
   * @throws CancellationException when cancelled
   */
  public void throwIfCancellationRequested() {
    if (cancelled.get()) {
      throw new CancellationException("BullMQ worker shutdown requested");
    }
  }

  /** Requests cooperative cancellation. Idempotent. */
  public void cancel() {
    cancelled.set(true);
  }
}
