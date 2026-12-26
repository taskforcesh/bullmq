package io.github.taskforcesh.bullmq.spring;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;

/**
 * BullMQ Spring Boot auto-configuration. Creates a single backend per configured queue, the default
 * {@link IQueueBackend} bean derived from that map, and {@link Queue}/{@link QueueEvents} beans
 * reusing the per-queue backends.
 */
@AutoConfiguration
@EnableConfigurationProperties(BullMQProperties.class)
@ConditionalOnClass(IQueueBackend.class)
public class BullMQAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean
  @ConditionalOnProperty(
      prefix = "bullmq",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = true)
  public BullMQComponentFactory bullMQComponentFactory(BullMQProperties properties) {
    return new BullMQComponentFactory(properties);
  }

  @Bean
  @ConditionalOnMissingBean(name = "bullMQBackendMap")
  @ConditionalOnProperty(
      prefix = "bullmq",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = true)
  public Map<String, IQueueBackend> bullMQBackendMap(BullMQComponentFactory factory) {
    return factory.createBackends();
  }

  @Bean
  @ConditionalOnMissingBean(IQueueBackend.class)
  @ConditionalOnProperty(
      prefix = "bullmq",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = true)
  public IQueueBackend bullMQBackend(
      @Qualifier("bullMQBackendMap") Map<String, IQueueBackend> backends) {
    if (backends == null || backends.isEmpty()) {
      throw new IllegalStateException("No BullMQ backends configured");
    }
    return backends.values().iterator().next();
  }

  @Bean
  @ConditionalOnMissingBean(name = "bullMQQueues")
  @ConditionalOnProperty(
      prefix = "bullmq",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = true)
  public Map<String, Queue> bullMQQueues(
      @Qualifier("bullMQBackendMap") Map<String, IQueueBackend> backends,
      BullMQComponentFactory factory) {
    Map<String, Queue> queues = new LinkedHashMap<>();
    for (Map.Entry<String, IQueueBackend> entry : backends.entrySet()) {
      Queue queue = factory.createQueue(entry.getKey(), entry.getValue());
      queue.connect();
      queues.put(entry.getKey(), queue);
    }
    return queues;
  }

  @Bean
  @ConditionalOnMissingBean(name = "bullMQQueueEvents")
  @ConditionalOnProperty(
      prefix = "bullmq",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = true)
  public Map<String, QueueEvents> bullMQQueueEvents(
      @Qualifier("bullMQQueues") Map<String, Queue> queues, BullMQComponentFactory factory) {
    Map<String, QueueEvents> events = new LinkedHashMap<>();
    for (Map.Entry<String, Queue> entry : queues.entrySet()) {
      events.put(entry.getKey(), factory.createQueueEvents(entry.getValue()));
    }
    return events;
  }
}
