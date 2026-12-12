package io.github.taskforcesh.bullmq.spring.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Annotation to mark a method as a BullMQ worker processor.
 * The method will be called for each job processed from the specified queue.
 *
 * Example:
 * <pre>
 * {@code
 * @Component
 * public class EmailWorker {
 *
 *     @BullWorker(queue = "emails", concurrency = 5)
 *     public String processEmail(Job job) {
 *         String email = job.getData();
 *         // process email
 *         return "sent";
 *     }
 * }}
 * </pre>
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface BullWorker {

    /**
     * The queue name to process jobs from.
     * @return queue name
     */
    String queue() default "default";

    /**
     * Maximum number of concurrent jobs to process.
     * @return concurrency level
     */
    int concurrency() default 1;

    /**
     * Lock duration in milliseconds.
     * @return lock duration
     */
    long lockDuration() default 30000;

    /**
     * Lock renewal interval in milliseconds.
     * @return lock renewal interval
     */
    long lockRenewalInterval() default 10000;

    /**
     * Stalled check interval in milliseconds.
     * @return stalled check interval
     */
    long stalledInterval() default 30000;

    /**
     * Maximum stalled count before moving job back to wait.
     * @return max stalled count
     */
    int maxStalledCount() default 2;

    /**
     * Whether to skip stalled job check.
     * @return true to skip
     */
    boolean skipStalledCheck() default false;

    /**
     * Rate limiter max jobs.
     * @return max jobs in window
     */
    int limiterMax() default 0;

    /**
     * Rate limiter window in milliseconds.
     * @return window in ms
     */
    long limiterDuration() default 0;

    /**
     * Rate limiter group key.
     * @return group key
     */
    String limiterGroupKey() default "";
}