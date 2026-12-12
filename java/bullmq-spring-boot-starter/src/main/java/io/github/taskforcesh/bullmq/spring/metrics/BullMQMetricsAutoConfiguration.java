package io.github.taskforcesh.bullmq.spring.metrics;

import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.JobCounts;
import io.github.taskforcesh.bullmq.model.JobState;

import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.MeterBinder;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Auto-configuration for BullMQ Micrometer metrics.
 * Exposes queue, worker, and job metrics to Micrometer.
 */
@AutoConfiguration
@ConditionalOnClass(MeterRegistry.class)
@ConditionalOnBean(IQueueBackend.class)
public class BullMQMetricsAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public BullMQMetricsBinder bullMQMetricsBinder(MeterRegistry registry) {
        return new BullMQMetricsBinder(registry);
    }

    /**
     * MeterBinder for BullMQ metrics.
     */
    public static class BullMQMetricsBinder implements MeterBinder {

        private final MeterRegistry registry;

        public BullMQMetricsBinder(MeterRegistry registry) {
            this.registry = registry;
        }

        @Override
        public void bindTo(MeterRegistry registry) {
            // Metrics will be registered dynamically when queues/workers are created
        }

        /**
         * Registers queue metrics.
         */
        public void registerQueueMetrics(String queueName, Queue queue) {
            String prefix = "bullmq.queue." + sanitize(queueName);

            // Job counts by state
            Gauge.builder(prefix + ".jobs.waiting", queue, q -> getCount(q, "waiting"))
                .description("Number of waiting jobs")
                .register(registry);

            Gauge.builder(prefix + ".jobs.active", queue, q -> getCount(q, "active"))
                .description("Number of active jobs")
                .register(registry);

            Gauge.builder(prefix + ".jobs.completed", queue, q -> getCount(q, "completed"))
                .description("Number of completed jobs")
                .register(registry);

            Gauge.builder(prefix + ".jobs.failed", queue, q -> getCount(q, "failed"))
                .description("Number of failed jobs")
                .register(registry);

            Gauge.builder(prefix + ".jobs.delayed", queue, q -> getCount(q, "delayed"))
                .description("Number of delayed jobs")
                .register(registry);

            // Queue size
            Gauge.builder(prefix + ".size", queue, q -> getSize(q))
                .description("Total queue size")
                .register(registry);

            // Job counters
            Counter.builder(prefix + ".jobs.added")
                .description("Total jobs added")
                .register(registry);

            Counter.builder(prefix + ".jobs.completed")
                .description("Total jobs completed")
                .register(registry);

            Counter.builder(prefix + ".jobs.failed")
                .description("Total jobs failed")
                .register(registry);

            // Processing time
            Timer.builder(prefix + ".processing.time")
                .description("Job processing time")
                .register(registry);
        }

        /**
         * Registers worker metrics.
         */
        public void registerWorkerMetrics(String workerName, Worker worker) {
            String prefix = "bullmq.worker." + sanitize(workerName);

            Gauge.builder(prefix + ".active", worker, Worker::getActiveJobCount)
                .description("Number of active jobs in worker")
                .register(registry);

            Gauge.builder(prefix + ".running", worker, w -> w.isRunning() ? 1.0 : 0.0)
                .description("Whether worker is running")
                .register(registry);

            Counter.builder(prefix + ".jobs.processed")
                .description("Total jobs processed by worker")
                .register(registry);

            Counter.builder(prefix + ".jobs.failed")
                .description("Total jobs failed in worker")
                .register(registry);

            Timer.builder(prefix + ".processing.time")
                .description("Worker job processing time")
                .register(registry);
        }

        private double getCount(Queue queue, String state) {
            try {
                JobCounts counts = queue.getJobCounts().toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
                return switch (state) {
                    case "waiting" -> counts.waiting();
                    case "active" -> counts.active();
                    case "completed" -> counts.completed();
                    case "failed" -> counts.failed();
                    case "delayed" -> counts.delayed();
                    default -> 0;
                };
            } catch (Exception e) {
                return 0;
            }
        }

        private double getSize(Queue queue) {
            try {
                return queue.getSize().toCompletableFuture().get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                return 0;
            }
        }

        private String sanitize(String name) {
            return name.replaceAll("[^a-zA-Z0-9]", "_");
        }
    }
}