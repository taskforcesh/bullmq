package io.github.taskforcesh.bullmq.exception;

/**
 * Thrown by a processor after rate limiting the queue manually (for example with {@code
 * Worker.rateLimit} or {@code Queue.rateLimit}). The worker moves the job back to wait without
 * consuming an attempt and sleeps until the rate limit lifts.
 */
public final class RateLimitException extends BullMQException {

  /** Default message used by the reference runtimes. */
  public static final String DEFAULT_MESSAGE = "bullmq:rateLimitExceeded";

  public RateLimitException() {
    super(DEFAULT_MESSAGE);
  }

  public RateLimitException(String message) {
    super(message);
  }
}
