package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.model.EventEntry;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;

/** Unit tests for {@link QueueEvents} listeners, parsing, errors and shutdown paths. */
class QueueEventsUnitTest {

  private static Queue queue(List<String> calls) {
    IQueueBackend backend =
        (IQueueBackend)
            Proxy.newProxyInstance(
                IQueueBackend.class.getClassLoader(),
                new Class<?>[] {IQueueBackend.class},
                (proxy, method, args) -> {
                  calls.add(method.getName());
                  if (method.getReturnType() == void.class) return null;
                  if (method.getReturnType() == boolean.class) return false;
                  if (method.getReturnType() == long.class) return 0L;
                  if (method.getReturnType() == int.class) return 0;
                  if (method.getReturnType() == String.class) return "events-q";
                  return CompletableFuture.completedFuture(null);
                });
    return new Queue(backend, "events-q");
  }

  @Test
  void constructorGettersAndListenerRegistrationWork() {
    List<String> calls = new ArrayList<>();
    Queue q = queue(calls);
    QueueEvents events = new QueueEvents(q);
    assertThat(events.getQueue()).isSameAs(q);
    assertThat(events.getOptions().blockingTimeout).isEqualTo(10000L);
    assertThat(events.getLastEventId()).isEqualTo("0-0");
    assertThat(events.isRunning()).isFalse();
    assertThat(events.isClosing()).isFalse();

    QueueEventsOptions options =
        QueueEventsOptions.builder().lastEventId("5-0").blockingTimeout(50).build();
    QueueEvents custom = new QueueEvents(q, options);
    assertThat(custom.getLastEventId()).isEqualTo("5-0");
    assertThat(custom.getOptions()).isSameAs(options);

    AtomicInteger specific = new AtomicInteger();
    AtomicInteger all = new AtomicInteger();
    events
        .on("completed", entry -> specific.incrementAndGet())
        .on(entry -> all.incrementAndGet())
        .off("completed", entry -> {})
        .off("missing", entry -> {})
        .off("completed");
    assertThat(events.toString())
        .contains("QueueEvents{queue=events-q", "running=false", "listeners=");

    assertThat(specific.get()).isZero();
    assertThat(all.get()).isZero();
  }

  @Test
  void startAndCloseWithoutRedisBackendStopsCleanly() {
    List<String> calls = new ArrayList<>();
    QueueEvents events = new QueueEvents(queue(calls), QueueEventsOptions.builder().build());
    events.start();
    events.start(); // idempotent while already running
    assertThat(events.isRunning()).isTrue();
    assertThat(calls).contains("connectBlocking");

    events.close(Duration.ofMillis(100)).toCompletableFuture().join();
    assertThat(events.isRunning()).isFalse();
    assertThat(events.isClosing()).isTrue();

    // Closing an already stopped consumer is a no-op completed future.
    CompletionStage<Void> secondClose = events.close();
    assertThat(secondClose.toCompletableFuture().join()).isNull();
    assertThatThrownBy(events::start)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("closed");
  }

  @Test
  void closeWhenNeverStartedReturnsCompletedFuture() {
    QueueEvents events = new QueueEvents(queue(new ArrayList<>()));
    events.close().toCompletableFuture().join();
    assertThat(events.isRunning()).isFalse();
    assertThat(events.isClosing()).isFalse();

    // Closing before start is a no-op and leaves the consumer usable.
    events.start();
    assertThat(events.isRunning()).isTrue();
    events.close(Duration.ofMillis(100)).toCompletableFuture().join();
    assertThat(events.isRunning()).isFalse();
  }

  @Test
  void listenerFailuresAreReportedToErrorHandler() throws Exception {
    List<Throwable> errors = new CopyOnWriteArrayList<>();
    CountDownLatch reported = new CountDownLatch(1);
    QueueEvents events = new QueueEvents(queue(new ArrayList<>()));
    events.setErrorHandler(
        error -> {
          errors.add(error);
          reported.countDown();
        });
    events.on(
        "completed",
        entry -> {
          throw new IllegalStateException("listener-boom");
        });
    events.start();
    try {
      events.notifyListeners(
          "completed", EventEntry.builder().event("completed").jobId("j1").build());
      assertThat(reported.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(errors).hasSize(1);
      assertThat(errors.get(0))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("listener-boom");
    } finally {
      events.close(Duration.ofMillis(100)).toCompletableFuture().join();
      events.setErrorHandler(null);
    }
  }

  @Test
  void parseEventEntryDecodesEventSpecificFields() {
    EventEntry added =
        QueueEvents.parseEventEntry("1-0", Map.of("event", "added", "jobId", "j1", "name", "mail"));
    assertThat(added.id).isEqualTo("1-0");
    assertThat(added.event).isEqualTo("added");
    assertThat(added.jobId).isEqualTo("j1");
    assertThat(added.jobName).isEqualTo("mail");
    assertThat(added.jobData).isNull();
    assertThat(added.progress).isNull();

    EventEntry progress =
        QueueEvents.parseEventEntry(
            "2-0", Map.of("event", "progress", "jobId", "j1", "data", "{\"percent\":50}"));
    assertThat(progress.progress).isEqualTo("{\"percent\":50}");
    assertThat(progress.jobData).isNull();

    EventEntry completed =
        QueueEvents.parseEventEntry(
            "3-0",
            Map.of(
                "event", "completed", "jobId", "j1", "returnvalue", "\"done\"", "prev", "active"));
    assertThat(completed.returnValue).isEqualTo("\"done\"");
    assertThat(completed.prev).isEqualTo("active");
    assertThat(completed.progress).isNull();

    Map<Object, Object> failedFields = new LinkedHashMap<>();
    failedFields.put(
        "event".getBytes(StandardCharsets.UTF_8), "failed".getBytes(StandardCharsets.UTF_8));
    failedFields.put(
        "jobId".getBytes(StandardCharsets.UTF_8), "j1".getBytes(StandardCharsets.UTF_8));
    failedFields.put(
        "failedReason".getBytes(StandardCharsets.UTF_8), "boom".getBytes(StandardCharsets.UTF_8));
    failedFields.put(
        "stacktrace".getBytes(StandardCharsets.UTF_8), "trace".getBytes(StandardCharsets.UTF_8));
    failedFields.put(
        "prev".getBytes(StandardCharsets.UTF_8), "active".getBytes(StandardCharsets.UTF_8));
    EventEntry failed = QueueEvents.parseEventEntry("4-0", failedFields);
    assertThat(failed.event).isEqualTo("failed");
    assertThat(failed.failedReason).isEqualTo("boom");
    assertThat(failed.stackTrace).isEqualTo("trace");
    assertThat(failed.prev).isEqualTo("active");

    EventEntry delayed =
        QueueEvents.parseEventEntry(
            "5-0", Map.of("event", "delayed", "jobId", "j1", "delay", "1234"));
    assertThat(delayed.delay).isEqualTo(1234L);

    EventEntry retriesExhausted =
        QueueEvents.parseEventEntry(
            "6-0", Map.of("event", "retries-exhausted", "jobId", "j1", "attemptsMade", "3"));
    assertThat(retriesExhausted.attemptsMade).isEqualTo(3);

    EventEntry waiting =
        QueueEvents.parseEventEntry(
            "7-0", Map.of("event", "waiting", "jobId", "j1", "prev", "active"));
    assertThat(waiting.prev).isEqualTo("active");

    EventEntry rich =
        QueueEvents.parseEventEntry(
            "8-0",
            Map.of(
                "event",
                "active",
                "jobId",
                "j1",
                "jobData",
                "{\"a\":1}",
                "jobOpts",
                "{\"attempts\":2}",
                "next",
                "j2",
                "priority",
                "5",
                "timestamp",
                "999"));
    assertThat(rich.jobData).isEqualTo("{\"a\":1}");
    assertThat(rich.jobOpts).isEqualTo("{\"attempts\":2}");
    assertThat(rich.next).isEqualTo("j2");
    assertThat(rich.priority).isEqualTo(5);
    assertThat(rich.timestamp).isEqualTo(999L);

    EventEntry nonProgressData =
        QueueEvents.parseEventEntry(
            "9-0", Map.of("event", "added", "jobId", "j1", "data", "ignored"));
    assertThat(nonProgressData.progress).isNull();

    EventEntry cleaned =
        QueueEvents.parseEventEntry("10-0", Map.of("event", "cleaned", "count", "12"));
    assertThat(cleaned.count).isEqualTo(12L);
    assertThat(cleaned.jobId).isNull();

    EventEntry deduplicated =
        QueueEvents.parseEventEntry(
            "11-0",
            Map.of(
                "event",
                "deduplicated",
                "jobId",
                "j2",
                "deduplicationId",
                "dedup-1",
                "deduplicatedJobId",
                "j1"));
    assertThat(deduplicated.jobId).isEqualTo("j2");
    assertThat(deduplicated.deduplicationId).isEqualTo("dedup-1");
    assertThat(deduplicated.deduplicatedJobId).isEqualTo("j1");

    EventEntry unknown = QueueEvents.parseEventEntry("12-0", Map.of());
    assertThat(unknown.event).isEqualTo("unknown");
    assertThat(unknown.jobId).isNull();
    assertThat(unknown.attemptsMade).isZero();
    assertThat(unknown.delay).isZero();
    assertThat(unknown.count).isZero();
    assertThat(unknown.deduplicationId).isNull();
    assertThat(unknown.deduplicatedJobId).isNull();
  }
}
