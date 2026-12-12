package io.github.taskforcesh.bullmq.spring.lifecycle;

import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.SmartLifecycle;

/**
 * Auto-configuration for BullMQ lifecycle management.
 * Registers Queue and Worker beans as SmartLifecycle components.
 */
@AutoConfiguration
@ConditionalOnBean(IQueueBackend.class)
public class BullMQLifecycleAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public Map<String, Queue> bullMQQueues(IQueueBackend backend) {
        Map<String, Queue> queues = new ConcurrentHashMap<>();

        // Register default queue
        String defaultQueueName = "default";
        Queue queue = new Queue(backend, defaultQueueName);
        queue.connect();
        queue.connectBlocking();
        queues.put(defaultQueueName, queue);

        return queues;
    }

    @Bean
    @ConditionalOnMissingBean
    public SmartLifecycleRegistry bullMQLifecycleRegistry(Map<String, Queue> queues) {
        return new SmartLifecycleRegistry(queues);
    }

    /**
     * SmartLifecycle registry for managing Queue and Worker lifecycle.
     */
    public static class SmartLifecycleRegistry implements SmartLifecycle {

        private final Map<String, Queue> queues;
        private final Map<String, Worker> workers = new ConcurrentHashMap<>();
        private volatile boolean running = false;

        public SmartLifecycleRegistry(Map<String, Queue> queues) {
            this.queues = queues;
        }

        public void registerWorker(String name, Worker worker) {
            workers.put(name, worker);
            if (running) {
                worker.start();
            }
        }

        public void registerQueue(String name, Queue queue) {
            queues.put(name, queue);
        }

        @Override
        public void start() {
            // Start all queues
            for (Queue queue : queues.values()) {
                queue.connect();
                queue.connectBlocking();
            }

            // Start all workers
            for (Worker worker : workers.values()) {
                if (!worker.isRunning()) {
                    worker.start();
                }
            }
            running = true;
        }

        @Override
        public void stop() {
            // Stop all workers
            for (Worker worker : workers.values()) {
                if (worker.isRunning()) {
                    worker.close(Duration.ofSeconds(30)).toCompletableFuture().join();
                }
            }

            // Close all queues
            for (Queue queue : queues.values()) {
                queue.close();
            }
            running = false;
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public int getPhase() {
            return Integer.MAX_VALUE - 100; // Start late, stop early
        }
    }

    /**
     * Factory bean for creating Workers with SmartLifecycle integration.
     */
    @Bean
    public WorkerFactory bullMQWorkerFactory(SmartLifecycleRegistry registry) {
        return new WorkerFactory(registry);
    }

    public static class WorkerFactory {
        private final SmartLifecycleRegistry registry;

        public WorkerFactory(SmartLifecycleRegistry registry) {
            this.registry = registry;
        }

        public Worker createWorker(String queueName, QueueBaseOptions queueOptions,
                                   Function<io.github.taskforcesh.bullmq.Job, java.util.concurrent.CompletionStage<String>> processor) {
            return createWorker(queueName, queueOptions, processor, WorkerOptions.builder().build());
        }

        public Worker createWorker(String queueName, QueueBaseOptions queueOptions,
                                   Function<io.github.taskforcesh.bullmq.Job, java.util.concurrent.CompletionStage<String>> processor,
                                   WorkerOptions workerOptions) {
            IQueueBackend backend = queueOptions.getConnection() != null
                ? io.github.taskforcesh.bullmq.backend.BackendBuilder.create(queueOptions.getConnection(), queueOptions).build()
                : null;
            if (backend == null) {
                throw new IllegalStateException("Cannot create worker without backend");
            }
            Queue queue = new Queue(backend, queueName, queueOptions.getPrefix());
            Worker worker = Worker.create(queue, processor, workerOptions);
            registry.registerWorker(queueName, worker);
            return worker;
        }
    }
}