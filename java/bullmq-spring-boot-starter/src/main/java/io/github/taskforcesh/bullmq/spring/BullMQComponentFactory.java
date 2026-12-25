package io.github.taskforcesh.bullmq.spring;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;
import io.github.taskforcesh.bullmq.opts.QueueOptions;
import io.github.taskforcesh.bullmq.opts.QueueSettings;
import io.github.taskforcesh.bullmq.opts.RateLimiterOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/**
 * Shared factory for BullMQ queues, backends, event consumers and workers. It builds core options
 * from {@link BullMQProperties} and is reused by auto-configuration, lifecycle management and the
 * annotation processor so that no component creates duplicate connections.
 */
public class BullMQComponentFactory {

  private static final Logger log = LoggerFactory.getLogger(BullMQComponentFactory.class);
  private static final Duration READY_TIMEOUT = Duration.ofSeconds(30);
  private static final Duration READY_INTERVAL = Duration.ofSeconds(1);

  private final BullMQProperties properties;

  public BullMQComponentFactory(BullMQProperties properties) {
    this.properties = properties;
  }

  /**
   * Returns the configured properties.
   *
   * @return properties
   */
  public BullMQProperties getProperties() {
    return properties;
  }

  /**
   * Builds the immutable core connection options from the configured Redis properties.
   *
   * @return connection options
   */
  public ConnectionOptions connectionOptions() {
    if (properties.getRedis() == null) {
      return new BullMQProperties.RedisProperties().toConnectionOptions();
    }
    return properties.getRedis().toConnectionOptions();
  }

  /**
   * Returns the effective queue names: configured queues in order, or {@code "default"} when none
   * are configured.
   *
   * @return queue names
   */
  public List<String> effectiveQueueNames() {
    if (properties.getQueues() == null || properties.getQueues().isEmpty()) {
      return List.of("default");
    }
    return new ArrayList<>(properties.getQueues().keySet());
  }

  /**
   * Builds core queue options, including default job options, settings and limiter, for a queue.
   *
   * @param queueName queue name
   * @return queue options
   */
  public QueueOptions queueOptions(String queueName) {
    BullMQProperties.QueueConfig config =
        properties.getQueues() != null ? properties.getQueues().get(queueName) : null;
    QueueOptions.Builder builder =
        QueueOptions.builder()
            .name(queueName)
            .prefix(properties.getPrefix())
            .connection(connectionOptions());

    if (config != null) {
      if (config.getDefaultJobOptions() != null) {
        JobsOptions defaults = config.getDefaultJobOptions().toJobsOptions();
        if (defaults != null) {
          builder.defaultJobOptions(defaults);
        }
      }
      if (config.getSettings() != null) {
        builder.settings(config.getSettings().toQueueSettings());
      }
      if (config.getLimiter() != null) {
        RateLimiterOptions limiter = config.getLimiter().toRateLimiterOptions();
        if (limiter != null) {
          builder.limiter(limiter);
        }
      }
    }
    return builder.build();
  }

  /**
   * Builds the core queue base options used to create a backend for a queue.
   *
   * @param queueName queue name
   * @return queue base options
   */
  public QueueBaseOptions queueBaseOptions(String queueName) {
    QueueOptions options = queueOptions(queueName);
    QueueSettings settings = options.getSettings();
    return QueueBaseOptions.builder()
        .name(options.getName())
        .prefix(options.getPrefix())
        .connection(options.getConnection())
        .defaultJobOptions(options.getDefaultJobOptions())
        .settings(settings)
        .build();
  }

  /**
   * Creates a Redis backend for a queue and waits until it is ready.
   *
   * @param queueName queue name
   * @return ready backend
   */
  public IQueueBackend createBackend(String queueName) {
    return BackendBuilder.create(connectionOptions(), queueBaseOptions(queueName))
        .buildAndWaitReady(READY_TIMEOUT, READY_INTERVAL);
  }

  /**
   * Creates one backend per effective queue, preserving configuration order.
   *
   * @return map of queue name to backend
   */
  public Map<String, IQueueBackend> createBackends() {
    Map<String, IQueueBackend> backends = new LinkedHashMap<>();
    for (String queueName : effectiveQueueNames()) {
      backends.put(queueName, createBackend(queueName));
    }
    return backends;
  }

  /**
   * Creates a Queue reusing the given backend.
   *
   * @param queueName queue name
   * @param backend backend bound to the queue
   * @return queue instance
   */
  public Queue createQueue(String queueName, IQueueBackend backend) {
    return new Queue(backend, queueName, properties.getPrefix());
  }

  /**
   * Creates a QueueEvents consumer for the given queue using the configured event options.
   *
   * @param queue queue to consume events from
   * @return queue events consumer
   */
  public QueueEvents createQueueEvents(Queue queue) {
    BullMQProperties.EventsConfig events = properties.getEvents();
    if (events == null) {
      events = new BullMQProperties.EventsConfig();
    }
    return configureErrorHandler(
        queue,
        queue.createQueueEvents(events.toQueueEventsOptions(queue.getName(), connectionOptions())));
  }

  /**
   * Creates a QueueEvents consumer starting from the given event id.
   *
   * @param queue queue to consume events from
   * @param lastEventId event id to start reading from, e.g. {@code 0-0}
   * @return queue events consumer
   */
  public QueueEvents createQueueEvents(Queue queue, String lastEventId) {
    BullMQProperties.EventsConfig events = properties.getEvents();
    if (events == null) {
      events = new BullMQProperties.EventsConfig();
    }
    QueueEventsOptions options = events.toQueueEventsOptions(queue.getName(), connectionOptions());
    if (lastEventId != null) {
      options =
          QueueEventsOptions.builder()
              .name(options.name)
              .connection(options.connection)
              .blockingTimeout(options.blockingTimeout)
              .autorun(options.autorun)
              .lastEventId(lastEventId)
              .build();
    }
    return configureErrorHandler(queue, queue.createQueueEvents(options));
  }

  private QueueEvents configureErrorHandler(Queue queue, QueueEvents events) {
    events.setErrorHandler(
        error -> log.error("BullMQ queue events error on queue {}", queue.getName(), error));
    return events;
  }

  /**
   * Returns the limiter configured for a queue, or {@code null}.
   *
   * @param queueName queue name
   * @return queue limiter or null
   */
  public RateLimiterOptions queueLimiter(String queueName) {
    BullMQProperties.QueueConfig config =
        properties.getQueues() != null ? properties.getQueues().get(queueName) : null;
    if (config == null || config.getLimiter() == null) {
      return null;
    }
    return config.getLimiter().toRateLimiterOptions();
  }

  /**
   * Creates a pre-populated worker options builder for a queue. The worker limiter takes precedence
   * over the queue limiter.
   *
   * @param queueName queue name
   * @return worker options builder
   */
  public WorkerOptions.Builder workerOptionsBuilder(String queueName) {
    BullMQProperties.WorkerConfig worker = properties.getWorker();
    if (worker == null) {
      worker = new BullMQProperties.WorkerConfig();
    }
    return worker.toWorkerOptionsBuilder(connectionOptions(), queueLimiter(queueName));
  }

  /**
   * Builds worker options for a queue.
   *
   * @param queueName queue name
   * @return worker options
   */
  public WorkerOptions workerOptions(String queueName) {
    return workerOptionsBuilder(queueName).build();
  }

  /**
   * Creates a Worker using an existing Queue and backend connection.
   *
   * @param queue queue bound to an existing backend
   * @param processor job processor
   * @param options worker options
   * @return worker instance
   */
  public Worker createWorker(
      Queue queue, Function<Job, CompletionStage<String>> processor, WorkerOptions options) {
    return Worker.create(queue, processor, options);
  }
}
