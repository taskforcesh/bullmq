package io.github.taskforcesh.bullmq.spring.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Annotation to mark a method as a BullMQ event listener.
 * The method will be called for each event from the specified queue.
 *
 * Example:
 * <pre>
 * {@code
 * @Component
 * public class JobEventListener {
 *
 *     @BullListener(queue = "emails", events = {"completed", "failed"})
 *     public void onJobEvent(EventEntry event) {
 *         System.out.println("Event: " + event.getEvent() + " - Job: " + event.getJobId());
 *     }
 * }}
 * </pre>
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface BullListener {

    /**
     * The queue name to listen to events from.
     * @return queue name
     */
    String queue() default "default";

    /**
     * Event types to listen to. Empty means all events.
     * @return event types
     */
    String[] events() default {};

    /**
     * Whether to start from the beginning of the stream.
     * @return true to start from beginning
     */
    boolean startFromBeginning() default false;
}