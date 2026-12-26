package io.github.taskforcesh.bullmq.spring.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method as a BullMQ worker processor. The method is invoked for each job processed from
 * the configured queue.
 *
 * <p>Supported parameters are {@link io.github.taskforcesh.bullmq.Job}, {@code String} (raw job
 * data), {@code Map<String, Object>} (parsed job data), a POJO deserialized from the job data,
 * {@link io.github.taskforcesh.bullmq.spring.CancellationToken}, and parameters annotated with
 * {@link JobData}, {@link JobId}, {@link JobName} or {@link QueueName}.
 *
 * <p>Numeric attributes default to {@code -1}, which means "use the value from {@code
 * bullmq.worker.*}" properties.
 *
 * <p>Example:
 *
 * <pre>{@code
 * @Component
 * public class EmailWorker {
 *
 *     @BullWorker(queue = "emails", concurrency = 5)
 *     public String processEmail(@JobData String email, @JobId String jobId) {
 *         return "sent";
 *     }
 * }
 * }</pre>
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface BullWorker {

  /**
   * The queue name to process jobs from.
   *
   * @return queue name
   */
  String queue() default "default";

  /**
   * Maximum number of concurrent jobs to process, or {@code -1} to use configuration properties.
   *
   * @return concurrency level
   */
  int concurrency() default -1;

  /**
   * Lock duration in milliseconds, or {@code -1} to use configuration properties.
   *
   * @return lock duration
   */
  long lockDuration() default -1;

  /**
   * Lock renewal interval in milliseconds, or {@code -1} to use configuration properties.
   *
   * @return lock renewal interval
   */
  long lockRenewalInterval() default -1;

  /**
   * Stalled check interval in milliseconds, or {@code -1} to use configuration properties.
   *
   * @return stalled check interval
   */
  long stalledInterval() default -1;

  /**
   * Maximum stalled count before moving a job back to wait, or {@code -1} to use configuration
   * properties.
   *
   * @return max stalled count
   */
  int maxStalledCount() default -1;

  /**
   * Whether to skip the stalled job check. Only {@code true} overrides configuration properties.
   *
   * @return true to skip
   */
  boolean skipStalledCheck() default false;

  /**
   * Rate limiter max jobs, or {@code 0} to use configuration properties.
   *
   * @return max jobs in window
   */
  int limiterMax() default 0;

  /**
   * Rate limiter window in milliseconds, or {@code 0} to use configuration properties.
   *
   * @return window in ms
   */
  long limiterDuration() default 0;

  /**
   * Rate limiter group key.
   *
   * @return group key
   */
  String limiterGroupKey() default "";
}
