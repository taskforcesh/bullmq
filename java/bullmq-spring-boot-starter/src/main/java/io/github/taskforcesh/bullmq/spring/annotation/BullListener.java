package io.github.taskforcesh.bullmq.spring.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method as a BullMQ event listener. The method is called for each event from the specified
 * queue.
 *
 * <p>Supported parameters: {@code EventEntry}, {@code String} (job id), {@link JobId}, {@link
 * JobName}, {@link QueueName} and {@link JobData}.
 *
 * <p>Example:
 *
 * <pre>{@code
 * @Component
 * public class JobEventListener {
 *
 *     @BullListener(queue = "emails", events = {"completed", "failed"})
 *     public void onJobEvent(EventEntry event) {
 *         // handle event
 *     }
 * }
 * }</pre>
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface BullListener {

  /**
   * The queue name to listen to events from.
   *
   * @return queue name
   */
  String queue() default "default";

  /**
   * Event types to listen to. Empty means all events.
   *
   * @return event types
   */
  String[] events() default {};

  /**
   * Whether to start from the beginning of the stream.
   *
   * @return true to start from beginning
   */
  boolean startFromBeginning() default false;
}
