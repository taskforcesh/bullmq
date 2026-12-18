package io.github.taskforcesh.bullmq.spring;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;

/**
 * BullMQ Spring Boot auto-configuration. Creates and configures IQueueBackend beans for each
 * configured queue.
 */
@AutoConfiguration
@EnableConfigurationProperties(BullMQProperties.class)
@ConditionalOnClass(IQueueBackend.class)
public class BullMQAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean
  public IQueueBackend bullMQBackend(BullMQProperties properties) {
    ConnectionOptions connOpts =
        properties.getRedis() == null ? null : properties.getRedis().toConnectionOptions();
    if (connOpts == null) {
      connOpts =
          new ConnectionOptions(
              "localhost",
              6379,
              null,
              0,
              "bullmq-java",
              Duration.ofSeconds(5),
              false,
              null,
              null,
              null,
              true,
              true,
              3,
              null);
    }

    // Build backend for default queue (first queue or default)
    String defaultQueueName =
        properties.getQueues().isEmpty()
            ? "default"
            : properties.getQueues().keySet().iterator().next();
    QueueBaseOptions queueOpts =
        buildQueueOptions(
            defaultQueueName,
            properties.getPrefix(),
            connOpts,
            properties.getQueues().get(defaultQueueName));

    return BackendBuilder.create(connOpts, queueOpts)
        .buildAndWaitReady(Duration.ofSeconds(30), Duration.ofSeconds(1));
  }

  @Bean
  @ConditionalOnMissingBean(name = "bullMQBackendMap")
  public Map<String, IQueueBackend> bullMQBackendMap(BullMQProperties properties) {
    ConnectionOptions connOpts =
        properties.getRedis() == null ? null : properties.getRedis().toConnectionOptions();
    if (connOpts == null) {
      connOpts =
          new ConnectionOptions(
              "localhost",
              6379,
              null,
              0,
              "bullmq-java",
              Duration.ofSeconds(5),
              false,
              null,
              null,
              null,
              true,
              true,
              3,
              null);
    }

    Map<String, IQueueBackend> backends = new HashMap<>();
    for (Map.Entry<String, BullMQProperties.QueueConfig> entry :
        properties.getQueues().entrySet()) {
      String queueName = entry.getKey();
      QueueBaseOptions queueOpts =
          buildQueueOptions(queueName, properties.getPrefix(), connOpts, entry.getValue());
      IQueueBackend backend =
          BackendBuilder.create(connOpts, queueOpts)
              .buildAndWaitReady(Duration.ofSeconds(30), Duration.ofSeconds(1));
      backends.put(queueName, backend);
    }
    return backends;
  }

  private QueueBaseOptions buildQueueOptions(
      String name, String prefix, ConnectionOptions connOpts, BullMQProperties.QueueConfig config) {
    QueueBaseOptions.Builder builder =
        QueueBaseOptions.builder().name(name).prefix(prefix).connection(connOpts);

    if (config != null) {
      if (config.getDefaultJobOptions() != null) {
        builder.defaultJobOptions(config.getDefaultJobOptions());
      }
      if (config.getSettings() != null) {
        builder.settings(config.getSettings());
      }
    }

    return builder.build();
  }
}
