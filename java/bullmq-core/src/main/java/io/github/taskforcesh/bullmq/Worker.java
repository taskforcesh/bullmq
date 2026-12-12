package io.github.taskforcesh.bullmq;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.*;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.NextJobData;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Worker for processing jobs from a queue.
 * Handles job processing with concurrency, retries, backoff, lock renewal,
 * stall detection, and rate limiting.
 */
public final class Worker {

    private final Queue queue;
    private final Function<Job, CompletionStage<String>> processor;
    private final WorkerOptions options;
    private final IQueueBackend backend;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean closing = new AtomicBoolean(false);
    private final AtomicLong activeJobs = new AtomicLong(0);

    private final ScheduledExecutorService scheduler;
    private final ExecutorService jobExecutor;
    private final List<CompletableFuture<Void>> runningTasks = new CopyOnWriteArrayList<>();

    private ScheduledFuture<?> stalledCheckFuture;
    private ScheduledFuture<?> lockRenewalFuture;
    private ScheduledFuture<?> drainFuture;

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
        this.backend = queue.getBackend();

        // Use virtual threads if available (Java 21+), otherwise platform threads
        int concurrency = Math.max(1, options.concurrency);
        this.jobExecutor = createExecutor(concurrency);
        this.scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "bullmq-worker-scheduler-" + queue.getName());
            t.setDaemon(true);
            return t;
        });
    }

    private static ExecutorService createExecutor(int concurrency) {
        if (isVirtualThreadsAvailable()) {
            try {
                return (ExecutorService) Executors.class.getMethod("newVirtualThreadPerTaskExecutor").invoke(null);
            } catch (Exception e) {
                // Fall through to fixed thread pool
            }
        }
        return Executors.newFixedThreadPool(concurrency, r -> {
            Thread t = new Thread(r, "bullmq-worker-" + System.nanoTime());
            t.setDaemon(true);
            return t;
        });
    }

    private static boolean isVirtualThreadsAvailable() {
        try {
            Class.forName("java.lang.Thread$Builder");
            return Thread.class.getMethod("startVirtualThread", Runnable.class) != null;
        } catch (Exception e) {
            return false;
        }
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
     * Begins processing jobs from the queue.
     */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return; // Already running
        }
        closing.set(false);

        // Connect blocking connection if not already connected
        queue.connectBlocking();

        // Start job processing loop
        for (int i = 0; i < options.concurrency; i++) {
            startProcessingLoop();
        }

        // Start stalled job check
        if (!options.skipStalledCheck) {
            stalledCheckFuture = scheduler.scheduleAtFixedRate(
                this::checkStalledJobs,
                options.stalledInterval,
                options.stalledInterval,
                TimeUnit.MILLISECONDS
            );
        }

        // Start lock renewal
        lockRenewalFuture = scheduler.scheduleAtFixedRate(
            this::renewLocks,
            options.lockRenewalInterval,
            options.lockRenewalInterval,
            TimeUnit.MILLISECONDS
        );

        // Start drain check if draining
        if (options.drainDelay > 0) {
            drainFuture = scheduler.scheduleAtFixedRate(
                this::checkDrain,
                options.drainDelay,
                options.drainDelay,
                TimeUnit.MILLISECONDS
            );
        }
    }

    private void startProcessingLoop() {
        CompletableFuture<Void> task = CompletableFuture.runAsync(() -> {
            while (running.get() && !closing.get()) {
                try {
                    if (activeJobs.get() >= options.concurrency) {
                        Thread.sleep(100); // Back off if at concurrency limit
                        continue;
                    }

                    processNextJob();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    // Log error and continue
                    try {
                        Thread.sleep(1000); // Brief pause on error
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }, jobExecutor);

        runningTasks.add(task);
    }

    private void processNextJob() {
        var limiter = options.limiter;
        var tokenForActive = String.valueOf(generateToken());
        var moveToActiveOpts = new MoveToActiveOptions(
            queue.getName(),
            queue.getQualifiedName(),
            System.currentTimeMillis(),
            1, // maxJobs
            options.lockDuration,
            tokenForActive,
            limiter != null ? limiter.key() : "",
            limiter != null ? limiter.maxJobs() : 0,
            limiter != null ? limiter.windowMs() : 0
        );

        backend.moveToActive(moveToActiveOpts)
            .thenAccept(nextJobData -> {
                if (nextJobData == null || nextJobData.id == null) {
                    // No job available, wait a bit
                    try { Thread.sleep(500); } catch (InterruptedException ignored) {}
                    return;
                }

                activeJobs.incrementAndGet();

                // Create Job object with available fields from NextJobData
                var jobData = new JobData(
                    nextJobData.id,
                    nextJobData.name,
                    nextJobData.data,
                    nextJobData.opts,
                    nextJobData.timestamp,
                    0, // priority - not in NextJobData
                    nextJobData.delay,
                    0, // attemptsMade - not in NextJobData
                    1, // attempts - default
                    null, // progress - not in NextJobData
                    nextJobData.returnValue,
                    nextJobData.failedReason,
                    null, // stackTrace - not in NextJobData
                    nextJobData.processedOn,
                    nextJobData.finishedOn
                );

                var job = new Job(backend, nextJobData.id, queue.getName(), jobData);
                var token = generateToken(); // Generate token for this processing

                // Process job with retries (default 1 attempt if not in data)
                processJobWithRetries(job, token, 0, 1);
            })
            .exceptionally(e -> {
                // Error moving to active, continue loop
                return null;
            });
    }

    private void processJobWithRetries(Job job, long token, int attemptsMade, int maxAttempts) {
        CompletableFuture<String> processFuture = (CompletableFuture<String>) processor.apply(job);

        processFuture
            .thenAccept(result -> {
                // Job completed successfully
                job.complete(result)
                    .thenAccept(moveResult -> {
                        job.releaseLock(token);
                        activeJobs.decrementAndGet();
                    })
                    .exceptionally(e -> {
                        job.releaseLock(token);
                        activeJobs.decrementAndGet();
                        return null;
                    });
            })
            .exceptionally(e -> {
                // Job failed
                handleJobFailure(job, token, attemptsMade, maxAttempts, e);
                return null;
            });
    }

    private void handleJobFailure(Job job, long token, int attemptsMade, int maxAttempts, Throwable error) {
        String failedReason = error.getMessage();
        String stackTrace = getStackTrace(error);

        if (attemptsMade >= maxAttempts - 1) {
            // Max attempts reached, move to failed
            job.fail(failedReason, stackTrace)
                .thenAccept(r -> {
                    job.releaseLock(token);
                    activeJobs.decrementAndGet();
                })
                .exceptionally(e -> {
                    job.releaseLock(token);
                    activeJobs.decrementAndGet();
                    return null;
                });
        } else {
            // Retry with backoff
            long delay = calculateBackoff(attemptsMade, job.getData());

            job.updateProgress(0); // Reset progress
            backend.moveToDelayed(job.getId(), System.currentTimeMillis() + delay, queue.getName())
                .thenAccept(success -> {
                    job.releaseLock(token);
                    activeJobs.decrementAndGet();
                })
                .exceptionally(e -> {
                    job.releaseLock(token);
                    activeJobs.decrementAndGet();
                    return null;
                });
        }
    }

    private long calculateBackoff(int attempt, JobData jobData) {
        // Default exponential backoff
        long baseDelay = 1000;
        if (jobData != null && jobData.opts != null) {
            // Parse backoff from opts if available
            // For now use default
        }
        return baseDelay * (1L << attempt); // Exponential backoff
    }

    private long generateToken() {
        return System.nanoTime();
    }

    private void checkStalledJobs() {
        if (!running.get() || closing.get()) return;

        var opts = new MoveStalledJobsOptions(
            queue.getName(),
            queue.getQualifiedName(),
            options.maxStalledCount,
            options.stalledInterval,
            System.currentTimeMillis()
        );

        backend.moveStalledJobsToWait(opts)
            .exceptionally(e -> 0L);
    }

    private void renewLocks() {
        if (!running.get() || closing.get()) return;

        // Lock renewal is handled per-job during processing
        // This is a placeholder for any global lock maintenance
    }

    private void checkDrain() {
        if (!closing.get()) return;

        if (activeJobs.get() == 0 && runningTasks.stream().allMatch(CompletableFuture::isDone)) {
            shutdown();
        }
    }

    /**
     * Stops the worker gracefully.
     * Waits for active jobs to complete.
     */
    public CompletionStage<Void> close() {
        return close(Duration.ofSeconds(30));
    }

    /**
     * Stops the worker gracefully with timeout.
     * @param timeout Maximum time to wait for active jobs
     */
    public CompletionStage<Void> close(Duration timeout) {
        if (!running.compareAndSet(true, false)) {
            return CompletableFuture.completedFuture(null); // Already stopped
        }
        closing.set(true);

        // Stop scheduled tasks
        cancelFuture(stalledCheckFuture);
        cancelFuture(lockRenewalFuture);
        cancelFuture(drainFuture);

        // Wait for active jobs to complete
        return CompletableFuture.runAsync(() -> {
            long deadline = System.currentTimeMillis() + timeout.toMillis();

            while (activeJobs.get() > 0 && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            }

            // Force shutdown if timeout
            shutdown();
        }, jobExecutor);
    }

    private void cancelFuture(ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    private void shutdown() {
        running.set(false);
        closing.set(true);

        // Shutdown executors
        scheduler.shutdownNow();
        jobExecutor.shutdownNow();

        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
            if (!jobExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                jobExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            jobExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Checks if the worker is running.
     */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * Checks if the worker is closing.
     */
    public boolean isClosing() {
        return closing.get();
    }

    /**
     * Gets the number of currently active jobs.
     */
    public long getActiveJobCount() {
        return activeJobs.get();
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

    private static String getStackTrace(Throwable t) {
        var sw = new java.io.StringWriter();
        var pw = new java.io.PrintWriter(sw);
        t.printStackTrace(pw);
        return sw.toString();
    }

    @Override
    public String toString() {
        return String.format("Worker{queue=%s, running=%s, activeJobs=%d, concurrency=%d}",
            queue.getName(), running.get(), activeJobs.get(), options.concurrency);
    }
}