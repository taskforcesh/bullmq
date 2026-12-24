package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;

/** Unit tests for {@link QueueEvents} listeners, getters and graceful shutdown paths. */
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
  }

  @Test
  void closeWhenNeverStartedReturnsCompletedFuture() {
    QueueEvents events = new QueueEvents(queue(new ArrayList<>()));
    events.close().toCompletableFuture().join();
    assertThat(events.isRunning()).isFalse();
  }
}
