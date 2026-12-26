package io.github.taskforcesh.bullmq.spring.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method as a handler for the {@code stalled} queue event (job stalled).
 *
 * <p>Supported parameters: {@code EventEntry}, {@code String} (job id), {@link JobId}, {@link
 * JobName}, {@link QueueName} and {@link JobData}.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface OnStalled {

  /**
   * Queue to listen to.
   *
   * @return queue name
   */
  String queue() default "default";
}
