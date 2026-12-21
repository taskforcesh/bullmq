package io.github.taskforcesh.bullmq.exception;

/**
 * Control-flow exception used by manual processors after explicitly moving an active job to
 * delayed. Throwing this tells the worker not to auto-fail the job.
 */
public final class DelayedException extends BullMQException {

  /** Default message used by the reference runtimes. */
  public static final String DEFAULT_MESSAGE = "bullmq:movedToDelayed";

  public DelayedException() {
    super(DEFAULT_MESSAGE);
  }

  public DelayedException(String message) {
    super(message);
  }
}
