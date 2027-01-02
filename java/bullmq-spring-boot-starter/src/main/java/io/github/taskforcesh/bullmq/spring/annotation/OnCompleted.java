package io.github.taskforcesh.bullmq.spring.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method as a handler for the {@code completed} queue event (job completed).
 *
 * <p>Supported parameters: {@code EventEntry}, {@code String} (job id), {@link JobId}, {@link
 * JobName}, {@link QueueName} and {@link JobData}.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface OnCompleted {

  /**
   * Queue to listen to.
   *
   * @return queue name
   */
  String queue() default "default";
}
