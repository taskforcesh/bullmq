package io.github.taskforcesh.bullmq.spring.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.context.annotation.Import;

/**
 * Enables BullMQ auto-configuration. Can be used on a configuration class to explicitly enable
 * BullMQ without relying on Spring Boot auto-configuration discovery.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Import({
  io.github.taskforcesh.bullmq.spring.BullMQAutoConfiguration.class,
  io.github.taskforcesh.bullmq.spring.lifecycle.BullMQLifecycleAutoConfiguration.class,
  io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.class,
  io.github.taskforcesh.bullmq.spring.tracing.BullMQTracingAutoConfiguration.class,
  io.github.taskforcesh.bullmq.spring.processor.BullMQAnnotationAutoConfiguration.class
})
public @interface EnableBullMQ {

  /**
   * Whether to enable BullMQ. Default is true.
   *
   * @return true to enable, false to disable
   */
  boolean value() default true;
}
