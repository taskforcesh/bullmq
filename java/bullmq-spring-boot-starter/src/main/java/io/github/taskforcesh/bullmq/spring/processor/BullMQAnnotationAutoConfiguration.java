package io.github.taskforcesh.bullmq.spring.processor;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.spring.BullMQAutoConfiguration;
import io.github.taskforcesh.bullmq.spring.BullMQComponentFactory;

/**
 * Auto-configuration registering the {@link BullMQAnnotationProcessor} bean post processor for
 * {@code @BullWorker}, {@code @BullListener} and {@code @On*} annotations.
 */
@AutoConfiguration(after = BullMQAutoConfiguration.class)
@ConditionalOnClass(IQueueBackend.class)
@ConditionalOnBean(BullMQComponentFactory.class)
@ConditionalOnProperty(
    prefix = "bullmq",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BullMQAnnotationAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean
  public static BullMQAnnotationProcessor bullMQAnnotationProcessor() {
    return new BullMQAnnotationProcessor();
  }
}
