package io.github.taskforcesh.bullmq;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.*;
import io.github.taskforcesh.bullmq.model.*;
import io.github.taskforcesh.bullmq.opts.*;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Flow Producer for managing job dependencies (parent-child relationships).
 * Supports adding jobs with dependencies, creating job flows, and managing
 * parent-child relationships across queues.
 */
public final class FlowProducer {

    private final IQueueBackend backend;
    private final String prefix;

    /**
     * Creates a new FlowProducer instance.
     * @param backend Backend implementation
     * @param prefix Key prefix (default: "bull")
     */
    public FlowProducer(IQueueBackend backend, String prefix) {
        this.backend = backend;
        this.prefix = prefix;
    }

    /**
     * Creates a FlowProducer with default "bull" prefix.
     */
    public FlowProducer(IQueueBackend backend) {
        this(backend, "bull");
    }

    /**
     * Adds a job with optional parent-child dependencies.
     * If parent is specified, this job will wait for the parent to complete
     * before being processed (depending on parent options).
     * @param options Add job options with parent info
     * @return CompletionStage with the job ID
     */
    public CompletionStage<String> addJob(AddJobOptions options) {
        return backend.addJob(options);
    }

    /**
     * Adds multiple jobs with dependencies in a batch.
     * @param optionsList List of add job options
     * @return CompletionStage with list of job IDs
     */
    public CompletionStage<List<String>> addJobs(List<AddJobOptions> optionsList) {
        return backend.addJobs(optionsList);
    }

    /**
     * Adds a parent-child dependency between jobs.
     * The child job will wait for the parent job to complete.
     * @param options Parent job options
     * @return CompletionStage with success status
     */
    public CompletionStage<Boolean> addParentJob(AddParentJobOptions options) {
        return backend.addParentJob(options);
    }

    /**
     * Removes a child dependency from a parent.
     * @param options Remove child dependency options
     * @return CompletionStage with success status
     */
    public CompletionStage<Boolean> removeChildDependency(RemoveChildDependencyOptions options) {
        return backend.removeChildDependency(options);
    }

    /**
     * Releases a parent job if it has no more pending dependencies.
     * Called internally when a child job completes.
     * @param parentId Parent job ID
     * @param parentQueue Parent queue name
     * @return CompletionStage with success status
     */
    public CompletionStage<Boolean> releaseParentIfNoPendingDependencies(String parentId, String parentQueue) {
        return backend.releaseParentIfNoPendingDependencies(parentId, parentQueue);
    }

    /**
     * Gets dependency counts for a job (pending/finished dependencies).
     * @param jobId Job ID
     * @return CompletionStage with dependency counts
     */
    public CompletionStage<DependencyCounts> getDependencyCounts(String jobId) {
        return backend.getDependencyCounts(jobId);
    }

    /**
     * Reprocesses a job (creates a new job with the same data and options).
     * Useful for retrying or reprocessing completed/failed jobs.
     * @param options Reprocess job options
     * @return CompletionStage with new job ID
     */
    public CompletionStage<String> reprocessJob(ReprocessJobOptions options) {
        return backend.reprocessJob(options);
    }

    /**
     * Reprocesses a job by ID.
     * @param jobId Job ID to reprocess
     * @param queueName Queue name
     * @param newJobId Optional new job ID (auto-generated if null)
     * @return CompletionStage with new job ID
     */
    public CompletionStage<String> reprocessJob(String jobId, String queueName, String newJobId) {
        var options = new ReprocessJobOptions(jobId, queueName, newJobId);
        return backend.reprocessJob(options);
    }

    // =========================================================================
    // Flow Helpers
    // =========================================================================

    /**
     * Adds a flow of jobs with dependencies.
     * Each job after the first depends on the previous job completing.
     * @param jobs List of job options (first has no parent, each subsequent depends on previous)
     * @return CompletionStage with list of job IDs
     */
    public CompletionStage<List<String>> addFlow(List<AddJobOptions> jobs) {
        if (jobs == null || jobs.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }

        // Add first job
        var firstJobIdFuture = backend.addJob(jobs.get(0));

        // Chain subsequent jobs with dependencies
        var futures = new java.util.ArrayList<CompletionStage<String>>();
        futures.add(firstJobIdFuture);

        for (int i = 1; i < jobs.size(); i++) {
            final int index = i;
            var future = firstJobIdFuture.thenCompose(parentId -> {
                var childOptions = jobs.get(index);
                // Set parent dependency - use childOptions.queueName() if available, else default
                String childQueue = ""; // Queue name not in AddJobOptions, would need to be passed separately
                var parentOpts = new AddParentJobOptions(
                    parentId,
                    childQueue,
                    childOptions.jobId() != null ? childOptions.jobId() : "",
                    childQueue,
                    childOptions.name(),
                    childOptions.data(),
                    childOptions.opts()
                );
                return backend.addParentJob(parentOpts)
                    .thenCompose(success -> backend.addJob(childOptions));
            });
            futures.add(future);
            firstJobIdFuture = future; // Chain next job to this one
        }

        // Wait for all to complete
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
            .thenApply(v -> futures.stream()
                .map(CompletionStage::toCompletableFuture)
                .map(CompletableFuture::join)
                .toList());
    }

    /**
     * Adds a flow where all jobs depend on a single parent.
     * @param parentJobId Parent job ID
     * @param parentQueue Parent queue name
     * @param childJobs List of child job options
     * @return CompletionStage with list of child job IDs
     */
    public CompletionStage<List<String>> addFanOutFlow(String parentJobId, String parentQueue, List<AddJobOptions> childJobs) {
        var futures = new java.util.ArrayList<CompletionStage<String>>();

        for (var childOptions : childJobs) {
            var future = backend.addJob(childOptions)
                .thenCompose(childId -> {
                    // Queue name not in AddJobOptions - use parentQueue as default
                    var parentOpts = new AddParentJobOptions(
                        parentJobId,
                        parentQueue,
                        childId,
                        parentQueue,
                        childOptions.name(),
                        childOptions.data(),
                        childOptions.opts()
                    );
                    return backend.addParentJob(parentOpts)
                        .thenApply(success -> childId);
                });
            futures.add(future);
        }

        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
            .thenApply(v -> futures.stream()
                .map(CompletionStage::toCompletableFuture)
                .map(CompletableFuture::join)
                .toList());
    }

    /**
     * Adds a flow where multiple parents must complete before child runs.
     * @param parentJobIds List of parent job IDs
     * @param parentQueues List of parent queue names (same size as parentJobIds)
     * @param childJob Child job options
     * @return CompletionStage with child job ID
     */
    public CompletionStage<String> addFanInFlow(List<String> parentJobIds, List<String> parentQueues, AddJobOptions childJob) {
        return backend.addJob(childJob)
            .thenCompose(childId -> {
                var futures = new java.util.ArrayList<CompletionStage<Boolean>>();
                for (int i = 0; i < parentJobIds.size(); i++) {
                    // Queue name not in AddJobOptions - use first parentQueue as default
                    var childQueue = parentQueues.isEmpty() ? "" : parentQueues.get(0);
                    var parentOpts = new AddParentJobOptions(
                        parentJobIds.get(i),
                        parentQueues.get(i),
                        childId,
                        childQueue,
                        childJob.name(),
                        childJob.data(),
                        childJob.opts()
                    );
                    futures.add(backend.addParentJob(parentOpts));
                }
                return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                    .thenApply(v -> childId);
            });
    }
}