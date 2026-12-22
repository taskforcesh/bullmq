package io.github.taskforcesh.bullmq.spring;

import java.util.HashMap;
import java.util.Map;

import org.slf4j.MDC;

/**
 * Helper that populates SLF4J MDC fields ({@code queue}, {@code jobId}, {@code workerId}, {@code
 * attempt}) for the duration of job or event processing and restores the previous values
 * afterwards.
 */
public final class BullMQMdc {

  /** MDC key holding the queue name. */
  public static final String QUEUE = "queue";

  /** MDC key holding the job id. */
  public static final String JOB_ID = "jobId";

  /** MDC key holding the worker id. */
  public static final String WORKER_ID = "workerId";

  /** MDC key holding the attempt number. */
  public static final String ATTEMPT = "attempt";

  private BullMQMdc() {}

  /**
   * Opens an MDC scope with the given fields. Closing the scope restores previous MDC values.
   *
   * @param queue queue name
   * @param jobId job id, may be null
   * @param workerId worker or listener id, may be null
   * @param attempt attempt number
   * @return scope that must be closed in a finally block
   */
  public static Scope open(String queue, String jobId, String workerId, int attempt) {
    Map<String, String> previous = new HashMap<>();
    previous.put(QUEUE, MDC.get(QUEUE));
    previous.put(JOB_ID, MDC.get(JOB_ID));
    previous.put(WORKER_ID, MDC.get(WORKER_ID));
    previous.put(ATTEMPT, MDC.get(ATTEMPT));

    put(QUEUE, queue);
    put(JOB_ID, jobId);
    put(WORKER_ID, workerId);
    put(ATTEMPT, String.valueOf(attempt));
    return () -> {
      for (Map.Entry<String, String> entry : previous.entrySet()) {
        if (entry.getValue() == null) {
          MDC.remove(entry.getKey());
        } else {
          MDC.put(entry.getKey(), entry.getValue());
        }
      }
    };
  }

  private static void put(String key, String value) {
    if (value == null) {
      MDC.remove(key);
    } else {
      MDC.put(key, value);
    }
  }

  /** Scope returned by {@link #open(String, String, String, int)}. */
  @FunctionalInterface
  public interface Scope extends AutoCloseable {
    @Override
    void close();
  }
}
