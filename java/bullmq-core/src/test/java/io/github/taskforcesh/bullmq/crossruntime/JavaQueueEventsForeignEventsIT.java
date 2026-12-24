package io.github.taskforcesh.bullmq.crossruntime;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.EventEntry;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;

/** SA6-04: Java QueueEvents receives added/delayed/completed/failed events emitted by Node.js. */
class JavaQueueEventsForeignEventsIT extends CrossRuntimeTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  private RedisBackend backend;
  private Queue queue;
  private String queueName;
  private String prefix;

  @BeforeEach
  void setUp() {
    requireCrossRuntimePrerequisites();
    String id = uniqueId();
    queueName = "node-events-" + id;
    prefix = "cr" + id;
    backend = createBackend(queueName, prefix);
    queue = new Queue(backend, queueName, prefix);
  }

  @AfterEach
  void tearDown() {
    if (queue != null) {
      try {
        await(queue.obliterate());
      } catch (Exception ignored) {
        // Best effort cleanup of this test's unique queue.
      }
      try {
        queue.close();
      } catch (Exception ignored) {
        // Already closed.
      }
    } else if (backend != null) {
      backend.close();
    }
  }

  @Test
  void javaQueueEventsReceivesEventsGeneratedByNode() throws Exception {
    int normalCount = 2;
    int expectedCompleted = normalCount + 1;
    int expectedAdded = normalCount + 2;

    CountDownLatch added = new CountDownLatch(expectedAdded);
    CountDownLatch completed = new CountDownLatch(expectedCompleted);
    CountDownLatch failed = new CountDownLatch(1);
    CountDownLatch delayed = new CountDownLatch(1);
    List<EventEntry> seen = new CopyOnWriteArrayList<>();

    QueueEvents queueEvents =
        queue.createQueueEvents(QueueEventsOptions.builder().blockingTimeout(1000).build());
    queueEvents.on("added", entry -> added.countDown());
    queueEvents.on("completed", entry -> completed.countDown());
    queueEvents.on("failed", entry -> failed.countDown());
    queueEvents.on("delayed", entry -> delayed.countDown());
    queueEvents.on(seen::add);
    queueEvents.start();
    try {
      Map<String, String> env = baseEnv(queueName, prefix);
      env.put("COUNT", String.valueOf(normalCount));
      env.put("DELAY_MS", "300");
      env.put("JOB_NAME", "node-event-job");
      env.put("DELAYED_JOB_NAME", "node-delayed-job");
      env.put("FAIL_JOB_NAME", "node-fail-job");

      String output = runNode("events-node.js", env, Duration.ofSeconds(60));
      JsonNode summary = JSON.readTree(lastNonBlankLine(output));
      assertThat(summary.get("status").asText()).as("events output: %s", output).isEqualTo("done");
      assertThat(summary.get("completed").asInt()).isEqualTo(expectedCompleted);
      assertThat(summary.get("failed").asInt()).isEqualTo(1);

      List<String> normalIds = new ArrayList<>();
      summary.get("normalIds").forEach(node -> normalIds.add(node.asText()));
      String delayedId = summary.get("delayedId").asText();
      String failedId = summary.get("failedId").asText();
      assertThat(normalIds).hasSize(normalCount).doesNotHaveDuplicates();

      assertThat(added.await(20, TimeUnit.SECONDS))
          .as("added events; seen=%s", eventTypes(seen))
          .isTrue();
      assertThat(delayed.await(20, TimeUnit.SECONDS))
          .as("delayed events; seen=%s", eventTypes(seen))
          .isTrue();
      assertThat(completed.await(20, TimeUnit.SECONDS))
          .as("completed events; seen=%s", eventTypes(seen))
          .isTrue();
      assertThat(failed.await(20, TimeUnit.SECONDS))
          .as("failed events; seen=%s", eventTypes(seen))
          .isTrue();

      awaitCondition(
          () ->
              seen.stream().anyMatch(e -> "failed".equals(e.event) && failedId.equals(e.jobId))
                  && seen.stream()
                      .anyMatch(e -> "completed".equals(e.event) && delayedId.equals(e.jobId)),
          20_000,
          "catch-all listener to observe failed and delayed-completed events; seen="
              + eventTypes(seen));

      List<String> allJobIds = new ArrayList<>(normalIds);
      allJobIds.add(delayedId);
      allJobIds.add(failedId);

      assertThat(seen)
          .extracting(entry -> entry.event)
          .contains("added", "delayed", "completed", "failed");

      Set<String> addedIds =
          seen.stream()
              .filter(entry -> "added".equals(entry.event))
              .map(entry -> entry.jobId)
              .collect(Collectors.toSet());
      assertThat(addedIds).containsAll(allJobIds);

      for (String jobId : normalIds) {
        assertThat(seen)
            .anySatisfy(
                entry -> {
                  assertThat(entry.event).isEqualTo("completed");
                  assertThat(entry.jobId).isEqualTo(jobId);
                });
      }
      assertThat(seen)
          .anySatisfy(
              entry -> {
                assertThat(entry.event).isEqualTo("completed");
                assertThat(entry.jobId).isEqualTo(delayedId);
              });
      assertThat(seen)
          .anySatisfy(
              entry -> {
                assertThat(entry.event).isEqualTo("delayed");
                assertThat(entry.jobId).isEqualTo(delayedId);
              });
      assertThat(seen)
          .anySatisfy(
              entry -> {
                assertThat(entry.event).isEqualTo("failed");
                assertThat(entry.jobId).isEqualTo(failedId);
                assertThat(entry.failedReason).isEqualTo("node-event-failure");
              });
      assertThat(queueEvents.getLastEventId()).isNotBlank();
    } finally {
      await(queueEvents.close(Duration.ofSeconds(5)));
    }
  }

  private static Set<String> eventTypes(List<EventEntry> entries) {
    return entries.stream().map(entry -> entry.event).collect(Collectors.toSet());
  }
}
