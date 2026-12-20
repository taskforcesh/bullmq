package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.github.taskforcesh.bullmq.backend.UpsertJobSchedulerOptions;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.model.QueueKeys;
import io.github.taskforcesh.bullmq.model.SchedulerData;
import io.github.taskforcesh.bullmq.model.SchedulerResult;
import io.github.taskforcesh.bullmq.opts.RepeatOptions;

/** Integration tests for the M3 {@link JobScheduler} API against a real Redis. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JobSchedulerIntegrationTest extends M3RedisTestSupport {

  private static final String QUEUE_NAME = "m3-scheduler-test";

  private RedisBackend backend;
  private Queue queue;
  private JobScheduler scheduler;

  @BeforeAll
  void setup() {
    backend = createBackend(QUEUE_NAME);
    queue = new Queue(backend, QUEUE_NAME, PREFIX);
    scheduler = new JobScheduler(backend, QUEUE_NAME, PREFIX);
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

  private static Map<String, String> toMap(List<String> raw) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i + 1 < raw.size(); i += 2) {
      map.put(raw.get(i), raw.get(i + 1));
    }
    return map;
  }

  private static long nextFromId(String jobId) {
    return Long.parseLong(jobId.substring(jobId.lastIndexOf(':') + 1));
  }

  private static String generatedCronId(String name, String cron) {
    return (name + ":cron:" + cron).replaceAll("[^a-zA-Z0-9_:.-]", "_");
  }

  @Test
  void repeatableSchedulerLifecyclePersistsMetadataAndFirstIteration() {
    RepeatOptions repeat = RepeatOptions.builder().limit(3).tz("UTC").build();
    SchedulerResult result =
        await(scheduler.addRepeatableJob("email", "{\"n\":1}", 60_000L, repeat));

    String schedulerId = "email:every:60000";
    assertThat(result.jobId).startsWith("repeat:" + schedulerId + ":");
    assertThat(result.delay).isGreaterThanOrEqualTo(0L);
    assertThat(await(scheduler.getSchedulersCount())).isEqualTo(1L);
    assertThat(await(backend.isJobScheduler(schedulerId))).isTrue();

    SchedulerData data = await(scheduler.getJobScheduler(schedulerId));
    assertThat(data).isNotNull();
    Map<String, String> fields = toMap(data.raw);
    assertThat(fields).containsEntry("name", "email");
    assertThat(fields).containsEntry("every", "60000");
    assertThat(fields).containsEntry("limit", "3");
    assertThat(fields).containsEntry("tz", "UTC");
    assertThat(fields).containsEntry("data", "{\"n\":1}");
    assertThat(fields).containsEntry("ic", "1");
    assertThat(fields).doesNotContainKeys("pattern", "prevMillis", "count");
    assertThat(data.next).isEqualTo(nextFromId(result.jobId));

    JobData job = await(queue.getJob(result.jobId));
    assertThat(job).isNotNull();
    assertThat(job.name).isEqualTo("email");
    assertThat(job.data).isEqualTo("{\"n\":1}");
    assertThat(job.repeatJobKey).isEqualTo(schedulerId);
    assertThat(job.opts).contains("repeatJobKey");
    assertThat(await(queue.getState(result.jobId))).isEqualTo(JobState.WAITING);

    List<SchedulerData> page = await(scheduler.getJobSchedulers(0, -1));
    assertThat(page).hasSize(1);
    assertThat(toMap(page.get(0).raw)).containsEntry("name", "email");
    assertThat(page.get(0).next).isEqualTo(data.next);

    assertThat(await(scheduler.removeJobScheduler(schedulerId))).isTrue();
    assertThat(await(scheduler.removeJobScheduler(schedulerId))).isFalse();
    assertThat(await(scheduler.getJobScheduler(schedulerId))).isNull();
    assertThat(await(scheduler.getSchedulersCount())).isZero();
    assertThat(await(backend.isJobScheduler(schedulerId))).isFalse();
  }

  @Test
  void cronSchedulerStoresPatternAndEnqueuesDelayedIteration() {
    SchedulerResult result =
        await(
            scheduler.addCronJob(
                "daily",
                "{\"ok\":true}",
                "0 0 * * *",
                RepeatOptions.builder().limit(5).tz("UTC").build()));

    String schedulerId = generatedCronId("daily", "0 0 * * *");
    assertThat(result.jobId).startsWith("repeat:" + schedulerId + ":");
    assertThat(result.delay).isGreaterThan(0L);

    SchedulerData data = await(scheduler.getJobScheduler(schedulerId));
    assertThat(data).isNotNull();
    Map<String, String> fields = toMap(data.raw);
    assertThat(fields).containsEntry("name", "daily");
    assertThat(fields).containsEntry("pattern", "0 0 * * *");
    assertThat(fields).containsEntry("limit", "5");
    assertThat(fields).containsEntry("tz", "UTC");
    assertThat(fields).doesNotContainKey("cron");
    assertThat(data.next).isEqualTo(nextFromId(result.jobId));
    assertThat(data.next).isGreaterThan(System.currentTimeMillis());

    assertThat(await(queue.getState(result.jobId))).isEqualTo(JobState.DELAYED);
    QueueKeys keys = backend.getKeys();
    assertThat(
            backend
                .getConnection()
                .zsets()
                .zscore(keys.getDelayedKey().getBytes(), result.jobId.getBytes()))
        .isNotNull();

    assertThat(await(scheduler.removeJobScheduler(schedulerId))).isTrue();
    assertThat(await(queue.getJob(result.jobId))).isNull();
    assertThat(
            backend
                .getConnection()
                .zsets()
                .zscore(keys.getDelayedKey().getBytes(), result.jobId.getBytes()))
        .isNull();
  }

  @Test
  void upsertingSameSchedulerReplacesPreviousIteration() {
    String schedulerId = generatedCronId("hourly", "0 * * * *");
    SchedulerResult first = await(scheduler.addCronJob("hourly", "{}", "0 * * * *", null));
    Map<String, String> before = toMap(await(scheduler.getJobScheduler(schedulerId)).raw);
    assertThat(before).containsEntry("pattern", "0 * * * *");

    SchedulerResult second = await(scheduler.addCronJob("hourly", "{\"v\":2}", "0 * * * *", null));
    assertThat(await(scheduler.getSchedulersCount())).isEqualTo(1L);

    SchedulerData current = await(scheduler.getJobScheduler(schedulerId));
    Map<String, String> fields = toMap(current.raw);
    assertThat(fields).containsEntry("pattern", "0 * * * *");
    assertThat(fields).containsEntry("data", "{\"v\":2}");
    assertThat(await(queue.getJob(second.jobId))).isNotNull();
    assertThat(first.jobId).startsWith("repeat:" + schedulerId + ":");

    // Upserting under the same scheduler id removes its previous delayed job.
    UpsertJobSchedulerOptions update =
        new UpsertJobSchedulerOptions(
            schedulerId,
            "hourly",
            "{\"v\":3}",
            null,
            RepeatOptions.builder().cron("0 * * * *").tz("UTC").build().toJson(),
            System.currentTimeMillis() + 3_600_000L,
            0,
            0);
    SchedulerResult third = await(scheduler.upsertJobScheduler(update));
    assertThat(await(scheduler.getSchedulersCount())).isEqualTo(1L);
    Map<String, String> updated = toMap(await(scheduler.getJobScheduler(schedulerId)).raw);
    assertThat(updated).containsEntry("data", "{\"v\":3}");
    assertThat(updated).containsEntry("tz", "UTC");
    assertThat(await(queue.getJob(third.jobId))).isNotNull();
  }

  @Test
  void addDelayedJobCreatesLimitOneScheduler() {
    SchedulerResult result = await(scheduler.addDelayedJob("later", "{\"d\":1}", 60_000L, null));
    String schedulerId = "later:every:60000";
    assertThat(result.jobId).startsWith("repeat:" + schedulerId + ":");
    SchedulerData data = await(scheduler.getJobScheduler(schedulerId));
    assertThat(data).isNotNull();
    assertThat(toMap(data.raw)).containsEntry("limit", "1");
    assertThat(await(queue.getJob(result.jobId))).isNotNull();
  }

  @Test
  void workerAdvancesSchedulerToNextIteration() throws Exception {
    SchedulerResult first =
        await(
            scheduler.addRepeatableJob(
                "tick",
                "{\"tick\":1}",
                60_000L,
                RepeatOptions.builder().immediately(true).build()));
    String schedulerId = "tick:every:60000";
    long firstNext = nextFromId(first.jobId);
    assertThat(await(queue.getState(first.jobId))).isEqualTo(JobState.WAITING);

    Worker worker = Worker.create(queue, ignored -> CompletableFuture.completedFuture("\"done\""));
    worker.start();
    try {
      long deadline = System.currentTimeMillis() + 10_000;
      SchedulerData current = null;
      while (System.currentTimeMillis() < deadline) {
        JobData done = await(queue.getJob(first.jobId));
        if (done != null && done.finishedOn > 0) {
          current = await(scheduler.getJobScheduler(schedulerId));
          if (current != null && current.next != null && current.next > firstNext) {
            break;
          }
        }
        Thread.sleep(50);
      }
      assertThat(current).isNotNull();
      assertThat(current.next).isGreaterThan(firstNext);
      Map<String, String> fields = toMap(current.raw);
      assertThat(fields).containsEntry("ic", "2");
      String nextJobId = "repeat:" + schedulerId + ":" + current.next;
      assertThat(await(queue.getJob(nextJobId))).isNotNull();
      assertThat(await(queue.getState(nextJobId))).isEqualTo(JobState.DELAYED);
    } finally {
      await(worker.close());
    }
  }

  @Test
  void invalidSchedulerRequestsFailBeforeWriting() {
    assertThatThrownBy(() -> await(scheduler.addRepeatableJob("x", "{}", 0, null)))
        .hasRootCauseMessage("intervalMs must be positive");
    assertThatThrownBy(
            () ->
                await(
                    scheduler.addRepeatableJob(
                        "x",
                        "{}",
                        1000,
                        RepeatOptions.builder()
                            .endDate(System.currentTimeMillis() - 60_000)
                            .build())))
        .hasRootCauseMessage("endDate is in the past");
    assertThatThrownBy(
            () ->
                await(
                    scheduler.addCronJob(
                        "x", "{}", "0 0 * * *", RepeatOptions.builder().limit(0).build())))
        .hasRootCauseMessage("limit must be positive");
    assertThatThrownBy(
            () ->
                await(
                    scheduler.addCronJob(
                        "x",
                        "{}",
                        "0 0 * * *",
                        RepeatOptions.builder()
                            .endDate(System.currentTimeMillis() + 1000L)
                            .build())))
        .hasRootCauseMessage("No cron occurrence before endDate: 0 0 * * *");
    assertThat(await(scheduler.getSchedulersCount())).isZero();
  }
}
