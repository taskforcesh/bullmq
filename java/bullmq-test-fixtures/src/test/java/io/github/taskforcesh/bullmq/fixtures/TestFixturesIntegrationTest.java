package io.github.taskforcesh.bullmq.fixtures;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.EventEntry;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.github.taskforcesh.bullmq.test.RedisTestBase;

/** Integration test exercising the fluent fixtures against a real Redis backend. */
class TestFixturesIntegrationTest extends RedisTestBase {

  private static final String PREFIX = "bull";

  private RedisBackend createBackend(String queueName) {
    var connectionOptions =
        ConnectionOptions.builder()
            .host(getRedisHost())
            .port(getRedisPort())
            .timeout(Duration.ofSeconds(30))
            .build();
    var queueOptions =
        QueueBaseOptions.builder()
            .name(queueName)
            .prefix(PREFIX)
            .connection(connectionOptions)
            .build();
    return (RedisBackend)
        BackendBuilder.create(connectionOptions, queueOptions)
            .buildAndWaitReady(Duration.ofSeconds(30), Duration.ofMillis(100));
  }

  @Test
  void fixturesDriveQueueWorkerAndEvents() {
    String queueName = "fixture-it-" + Long.toHexString(System.nanoTime());
    RedisBackend backend = createBackend(queueName);
    TestQueue queue = TestQueue.create(backend, queueName, PREFIX);
    TestQueueEvents events = null;
    TestWorker worker = null;
    try {
      events = TestQueueEvents.on(queue).start();
      Job first = queue.add("fixture", "{\"n\":1}");
      Job second = queue.add("fixture", "{\"n\":2}");
      Job third = queue.add("fixture", "{\"n\":3}");
      assertThat(queue.getJob(first.getId())).isNotNull();
      assertThat(queue.getJobAsJob(second.getId()).getName()).isEqualTo("fixture");

      worker =
          TestWorker.on(queue, job -> CompletableFuture.completedFuture("ok"))
              .awaitProcessed(3, Duration.ofSeconds(20));
      queue.awaitCompleted(3, Duration.ofSeconds(20));

      assertThat(worker.processedCount()).isEqualTo(3);
      assertThat(worker.processedIds())
          .isEqualTo(Set.of(first.getId(), second.getId(), third.getId()));
      assertThat(queue.getCompletedCount()).isEqualTo(3L);
      assertThat(queue.getFailedCount()).isZero();
      assertThat(queue.count(JobState.COMPLETED)).isEqualTo(3L);
      assertThat(queue.awaitState(third.getId(), JobState.COMPLETED, Duration.ofSeconds(10)))
          .isEqualTo(JobState.COMPLETED);

      EventEntry completed =
          events.awaitContains("completed", first.getId(), Duration.ofSeconds(20));
      assertThat(completed.event).isEqualTo("completed");
      assertThat(completed.jobId).isEqualTo(first.getId());
      assertThat(events.awaitEvent("added", Duration.ofSeconds(20)).event).isEqualTo("added");
      TestQueueEvents runningEvents = events;
      assertThat(
              Await.awaitValue(
                  () -> runningEvents.events("completed"),
                  completedEvents -> completedEvents.size() == 3,
                  Duration.ofSeconds(20),
                  "three completed events"))
          .hasSize(3);
      assertThat(events.events()).isNotEmpty();
      assertThat(events.eventsForJob(second.getId()))
          .extracting(entry -> entry.event)
          .contains("added", "completed");

      List<AddJobOptions> batch = new ArrayList<>();
      batch.add(AddJobOptions.builder().name("bulk").data("{\"n\":4}").build());
      batch.add(AddJobOptions.builder().name("bulk").data("{\"n\":5}").build());
      List<String> bulkIds = queue.addBulk(batch);
      assertThat(bulkIds).hasSize(2);

      worker.awaitProcessed(5, Duration.ofSeconds(20));
      queue.awaitCompleted(5, Duration.ofSeconds(20));
      assertThat(worker.processedIds()).containsAll(bulkIds);
      assertThat(
              events.awaitContains(entry -> bulkIds.contains(entry.jobId), Duration.ofSeconds(20)))
          .isNotNull();
    } finally {
      if (worker != null) {
        worker.close();
        worker.close();
      }
      if (events != null) {
        events.close();
        events.close();
      }
      queue.obliterate();
      assertThat(queue.getCompletedCount()).isZero();
      queue.close();
      queue.close();
    }
  }
}
