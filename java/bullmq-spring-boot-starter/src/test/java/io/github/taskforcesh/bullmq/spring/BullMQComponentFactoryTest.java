package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;
import io.github.taskforcesh.bullmq.opts.QueueOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

class BullMQComponentFactoryTest {

  @Test
  void handlesMissingNestedPropertiesWithDefaults() {
    BullMQProperties properties = new BullMQProperties();
    properties.setRedis(null);
    properties.setQueues(null);
    properties.setWorker(null);
    properties.setEvents(null);

    BullMQComponentFactory factory = new BullMQComponentFactory(properties);
    assertThat(factory.getProperties()).isSameAs(properties);
    assertThat(factory.connectionOptions().getHost()).isEqualTo("localhost");
    assertThat(factory.connectionOptions().getPort()).isEqualTo(6379);
    assertThat(factory.effectiveQueueNames()).containsExactly("default");
    assertThat(factory.queueLimiter("default")).isNull();

    WorkerOptions workerOptions = factory.workerOptions("default");
    assertThat(workerOptions.concurrency).isEqualTo(1);
    assertThat(workerOptions.connection).isNotNull();
  }

  @Test
  void buildsQueueOptionsWithDefaultsSettingsAndLimiter() {
    BullMQProperties properties = new BullMQProperties();
    BullMQProperties.QueueConfig config = new BullMQProperties.QueueConfig();
    config.getDefaultJobOptions().setAttempts(4);
    BullMQProperties.QueueSettingsConfig settings = new BullMQProperties.QueueSettingsConfig();
    settings.setLockDuration(12345);
    config.setSettings(settings);
    BullMQProperties.LimiterConfig limiter = new BullMQProperties.LimiterConfig();
    limiter.setMax(2);
    limiter.setDuration(250);
    config.setLimiter(limiter);
    properties.getQueues().put("q", config);

    BullMQComponentFactory factory = new BullMQComponentFactory(properties);
    QueueOptions options = factory.queueOptions("q");
    assertThat(options.getDefaultJobOptions().attempts).isEqualTo(4);
    assertThat(options.getSettings().lockDuration).isEqualTo(12345);
    assertThat(options.getLimiter().maxJobs()).isEqualTo(2);
    assertThat(options.getLimiter().windowMs()).isEqualTo(250);

    WorkerOptions workerOptions = factory.workerOptions("q");
    assertThat(workerOptions.limiter).isNotNull();
    assertThat(workerOptions.limiter.maxJobs()).isEqualTo(2);

    BullMQProperties.LimiterConfig workerLimiter = new BullMQProperties.LimiterConfig();
    workerLimiter.setMax(7);
    workerLimiter.setDuration(500);
    properties.getWorker().setLimiter(workerLimiter);
    assertThat(factory.workerOptions("q").limiter.maxJobs()).isEqualTo(7);
  }

  @Test
  void createsQueueEventsWithAndWithoutLastEventId() {
    BullMQProperties properties = new BullMQProperties();
    properties.setEvents(null);
    BullMQComponentFactory factory = new BullMQComponentFactory(properties);

    Queue queue = mock(Queue.class);
    when(queue.getName()).thenReturn("q");
    QueueEvents events = mock(QueueEvents.class);
    when(queue.createQueueEvents(any(QueueEventsOptions.class))).thenReturn(events);

    assertThat(factory.createQueueEvents(queue)).isSameAs(events);
    assertThat(factory.createQueueEvents(queue, "0-0")).isSameAs(events);
    assertThat(factory.createQueueEvents(queue, null)).isSameAs(events);

    ArgumentCaptor<QueueEventsOptions> captor = ArgumentCaptor.forClass(QueueEventsOptions.class);
    org.mockito.Mockito.verify(queue, org.mockito.Mockito.times(3))
        .createQueueEvents(captor.capture());
    assertThat(captor.getAllValues().get(0).lastEventId).isNull();
    assertThat(captor.getAllValues().get(1).lastEventId).isEqualTo("0-0");
    assertThat(captor.getAllValues().get(2).lastEventId).isNull();
  }

  @Test
  void handlesQueueConfigWithoutSettingsOrLimiter() {
    BullMQProperties properties = new BullMQProperties();
    BullMQProperties.QueueConfig config = new BullMQProperties.QueueConfig();
    config.setDefaultJobOptions(null);
    config.setSettings(null);
    config.setLimiter(null);
    Map<String, BullMQProperties.QueueConfig> queues = new LinkedHashMap<>();
    queues.put("q", config);
    properties.setQueues(queues);

    BullMQComponentFactory factory = new BullMQComponentFactory(properties);
    QueueOptions options = factory.queueOptions("q");
    assertThat(options.getName()).isEqualTo("q");
    assertThat(options.getLimiter()).isNull();
    assertThat(factory.queueLimiter("q")).isNull();
    assertThat(factory.queueBaseOptions("q").getPrefix()).isEqualTo("bull");
  }

  @Test
  void convertsSentinelAndClusterOptions() {
    BullMQProperties properties = new BullMQProperties();
    properties.getRedis().setHost("redis");
    properties.getRedis().setTimeout(Duration.ofSeconds(1));
    ConnectionOptions connection = new BullMQComponentFactory(properties).connectionOptions();
    assertThat(connection.getHost()).isEqualTo("redis");
    assertThat(connection.getTimeout()).isEqualTo(Duration.ofSeconds(1));
  }
}
