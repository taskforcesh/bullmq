package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.CleanJobsOptions;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.ObliterateOptions;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.ParentOptions;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Unit tests for {@link Queue} batch loops, validation and option normalization. */
class QueueUnitTest {

  private static final class Stub {
    final List<String> calls = new ArrayList<>();
    final List<Object> args = new ArrayList<>();
    final Deque<Long> moveCursors = new ArrayDeque<>(List.of(1L, 0L));
    final Deque<Long> obliterateCursors = new ArrayDeque<>(List.of(1L, 0L));
    final IQueueBackend backend;

    Stub() {
      backend =
          (IQueueBackend)
              Proxy.newProxyInstance(
                  IQueueBackend.class.getClassLoader(),
                  new Class<?>[] {IQueueBackend.class},
                  (proxy, method, values) -> {
                    calls.add(method.getName());
                    if (values != null) {
                      for (Object value : values) {
                        args.add(value);
                      }
                    }
                    return switch (method.getName()) {
                      case "moveJobsToWait" ->
                          CompletableFuture.completedFuture(
                              moveCursors.isEmpty() ? 0L : moveCursors.removeFirst());
                      case "obliterate" ->
                          CompletableFuture.completedFuture(
                              obliterateCursors.isEmpty() ? 0L : obliterateCursors.removeFirst());
                      case "pauseQueue" -> CompletableFuture.completedFuture(true);
                      case "addJobs" -> CompletableFuture.completedFuture(List.of("id-1"));
                      case "addJob" -> CompletableFuture.completedFuture("id-1");
                      case "cleanJobs" -> CompletableFuture.completedFuture(7L);
                      case "getQueueName" -> "q";
                      case "getPrefix" -> "bull";
                      case "forQueue" -> proxy;
                      case "getJob" ->
                          CompletableFuture.completedFuture(
                              JobData.builder()
                                  .id((String) values[0])
                                  .name("job")
                                  .data("{}")
                                  .opts("{}")
                                  .build());
                      default -> {
                        if (method.getReturnType() == void.class) yield null;
                        if (method.getReturnType() == boolean.class) yield false;
                        if (method.getReturnType() == long.class) yield 0L;
                        if (method.getReturnType() == int.class) yield 0;
                        if (method.getReturnType() == String.class) yield "q";
                        yield CompletableFuture.completedFuture(null);
                      }
                    };
                  });
    }
  }

  @Test
  void addBulkRejectsDeduplicationWithParentBeforeBackendCall() {
    Stub stub = new Stub();
    Queue queue = new Queue(stub.backend, "q");
    var bad =
        AddJobOptions.builder()
            .name("n")
            .data("{}")
            .deduplication(DeduplicationOptions.builder().id("d").build())
            .parent(ParentOptions.builder().id("p").queue("q").build())
            .build();

    assertThatThrownBy(() -> queue.addBulk(List.of(bad)).toCompletableFuture().join())
        .hasRootCauseMessage("Deduplication and parent options cannot be used together");
    assertThat(stub.calls).isEmpty();
  }

  @Test
  void addBulkJobsRejectsZeroPrefixedJobIds() {
    Stub stub = new Stub();
    Queue queue = new Queue(stub.backend, "q");
    var bad = new Queue.BulkJob("n", "{}", JobsOptions.builder().jobId("0:abc").build());

    assertThatThrownBy(() -> queue.addBulkJobs(List.of(bad)).toCompletableFuture().join())
        .hasRootCauseMessage("JobId cannot be '0' or start with '0:'");
    assertThat(stub.calls).isEmpty();
  }

  @Test
  void retryJobsOverloadsPaginateUntilCursorZero() {
    Stub stub = new Stub();
    Queue queue = new Queue(stub.backend, "q");

    queue.retryJobs("failed").toCompletableFuture().join();
    assertThat(stub.calls).containsExactly("moveJobsToWait", "moveJobsToWait");

    stub.calls.clear();
    stub.args.clear();
    stub.moveCursors.addAll(List.of(1L, 0L));
    queue.retryJobs("failed", 25).toCompletableFuture().join();
    assertThat(stub.args).contains(25, 25);
    stub.calls.clear();
    stub.args.clear();
    stub.moveCursors.addAll(List.of(0L));
    queue.retryJobs(null, 0).toCompletableFuture().join();
    assertThat(stub.args).contains("failed");
    assertThat(stub.calls).hasSize(1);
  }

  @Test
  void promoteJobsDelegatesWithDelayedState() {
    Stub stub = new Stub();
    Queue queue = new Queue(stub.backend, "q");
    stub.moveCursors.clear();
    stub.moveCursors.add(0L);

    queue.promoteJobs(50).toCompletableFuture().join();

    assertThat(stub.args).contains("delayed", 50, Long.MAX_VALUE);
  }

  @Test
  void cleanNormalizesWaitingAliasAndDefaults() {
    Stub stub = new Stub();
    Queue queue = new Queue(stub.backend, "q");

    assertThat(queue.clean(15L, 3, "waiting").toCompletableFuture().join()).isEqualTo(7L);
    CleanJobsOptions waiting = (CleanJobsOptions) stub.args.get(stub.args.size() - 1);
    assertThat(waiting.state()).isEqualTo("wait");
    assertThat(waiting.graceTime()).isEqualTo(15);
    assertThat(waiting.limit()).isEqualTo(3);

    queue.clean(1L, 2, null).toCompletableFuture().join();
    CleanJobsOptions defaults = (CleanJobsOptions) stub.args.get(stub.args.size() - 1);
    assertThat(defaults.state()).isEqualTo("completed");

    queue.clean(Long.MAX_VALUE, 1, "").toCompletableFuture().join();
    CleanJobsOptions capped = (CleanJobsOptions) stub.args.get(stub.args.size() - 1);
    assertThat(capped.graceTime()).isEqualTo(Integer.MAX_VALUE);
    assertThat(capped.state()).isEqualTo("completed");
  }

  @Test
  void drainWithoutArgumentDelegatesToDrainFalse() {
    Stub stub = new Stub();
    Queue queue = new Queue(stub.backend, "q");

    queue.drain().toCompletableFuture().join();

    assertThat(stub.calls).containsExactly("drainJobs");
    var options = (io.github.taskforcesh.bullmq.backend.DrainJobsOptions) stub.args.get(0);
    assertThat(options.count()).isZero();
  }

  @Test
  void obliterateLoopsUntilCursorZeroPassingForceAndCount() {
    Stub stub = new Stub();
    Queue queue = new Queue(stub.backend, "q");

    queue.obliterate(true, 75).toCompletableFuture().join();

    assertThat(stub.calls).containsExactly("pauseQueue", "obliterate", "obliterate");
    assertThat(stub.args)
        .filteredOn(ObliterateOptions.class::isInstance)
        .allMatch(
            arg -> {
              var options = (ObliterateOptions) arg;
              return options.count() == 75 && options.force();
            });
  }

  @Test
  void delegatesRemainingQueueOperationsLifecycleAndFactories() {
    Stub stub = new Stub();
    Queue queue = new Queue(stub.backend, "q");
    AddJobOptions addJobOptions = AddJobOptions.builder().name("n").data("{}").build();

    assertThat(queue.addJob("n", "{}").toCompletableFuture().join()).isEqualTo("id-1");
    assertThat(queue.addJob(addJobOptions).toCompletableFuture().join()).isEqualTo("id-1");
    assertThat(queue.addJobs(List.of(addJobOptions)).toCompletableFuture().join())
        .containsExactly("id-1");
    assertThat(queue.add("n", "{}").toCompletableFuture().join()).isNotNull();
    assertThat(queue.add("n", "{}", JobsOptions.builder().build()).toCompletableFuture().join())
        .isNotNull();
    assertThat(
            queue
                .addBulkJobs(
                    List.of(
                        new Queue.BulkJob("n", "{}", JobsOptions.builder().build()),
                        new Queue.BulkJob("n2", null, null)))
                .toCompletableFuture()
                .join())
        .hasSize(2);
    assertThat(queue.getJobAsJob("job-1").toCompletableFuture().join().getId()).isEqualTo("job-1");
    queue.getJobs(List.of("job-1")).toCompletableFuture().join();
    queue.getJobFromAnyState("job-1").toCompletableFuture().join();
    queue.updateJobData("job-1", "{}").toCompletableFuture().join();
    queue.updateJobProgress("job-1", 50).toCompletableFuture().join();
    queue.changeJobPriority("job-1", 2).toCompletableFuture().join();
    queue.promoteJob("job-1").toCompletableFuture().join();
    queue.retryJob("job-1", 10).toCompletableFuture().join();
    queue.moveToFinished(null).toCompletableFuture().join();
    queue.removeJob("job-1", true).toCompletableFuture().join();
    queue.removeJobs(null).toCompletableFuture().join();
    queue.cleanJobs(null).toCompletableFuture().join();
    queue.drainJobs(null).toCompletableFuture().join();
    queue.getJobCountsPerPriority(1).toCompletableFuture().join();
    queue.getJobsByState(null).toCompletableFuture().join();
    queue.getJobsByStatePaginated(null).toCompletableFuture().join();
    queue.moveToDelayed("job-1", 10L, "q").toCompletableFuture().join();
    queue.changeDelay("job-1", 10L).toCompletableFuture().join();
    queue.moveToActive(null).toCompletableFuture().join();
    queue.addParentJob(null).toCompletableFuture().join();
    queue.removeChildDependency(null).toCompletableFuture().join();
    queue.releaseParentIfNoPendingDependencies("p", "q").toCompletableFuture().join();
    queue.getDependencyCounts("job-1").toCompletableFuture().join();
    queue.upsertJobScheduler(null).toCompletableFuture().join();
    queue.removeJobScheduler("s").toCompletableFuture().join();
    queue.getJobScheduler("s").toCompletableFuture().join();
    queue.getJobSchedulers(0, 10).toCompletableFuture().join();
    queue.getSchedulersCount().toCompletableFuture().join();
    queue.isRateLimited("key", 1, 1000).toCompletableFuture().join();
    queue.getMetrics().toCompletableFuture().join();
    queue.getNextDelayedJobTimestamp().toCompletableFuture().join();
    queue.moveStalledJobsToWait(null).toCompletableFuture().join();
    queue.extendLock("job-1", "token", 1000).toCompletableFuture().join();
    queue.extendLocks(null).toCompletableFuture().join();
    queue.releaseLock("job-1", "token").toCompletableFuture().join();
    queue.addEvent("{}").toCompletableFuture().join();

    queue.connect();
    queue.connectBlocking();
    queue.waitUntilReady(Duration.ofMillis(1), Duration.ofMillis(1));
    assertThat(queue.ping()).isFalse();
    queue.close();
    assertThat(queue.toString()).contains("Queue{name='q'", "prefix='bull'");

    QueueEvents events = queue.createQueueEvents();
    QueueEvents customEvents = queue.createQueueEvents(QueueEventsOptions.builder().build());
    assertThat(events.getQueue()).isSameAs(queue);
    assertThat(customEvents.getOptions()).isNotNull();

    Worker worker = queue.createWorker(job -> CompletableFuture.completedFuture("ok"));
    assertThat(worker.getQueue()).isSameAs(queue);
    worker.close(true).toCompletableFuture().join();
    Worker configured =
        queue.createWorker(
            job -> CompletableFuture.completedFuture("ok"),
            WorkerOptions.builder().concurrency(1).build());
    assertThat(configured.getOptions().concurrency).isEqualTo(1);
    configured.close(true).toCompletableFuture().join();
  }
}
