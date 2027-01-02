package io.github.taskforcesh.bullmq.spring.lifecycle;

import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.spring.BullMQAutoConfiguration;
import io.github.taskforcesh.bullmq.spring.BullMQComponentFactory;
import io.github.taskforcesh.bullmq.spring.BullMQProperties;
import io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.BullMQMetricsBinder;
import io.github.taskforcesh.bullmq.spring.tracing.BullMQTracingAutoConfiguration.BullMQTracer;

/**
 * Auto-configuration for BullMQ lifecycle management. Registers a {@link SmartLifecycleRegistry}
 * that starts queues, event consumers and workers with the context and shuts them down gracefully.
 */
@AutoConfiguration(after = BullMQAutoConfiguration.class)
@ConditionalOnClass(IQueueBackend.class)
@ConditionalOnBean(BullMQComponentFactory.class)
@ConditionalOnProperty(
    prefix = "bullmq",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BullMQLifecycleAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean
  public SmartLifecycleRegistry bullMQLifecycleRegistry(
      @Qualifier("bullMQQueues") Map<String, Queue> queues,
      @Qualifier("bullMQQueueEvents") Map<String, QueueEvents> queueEvents,
      @Qualifier("bullMQBackendMap") Map<String, IQueueBackend> backends,
      BullMQProperties properties,
      ObjectProvider<BullMQMetricsBinder> metricsProvider) {
    return new SmartLifecycleRegistry(queues, queueEvents, backends, properties, metricsProvider);
  }

  @Bean
  @ConditionalOnMissingBean
  public WorkerFactory bullMQWorkerFactory(
      SmartLifecycleRegistry registry,
      BullMQComponentFactory factory,
      ObjectProvider<BullMQTracer> tracerProvider,
      ObjectProvider<BullMQMetricsBinder> metricsProvider) {
    return new WorkerFactory(registry, factory, tracerProvider, metricsProvider);
  }
}
