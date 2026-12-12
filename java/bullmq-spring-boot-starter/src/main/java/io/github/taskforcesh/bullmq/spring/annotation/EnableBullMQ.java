package io.github.taskforcesh.bullmq.spring.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.context.annotation.Import;

/**
 * Enables BullMQ auto-configuration.
 * Can be used on a configuration class to explicitly enable BullMQ.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Import(io.github.taskforcesh.bullmq.spring.BullMQAutoConfiguration.class)
public @interface EnableBullMQ {

    /**
     * Whether to enable BullMQ. Default is true.
     * @return true to enable, false to disable
     */
    boolean value() default true;
}