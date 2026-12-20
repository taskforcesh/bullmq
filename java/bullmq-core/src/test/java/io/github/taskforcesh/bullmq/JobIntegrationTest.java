package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.MoveToActiveOptions;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.ParentOptions;

/** Integration tests for the M3 {@link Job} API against a real Redis. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JobIntegrationTest extends M3RedisTestSupport {

  private static final String QUEUE_NAME = "m3-job-test";

  private RedisBackend backend;
  private Queue queue;

  @BeforeAll
  void setup() {
    backend = createBackend(QUEUE_NAME);
    queue = new Queue(backend, QUEUE_NAME, PREFIX);
  }

  @BeforeEach
  void flush() {
    backend.getConnection().flushAll();
  }

  @AfterAll
  void teardown() {
    if (backend != null) {
      backend.close();
    }
  }

  private MoveToActiveOptions moveOptions(String token) {
    return new MoveToActiveOptions(
        QUEUE_NAME,
        queue.getQualifiedName(),
        System.currentTimeMillis(),
        0,
        30_000L,
        token,
        null,
        0,
        0);
  }

  private Job addAndActivate(String name, String data, String token) {
    Job job = await(queue.add(name, data));
    await(backend.moveToActive(moveOptions(token)));
    return job;
  }

  @Test
  void createAddsValidatedJobAndFromIdHydratesIt() {
    var opts = JobsOptions.builder().attempts(3).jobId("create-1").build();
    Job created = await(Job.create(backend, QUEUE_NAME, "created", "{\"a\":1}", opts));

    assertThat(created.getId()).isEqualTo("create-1");
    assertThat(await(created.getState())).isEqualTo(JobState.WAITING);

    Job loaded = await(Job.fromId(backend, QUEUE_NAME, "create-1"));
    assertThat(loaded).isNotNull();
    assertThat(loaded.getName()).isEqualTo("created");
    assertThat(loaded.getDataString()).isEqualTo("{\"a\":1}");
    assertThat(loaded.attempts()).isEqualTo(3);
    assertThat(loaded.getQueueName()).isEqualTo(QUEUE_NAME);
  }

  @Test
  void fromIdAndFromJsonHandleMissingJobs() {
    assertThat(await(Job.fromId(backend, QUEUE_NAME, "missing"))).isNull();
    assertThat(Job.fromJson(backend, QUEUE_NAME, null)).isNull();
    assertThat(Job.fromJson(backend, QUEUE_NAME, null, "x")).isNull();
  }

  @Test
  void validateOptionsRejectsContradictoryCombinations() {
    Job.validateOptions(null, false);
    Job.validateOptions(JobsOptions.builder().build(), false);

    var conflictingFlags =
        JobsOptions.builder().failParentOnFailure(true).removeDependencyOnFailure(true).build();
    assertThatThrownBy(() -> Job.validateOptions(conflictingFlags, false))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "The following options cannot be used together: "
                + "removeDependencyOnFailure, failParentOnFailure");

    var badId = JobsOptions.builder().jobId("a:b").build();
    assertThatThrownBy(() -> Job.validateOptions(badId, false))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Custom Id cannot contain :");

    var colonId = JobsOptions.builder().jobId("a:b:c").build();
    Job.validateOptions(colonId, false);

    var dedupAndParent =
        JobsOptions.builder()
            .deduplication(DeduplicationOptions.builder().id("d").build())
            .parent(ParentOptions.builder().id("p").queue(QUEUE_NAME).build())
            .build();
    assertThatThrownBy(() -> Job.validateOptions(dedupAndParent, true))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Deduplication and parent options cannot be used together");
  }

  @Test
  void updateDataProgressAndPriority() {
    Job job = await(queue.add("mutate", "{\"v\":1}"));

    assertThat(await(job.updateData("{\"v\":2}"))).isTrue();
    assertThat(await(job.updateProgress(Map.of("step", 2)))).isTrue();

    JobData raw = await(queue.getJob(job.getId()));
    assertThat(raw.data).isEqualTo("{\"v\":2}");
    assertThat(raw.progress).isEqualTo("{\"step\":2}");

    assertThat(await(job.changePriority(5))).isTrue();
    assertThat(await(queue.getJobCounts()).waiting()).isZero();
    assertThat(await(queue.getWaitingCount())).isZero();
    assertThat(await(job.getState())).isEqualTo(JobState.WAITING);

    assertThat(await(backend.updateJobData("missing-job", "{}"))).isFalse();
  }

  @Test
  void promoteMovesDelayedJobToWait() {
    Job job = await(queue.add("later", "{}", JobsOptions.builder().delay(60_000L).build()));
    assertThat(await(job.getState())).isEqualTo(JobState.DELAYED);

    assertThat(await(job.promote())).isTrue();
    assertThat(await(job.getState())).isEqualTo(JobState.WAITING);
  }

  @Test
  void retryMovesFailedJobBackToWait() {
    Job job = addAndActivate("retry", "{}", "retry-token");
    await(job.fail("boom", null, "retry-token"));
    assertThat(await(job.getState())).isEqualTo(JobState.FAILED);

    assertThat(await(job.retry())).isTrue();
    assertThat(await(job.getState())).isEqualTo(JobState.WAITING);
    assertThat(await(queue.getFailedCount())).isZero();
  }

  @Test
  void retryCompletedJobFromCompletedState() {
    Job job = addAndActivate("retry-completed", "{}", "retry-completed-token");
    await(job.complete("done", "retry-completed-token"));
    assertThat(await(job.getState())).isEqualTo(JobState.COMPLETED);

    assertThat(await(job.retry("completed"))).isTrue();
    assertThat(await(job.getState())).isEqualTo(JobState.WAITING);
    assertThat(await(queue.getCompletedCount())).isZero();
  }

  @Test
  void moveToWaitReturnsActiveJobToWait() {
    Job job = addAndActivate("active", "{}", "move-token");
    assertThat(await(job.getState())).isEqualTo(JobState.ACTIVE);

    assertThat(await(job.moveToWait("move-token"))).isZero();
    assertThat(await(job.getState())).isEqualTo(JobState.WAITING);
  }

  @Test
  void moveToWaitingChildrenWithoutDependenciesIsRejected() {
    Job job = addAndActivate("parent", "{}", "children-token");

    assertThat(await(job.moveToWaitingChildren("children-token"))).isFalse();
    assertThat(await(job.getState())).isEqualTo(JobState.ACTIVE);
  }

  @Test
  void logsAndStacktraceArePersisted() {
    Job job = await(queue.add("logs", "{}"));

    assertThat(await(job.log("one"))).isEqualTo(1L);
    assertThat(await(job.log("two"))).isEqualTo(2L);
    assertThat(await(job.getLogs(0, -1))).containsExactly("one", "two");
    assertThat(await(job.getLogs(-2, -1))).containsExactly("one", "two");

    await(job.saveStacktrace("trace-line"));
    JobData raw = await(queue.getJob(job.getId()));
    assertThat(raw.stackTrace).isEqualTo("trace-line");
  }

  @Test
  void removeDeletesJobAndDeduplicationKey() {
    var opts =
        JobsOptions.builder()
            .deduplication(DeduplicationOptions.builder().id("job-dedup").build())
            .build();
    Job job = await(queue.add("dedup", "{}", opts));
    assertThat(job.getDeduplicationId()).isEqualTo("job-dedup");

    assertThat(await(job.removeDeduplicationKey())).isTrue();
    assertThat(await(job.removeDeduplicationKey())).isFalse();
    assertThat(await(job.remove())).isTrue();
    assertThat(await(queue.getJob(job.getId()))).isNull();
  }

  @Test
  void dependencyCountsAndChildrenHelpersStartEmpty() {
    Job job = await(queue.add("parent", "{}"));

    var counts = await(job.getDependencyCounts());
    assertThat(counts.processed()).isZero();
    assertThat(counts.unprocessed()).isZero();
    assertThat(counts.failed()).isZero();
    assertThat(counts.ignored()).isZero();

    assertThat(await(job.getChildrenValues())).isEmpty();
    assertThat(await(job.getIgnoredChildrenFailures())).isEmpty();
    await(job.removeUnprocessedChildren());
  }

  @Test
  void moveToDelayedUpdatesStateAndAttempts() {
    Job job = addAndActivate("delayed", "{}", "delay-token");

    await(job.moveToDelayed("delay-token", 60_000L, false, false, "waiting", null));

    assertThat(await(job.getState())).isEqualTo(JobState.DELAYED);
    JobData raw = await(queue.getJob(job.getId()));
    assertThat(raw.attemptsMade).isEqualTo(1);
    assertThat(raw.failedReason).isEqualTo("waiting");
  }

  @Test
  void completeAndFailExposeMoveToFinishedResult() {
    Job completed = addAndActivate("complete", "{}", "complete-token");
    var completedResult = await(completed.complete("\"ok\"", "complete-token"));
    assertThat(completedResult.finished).isTrue();
    assertThat(await(queue.getCompletedCount())).isEqualTo(1L);

    Job failed = addAndActivate("fail", "{}", "fail-token");
    var failedResult = await(failed.fail("nope", "trace", "fail-token"));
    assertThat(failedResult.finished).isTrue();
    JobData raw = await(queue.getJob(failed.getId()));
    assertThat(raw.failedReason).isEqualTo("nope");
    assertThat(raw.stackTrace).isEqualTo("trace");
  }

  @Test
  void addBulkJobsFromBackendHydratesMetadata() {
    var options =
        AddJobOptions.builder()
            .queueName(QUEUE_NAME)
            .name("bulk")
            .data("{}")
            .jobId("bulk-1")
            .build();
    List<String> ids = await(backend.addJobs(List.of(options)));
    assertThat(ids).containsExactly("bulk-1");

    Job job = await(Job.fromId(backend, QUEUE_NAME, "bulk-1"));
    assertThat(job).isNotNull();
    assertThat(job.getName()).isEqualTo("bulk");
  }
}
