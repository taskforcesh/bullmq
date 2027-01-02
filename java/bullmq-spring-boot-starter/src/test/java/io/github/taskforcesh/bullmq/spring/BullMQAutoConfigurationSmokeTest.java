package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import io.github.taskforcesh.bullmq.spring.lifecycle.BullMQLifecycleAutoConfiguration;
import io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration;
import io.github.taskforcesh.bullmq.spring.processor.BullMQAnnotationAutoConfiguration;
import io.github.taskforcesh.bullmq.spring.tracing.BullMQTracingAutoConfiguration;

class BullMQAutoConfigurationSmokeTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  BullMQAutoConfiguration.class,
                  BullMQLifecycleAutoConfiguration.class,
                  BullMQMetricsAutoConfiguration.class,
                  BullMQTracingAutoConfiguration.class,
                  BullMQAnnotationAutoConfiguration.class));

  @Test
  void backsOffWhenDisabled() {
    runner
        .withPropertyValues("bullmq.enabled=false")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).doesNotHaveBean(BullMQComponentFactory.class);
              assertThat(context).doesNotHaveBean("bullMQBackendMap");
              assertThat(context).doesNotHaveBean("bullMQQueues");
              assertThat(context).doesNotHaveBean("bullMQAnnotationProcessor");
            });
  }

  @Test
  void bindsPropertiesWithoutRedis() {
    runner
        .withPropertyValues("bullmq.enabled=false", "bullmq.prefix=custom")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(BullMQProperties.class);
              assertThat(context.getBean(BullMQProperties.class).getPrefix()).isEqualTo("custom");
            });
  }
}
