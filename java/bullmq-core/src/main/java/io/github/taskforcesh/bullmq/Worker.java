package io.github.taskforcesh.bullmq;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * Worker for processing jobs from a queue.
 * Handles job processing with concurrency, retries, and backoff.
 */
public final class Worker {

    private final Queue queue;
    private final Function<Job, CompletionStage<String>> processor;
    private final WorkerOptions options;
    private volatile boolean running = false;
    private volatile boolean closing = false;

    /**
     * Creates a new Worker.
     * @param queue Queue to process jobs from
     * @param processor Job processor function
     * @param options Worker options
     */
    Worker(Queue queue, Function<Job, CompletionStage<String>> processor, WorkerOptions options) {
        this.queue = queue;
        this.processor = processor;
        this.options = options;
    }

    /**
     * Creates a Worker with default options.
     * @param queue Queue to process jobs from
     * @param processor Job processor function
     * @return Worker instance
     */
    public static Worker create(Queue queue, Function<Job, CompletionStage<String>> processor) {
        return new Worker(queue, processor, WorkerOptions.builder().build());
    }

    /**
     * Creates a Worker with options.
     * @param queue Queue to process jobs from
     * @param processor Job processor function
     * @param options Worker options
     * @return Worker instance
     */
    public static Worker create(Queue queue, Function<Job, CompletionStage<String>> processor, WorkerOptions options) {
        return new Worker(queue, processor, options);
    }

    /**
     * Starts the worker.
     */
    public void start() {
        if (running) {
            return;
        }
        running = true;
        // Actual processing loop would be implemented here
        // This is a placeholder for the full implementation
    }

    /**
     * Stops the worker gracefully.
     */
    public CompletionStage<Void> close() {
        closing = true;
        running = false;
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Checks if the worker is running.
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * Checks if the worker is closing.
     */
    public boolean isClosing() {
        return closing;
    }

    /**
     * Gets the queue this worker processes.
     */
    public Queue getQueue() {
        return queue;
    }

    /**
     * Gets the worker options.
     */
    public WorkerOptions getOptions() {
        return options;
    }

    @Override
    public String toString() {
        return "Worker{queue=" + queue.getName() + ", running=" + running + "}";
    }
}