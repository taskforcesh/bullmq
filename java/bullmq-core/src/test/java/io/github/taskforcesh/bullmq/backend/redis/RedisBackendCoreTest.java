package io.github.taskforcesh.bullmq.backend.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.GetJobsOptions;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.JobCounts;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.github.taskforcesh.bullmq.test.RedisTestBase;

/**
 * Integration tests for the M2 core {@link RedisBackend} operations against a real Redis 7.2
 * container: addJob routing, getJob/getJobs, getState, getJobCounts and getJobsByState.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisBackendCoreTest extends RedisTestBase {

  private static final String QUEUE_NAME = "m2-core-test";
  private static final String PREFIX = "bull";

  private RedisBackend backend;

  @BeforeAll
  void setup() {
    var connectionOptions =
        ConnectionOptions.builder()
            .host(getRedisHost())
            .port(getRedisPort())
            .timeout(Duration.ofSeconds(30))
            .build();

    var queueOptions =
        QueueBaseOptions.builder()
            .name(QUEUE_NAME)
            .prefix(PREFIX)
            .connection(connectionOptions)
            .build();

    IQueueBackend built =
        BackendBuilder.create(connectionOptions, queueOptions)
            .buildAndWaitReady(Duration.ofSeconds(30), Duration.ofSeconds(1));
    backend = (RedisBackend) built;
  }

  @BeforeEach
  void flush() {
    backend.getConnection().sync().flushall();
  }

  @AfterAll
  void teardown() {
    if (backend != null) {
      backend.close();
    }
  }

  private AddJobOptions standardJob(String name, String data) {
    return job(name, data, null, 0, 0);
  }

  private AddJobOptions job(String name, String data, String id, int priority, long delay) {
    return new AddJobOptions(
        name,
        data,
        null,
        id,
        0,
        priority,
        delay,
        1,
        null,
        false,
        null,
        null,
        0,
        0,
        0,
        null,
        null,
        null,
        0);
  }

  @Test
  void addsStandardJobAndReadsItBack() {
    var jobId = backend.addJob(standardJob("standard", "{\"value\":1}")).toCompletableFuture().join();

    assertThat(jobId).isNotBlank();

    JobData job = backend.getJob(jobId).toCompletableFuture().join();
    assertThat(job).isNotNull();
    assertThat(job.id).isEqualTo(jobId);
    assertThat(job.name).isEqualTo("standard");
    assertThat(job.data).isEqualTo("{\"value\":1}");

    // The job hash must live under the reference job key: <prefix>:<name>:<id>.
    var exists =
        backend.getConnection().sync().exists((PREFIX + ":" + QUEUE_NAME + ":" + jobId).getBytes());
    assertThat(exists).isEqualTo(1);
  }

  @Test
  void usesProvidedJobId() {
    var jobId =
        backend.addJob(job("custom-id", "{}", "fixed-id-123", 0, 0)).toCompletableFuture().join();

    assertThat(jobId).isEqualTo("fixed-id-123");
    assertThat(backend.getJob("fixed-id-123").toCompletableFuture().join().name)
        .isEqualTo("custom-id");
  }

  @Test
  void reportsWaitingStateAndCounts() {
    var jobId = backend.addJob(standardJob("waiting", "{}")).toCompletableFuture().join();

    assertThat(backend.getState(jobId).toCompletableFuture().join()).isEqualTo(JobState.WAITING);

    JobCounts counts = backend.getJobCounts().toCompletableFuture().join();
    assertThat(counts.waiting()).isEqualTo(1);
    assertThat(counts.active()).isZero();
    assertThat(counts.completed()).isZero();
    assertThat(counts.failed()).isZero();
    assertThat(counts.delayed()).isZero();
  }

  @Test
  void routesDelayedJobsToTheDelayedSet() {
    var jobId =
        backend.addJob(job("delayed", "{}", null, 0, 60_000L)).toCompletableFuture().join();

    assertThat(backend.getState(jobId).toCompletableFuture().join()).isEqualTo(JobState.DELAYED);

    JobCounts counts = backend.getJobCounts().toCompletableFuture().join();
    assertThat(counts.delayed()).isEqualTo(1);
    assertThat(counts.waiting()).isZero();
  }

  @Test
  void routesPrioritizedJobsToThePrioritizedSet() {
    var jobId = backend.addJob(job("priority", "{}", null, 5, 0)).toCompletableFuture().join();

    assertThat(backend.getState(jobId).toCompletableFuture().join()).isEqualTo(JobState.WAITING);

    JobData job = backend.getJob(jobId).toCompletableFuture().join();
    assertThat(job.priority).isEqualTo(5);
  }

  @Test
  void getsMultipleJobsById() {
    var first = backend.addJob(standardJob("first", "{\"n\":1}")).toCompletableFuture().join();
    var second = backend.addJob(standardJob("second", "{\"n\":2}")).toCompletableFuture().join();

    List<JobData> jobs = backend.getJobs(List.of(first, second)).toCompletableFuture().join();

    assertThat(jobs).hasSize(2);
    assertThat(jobs).extracting(j -> j.id).containsExactly(first, second);
    assertThat(jobs).extracting(j -> j.data).containsExactly("{\"n\":1}", "{\"n\":2}");
  }

  @Test
  void getsJobsByState() {
    var jobId = backend.addJob(standardJob("by-state", "{\"ok\":true}")).toCompletableFuture().join();

    List<JobData> jobs =
        backend
            .getJobsByState(new GetJobsOptions(new String[] {"waiting"}, 0, -1, false))
            .toCompletableFuture()
            .join();

    assertThat(jobs).hasSize(1);
    assertThat(jobs.get(0).id).isEqualTo(jobId);
    assertThat(jobs.get(0).name).isEqualTo("by-state");
    assertThat(jobs.get(0).data).isEqualTo("{\"ok\":true}");
  }

  @Test
  void fallsBackToEvalWhenScriptCacheIsFlushed() {
    var jobId = backend.addJob(standardJob("noscript", "{}")).toCompletableFuture().join();

    backend.getConnection().sync().scriptFlush();

    // The first call after the flush must transparently fall back to EVAL.
    assertThat(backend.getState(jobId).toCompletableFuture().join()).isEqualTo(JobState.WAITING);
    assertThat(backend.getJobCounts().toCompletableFuture().join().waiting()).isEqualTo(1);
  }
}
