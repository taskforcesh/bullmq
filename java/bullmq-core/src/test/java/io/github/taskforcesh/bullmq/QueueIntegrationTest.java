package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.MoveToActiveOptions;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.ParentOptions;

/** Integration tests for the M3 high-level {@link Queue} API against a real Redis. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class QueueIntegrationTest extends M3RedisTestSupport {

  private static final String QUEUE_NAME = "m3-queue-test";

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
  void addPersistsJobAndReturnsHydratedJob() {
    Job job = await(queue.add("email", "{\"to\":\"a@b.c\"}"));

    assertThat(job.getId()).isNotBlank();
    assertThat(job.getName()).isEqualTo("email");
    assertThat(job.getQueueName()).isEqualTo(QUEUE_NAME);
    assertThat(job.getDataString()).isEqualTo("{\"to\":\"a@b.c\"}");
    assertThat(job.getState().toCompletableFuture().join()).isEqualTo(JobState.WAITING);

    var stored = await(queue.getJob(job.getId()));
    assertThat(stored).isNotNull();
    assertThat(stored.name).isEqualTo("email");
    assertThat(stored.data).isEqualTo("{\"to\":\"a@b.c\"}");

    Job fetched = await(queue.getJobAsJob(job.getId()));
    assertThat(fetched).isNotNull();
    assertThat(fetched.getId()).isEqualTo(job.getId());
    assertThat(fetched.getName()).isEqualTo("email");
  }

  @Test
  void addAppliesOptions() {
    var opts =
        JobsOptions.builder()
            .attempts(4)
            .delay(60_000L)
            .priority(0)
            .removeOnComplete(true)
            .keepLogs(10)
            .jobId("custom-1")
            .build();
    Job job = await(queue.add("delayed", "{}", opts));

    assertThat(job.getId()).isEqualTo("custom-1");
    assertThat(await(job.getState())).isEqualTo(JobState.DELAYED);
    var stored = await(queue.getJob("custom-1"));
    assertThat(stored.attempts).isEqualTo(4);
    assertThat(stored.delay).isEqualTo(60_000L);
  }

  @Test
  void addRejectsInvalidJobIdsAndOptions() {
    var zero = JobsOptions.builder().jobId("0").build();
    assertThatThrownBy(() -> await(queue.add("a", "{}", zero)))
        .hasRootCauseInstanceOf(IllegalArgumentException.class)
        .hasRootCauseMessage("JobId cannot be '0' or start with '0:'");

    var zeroPrefixed = JobsOptions.builder().jobId("0:abc").build();
    assertThatThrownBy(() -> await(queue.add("a", "{}", zeroPrefixed)))
        .hasRootCauseMessage("JobId cannot be '0' or start with '0:'");

    var badColon = JobsOptions.builder().jobId("a:b").build();
    assertThatThrownBy(() -> await(queue.add("a", "{}", badColon)))
        .hasRootCauseMessage("Custom Id cannot contain :");

    var dedupAndParent =
        JobsOptions.builder()
            .deduplication(DeduplicationOptions.builder().id("d").build())
            .parent(ParentOptions.builder().id("p").queue(QUEUE_NAME).build())
            .build();
    assertThatThrownBy(() -> await(queue.add("a", "{}", dedupAndParent)))
        .hasRootCauseMessage("Deduplication and parent options cannot be used together");

    var conflictingFlags =
        JobsOptions.builder().failParentOnFailure(true).removeDependencyOnFailure(true).build();
    assertThatThrownBy(() -> await(queue.add("a", "{}", conflictingFlags)))
        .hasRootCauseMessage(
            "The following options cannot be used together: "
                + "removeDependencyOnFailure, failParentOnFailure");

    assertThat(await(queue.getWaitingCount())).isZero();
  }

  @Test
  void addBulkValidatesAllJobsBeforeInsertingAny() {
    var valid = AddJobOptions.builder().queueName(QUEUE_NAME).name("valid").data("{}").build();
    var invalid =
        AddJobOptions.builder()
            .queueName(QUEUE_NAME)
            .name("invalid")
            .data("{}")
            .jobId("0:bad")
            .build();

    assertThatThrownBy(() -> await(queue.addBulk(List.of(valid, invalid))))
        .hasRootCauseMessage("JobId cannot be '0' or start with '0:'");
    assertThat(await(queue.getWaitingCount())).isZero();

    var ids = await(queue.addBulk(List.of(valid)));
    assertThat(ids).hasSize(1);
    assertThat(await(queue.getWaitingCount())).isEqualTo(1L);
  }

  @Test
  void addBulkJobsCreatesHydratedJobsAndValidates() {
    var first = new Queue.BulkJob("one", "{\"n\":1}", JobsOptions.builder().attempts(2).build());
    var second = new Queue.BulkJob("two", "{\"n\":2}", null);

    List<Job> jobs = await(queue.addBulkJobs(List.of(first, second)));
    assertThat(jobs).hasSize(2);
    assertThat(jobs).extracting(Job::getName).containsExactly("one", "two");
    assertThat(jobs.get(0).attempts()).isEqualTo(2);
    assertThat(await(queue.getWaitingCount())).isEqualTo(2L);

    assertThat(await(queue.addBulkJobs(List.of()))).isEmpty();

    var invalid = new Queue.BulkJob("bad", "{}", JobsOptions.builder().jobId("0").build());
    assertThatThrownBy(() -> await(queue.addBulkJobs(List.of(invalid))))
        .hasRootCauseMessage("JobId cannot be '0' or start with '0:'");
  }

  @Test
  void pauseResumeAndCounts() {
    Job job = await(queue.add("work", "{}"));

    assertThat(await(queue.pause())).isTrue();
    assertThat(await(queue.isPaused())).isTrue();
    // Pausing only flags the queue; waiting jobs stay in the wait list.
    assertThat(await(queue.getWaitingCount())).isEqualTo(1L);
    assertThat(await(queue.getJobCounts()).waiting()).isEqualTo(1L);
    assertThat(await(queue.getJobCounts()).paused()).isZero();

    assertThat(await(queue.resume())).isTrue();
    assertThat(await(queue.isPaused())).isFalse();
    assertThat(await(queue.getState(job.getId()))).isEqualTo(JobState.WAITING);
    assertThat(await(queue.getWaitingCount())).isEqualTo(1L);
    assertThat(await(queue.getSize())).isEqualTo(1L);
  }

  @Test
  void promoteJobsMovesDelayedJobsToWait() {
    Job delayed = await(queue.add("later", "{}", JobsOptions.builder().delay(60_000L).build()));
    assertThat(await(queue.getState(delayed.getId()))).isEqualTo(JobState.DELAYED);
    assertThat(await(queue.getDelayedCount())).isEqualTo(1L);

    await(queue.promoteJobs());

    assertThat(await(queue.getState(delayed.getId()))).isEqualTo(JobState.WAITING);
    assertThat(await(queue.getDelayedCount())).isZero();
    assertThat(await(queue.getWaitingCount())).isEqualTo(1L);
  }

  @Test
  void retryJobsMovesFailedJobsBackToWait() {
    Job job = addAndActivate("fail", "{}", "token-1");
    await(job.fail("boom", null, "token-1"));
    assertThat(await(queue.getState(job.getId()))).isEqualTo(JobState.FAILED);
    assertThat(await(queue.getFailedCount())).isEqualTo(1L);

    await(queue.retryJobs());

    assertThat(await(queue.getState(job.getId()))).isEqualTo(JobState.WAITING);
    assertThat(await(queue.getFailedCount())).isZero();
  }

  @Test
  void cleanRemovesFinishedJobsOldEnough() {
    Job job = addAndActivate("complete", "{}", "token-2");
    await(job.complete("\"ok\"", "token-2"));
    assertThat(await(queue.getState(job.getId()))).isEqualTo(JobState.COMPLETED);

    long removed = await(queue.clean(0L, 0, "completed"));

    assertThat(removed).isEqualTo(1L);
    assertThat(await(queue.getCompletedCount())).isZero();
    assertThat(await(queue.getJob(job.getId()))).isNull();
  }

  @Test
  void cleanRejectsStateMismatchGraceAndLimit() {
    Job job = addAndActivate("complete", "{}", "token-3");
    await(job.complete("ok", "token-3"));

    // Grace period in the future keeps the job.
    assertThat(await(queue.clean(60_000L, 0, "completed"))).isZero();
    // Limit 0 means unlimited; clean removes it now.
    assertThat(await(queue.clean(0L, 1, "completed"))).isEqualTo(1L);
    assertThat(await(queue.getJob(job.getId()))).isNull();
  }

  @Test
  void drainRemovesWaitingAndDelayedDependingOnFlag() {
    Job waiting = await(queue.add("waiting", "{}"));
    Job delayed = await(queue.add("delayed", "{}", JobsOptions.builder().delay(60_000L).build()));

    await(queue.drain(false));

    assertThat(await(queue.getJob(waiting.getId()))).isNull();
    assertThat(await(queue.getJob(delayed.getId()))).isNotNull();

    await(queue.add("waiting-2", "{}"));
    await(queue.drain(true));

    assertThat(await(queue.getJob(delayed.getId()))).isNull();
    assertThat(await(queue.getWaitingCount())).isZero();
    assertThat(await(queue.getDelayedCount())).isZero();
  }

  @Test
  void removeDeletesJobAndReportsWhetherItExisted() {
    Job job = await(queue.add("remove-me", "{}"));

    assertThat(await(queue.remove(job.getId()))).isTrue();
    assertThat(await(queue.getJob(job.getId()))).isNull();
  }

  @Test
  void obliterateClearsQueueData() {
    await(queue.add("one", "{}"));
    await(queue.add("two", "{}", JobsOptions.builder().delay(60_000L).build()));

    await(queue.obliterate());

    assertThat(await(queue.getWaitingCount())).isZero();
    assertThat(await(queue.getDelayedCount())).isZero();
    assertThat(await(queue.isPaused())).isFalse();
  }

  @Test
  void logsAndDeduplicationKeysWorkThroughQueue() {
    Job job = await(queue.add("loggy", "{}"));
    await(queue.addLog(job.getId(), "line-1"));
    await(queue.addLog(job.getId(), "line-2"));
    assertThat(await(queue.getLogs(job.getId(), 0, -1))).containsExactly("line-1", "line-2");
    assertThat(await(queue.keepLogs(job.getId(), 1))).isEqualTo(1L);
    assertThat(await(queue.getLogs(job.getId(), 0, -1))).containsExactly("line-2");

    var dedupOpts =
        JobsOptions.builder()
            .deduplication(DeduplicationOptions.builder().id("dedup-1").build())
            .build();
    Job first = await(queue.add("dedup", "{}", dedupOpts));
    Job second = await(queue.add("dedup", "{}", dedupOpts));

    assertThat(second.getId()).isEqualTo(first.getId());
    assertThat(first.getDeduplicationId()).isEqualTo("dedup-1");
    assertThat(await(queue.removeDeduplicationKey("dedup-1"))).isTrue();
  }
}
