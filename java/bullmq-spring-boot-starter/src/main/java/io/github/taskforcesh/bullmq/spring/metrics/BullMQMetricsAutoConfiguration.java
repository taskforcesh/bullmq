package io.github.taskforcesh.bullmq.spring.metrics;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.spring.BullMQAutoConfiguration;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.MeterBinder;

/**
 * Auto-configuration for BullMQ Micrometer metrics. Exposes job counters, worker gauges and job
 * duration timers with {@code queue} and {@code worker} tags.
 */
@AutoConfiguration
@AutoConfigureAfter(
    value = BullMQAutoConfiguration.class,
    // Referenced by name so the starter keeps working without Actuator on the classpath.
    name = "org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration")
@ConditionalOnClass(MeterRegistry.class)
@ConditionalOnBean({IQueueBackend.class, MeterRegistry.class})
public class BullMQMetricsAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean
  public BullMQMetricsBinder bullMQMetricsBinder(MeterRegistry registry) {
    return new BullMQMetricsBinder(registry);
  }

  /** MeterBinder and helper for BullMQ metrics. */
  public static class BullMQMetricsBinder implements MeterBinder {

    private final MeterRegistry registry;
    private final Set<String> boundQueues = ConcurrentHashMap.newKeySet();
    private final Set<String> boundWorkers = ConcurrentHashMap.newKeySet();
    private final Map<String, Counter> enqueuedCounters = new ConcurrentHashMap<>();
    private final Map<String, Counter> completedCounters = new ConcurrentHashMap<>();
    private final Map<String, Counter> failedCounters = new ConcurrentHashMap<>();
    private final Map<String, Timer> durationTimers = new ConcurrentHashMap<>();

    public BullMQMetricsBinder(MeterRegistry registry) {
      this.registry = registry;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
      // Metrics are registered when queues and workers are bound by the lifecycle.
    }

    /**
     * Registers queue level metrics.
     *
     * @param queueName queue name
     * @param queue queue instance
     */
    public void bindQueue(String queueName, Queue queue) {
      if (!boundQueues.add(queueName)) {
        return;
      }
      enqueuedCounter(queueName);
      completedCounter(queueName);
      failedCounter(queueName);
      Gauge.builder(
              "bullmq.queue.paused",
              queue,
              q -> {
                try {
                  return Boolean.TRUE.equals(
                          q.isPaused().toCompletableFuture().get(1, TimeUnit.SECONDS))
                      ? 1.0
                      : 0.0;
                } catch (Exception e) {
                  return 0.0;
                }
              })
          .description("Whether the queue is paused")
          .tag("queue", queueName)
          .register(registry);
    }

    /**
     * Registers worker level metrics.
     *
     * @param workerId worker identifier
     * @param queueName queue name
     * @param worker worker instance
     */
    public void bindWorker(String workerId, String queueName, Worker worker) {
      if (!boundWorkers.add(workerId)) {
        return;
      }
      Gauge.builder("bullmq.jobs.active", worker, Worker::getActiveJobCount)
          .description("Number of jobs currently active in the worker")
          .tag("queue", queueName)
          .tag("worker", workerId)
          .register(registry);
      Gauge.builder("bullmq.worker.concurrency", worker, w -> w.getOptions().concurrency)
          .description("Configured worker concurrency")
          .tag("queue", queueName)
          .tag("worker", workerId)
          .register(registry);
      Gauge.builder("bullmq.rate.limited", worker, w -> w.isRateLimited() ? 1.0 : 0.0)
          .description("Whether the worker is currently rate limited")
          .tag("queue", queueName)
          .tag("worker", workerId)
          .register(registry);
      durationTimer(queueName, workerId);
    }

    /**
     * Records an enqueued job event.
     *
     * @param queueName queue name
     */
    public void recordEnqueued(String queueName) {
      enqueuedCounter(queueName).increment();
    }

    /**
     * Records a completed job event.
     *
     * @param queueName queue name
     */
    public void recordCompleted(String queueName) {
      completedCounter(queueName).increment();
    }

    /**
     * Records a failed job event.
     *
     * @param queueName queue name
     */
    public void recordFailed(String queueName) {
      failedCounter(queueName).increment();
    }

    /**
     * Records the processing duration of a job.
     *
     * @param queueName queue name
     * @param workerId worker identifier
     * @param nanos duration in nanoseconds
     */
    public void recordDuration(String queueName, String workerId, long nanos) {
      durationTimer(queueName, workerId).record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
    }

    private Counter enqueuedCounter(String queueName) {
      return enqueuedCounters.computeIfAbsent(
          queueName,
          name ->
              Counter.builder("bullmq.jobs.enqueued")
                  .description("Total jobs enqueued")
                  .tag("queue", name)
                  .register(registry));
    }

    private Counter completedCounter(String queueName) {
      return completedCounters.computeIfAbsent(
          queueName,
          name ->
              Counter.builder("bullmq.jobs.completed")
                  .description("Total jobs completed")
                  .tag("queue", name)
                  .register(registry));
    }

    private Counter failedCounter(String queueName) {
      return failedCounters.computeIfAbsent(
          queueName,
          name ->
              Counter.builder("bullmq.jobs.failed")
                  .description("Total jobs failed")
                  .tag("queue", name)
                  .register(registry));
    }

    private Timer durationTimer(String queueName, String workerId) {
      return durationTimers.computeIfAbsent(
          queueName + "|" + workerId,
          key ->
              Timer.builder("bullmq.job.duration")
                  .description("Job processing duration")
                  .tag("queue", queueName)
                  .tag("worker", workerId)
                  .register(registry));
    }
  }
}
