package io.github.taskforcesh.bullmq.fixtures;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.model.EventEntry;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;

/**
 * Fluent wrapper around {@link QueueEvents} that records every received event and provides polling
 * helpers for integration tests.
 */
public final class TestQueueEvents implements AutoCloseable {

  private static final Duration DEFAULT_CLOSE_TIMEOUT = Duration.ofSeconds(15);

  private final QueueEvents queueEvents;
  private final List<EventEntry> recordedEvents = new CopyOnWriteArrayList<>();
  private final AtomicBoolean closed = new AtomicBoolean(false);

  private TestQueueEvents(QueueEvents queueEvents) {
    this.queueEvents = queueEvents;
    queueEvents.on(recordedEvents::add);
  }

  /**
   * Creates an event fixture with default options for a test queue fixture. Call {@link #start()}
   * to begin consuming.
   *
   * @param queue queue fixture to listen to
   * @return a new event fixture
   */
  public static TestQueueEvents on(TestQueue queue) {
    return on(Objects.requireNonNull(queue, "queue").queue());
  }

  /**
   * Creates an event fixture with default options. Call {@link #start()} to begin consuming.
   *
   * @param queue queue to listen to
   * @return a new event fixture
   */
  public static TestQueueEvents on(Queue queue) {
    return on(queue, QueueEventsOptions.builder().build());
  }

  /**
   * Creates an event fixture with explicit options. Call {@link #start()} to begin consuming.
   *
   * @param queue queue to listen to
   * @param options queue events options, may be {@code null} to use defaults
   * @return a new event fixture
   */
  public static TestQueueEvents on(Queue queue, QueueEventsOptions options) {
    Objects.requireNonNull(queue, "queue");
    QueueEventsOptions effective = options != null ? options : QueueEventsOptions.builder().build();
    return new TestQueueEvents(queue.createQueueEvents(effective));
  }

  /** Returns the wrapped queue events consumer. */
  public QueueEvents queueEvents() {
    return queueEvents;
  }

  /** Starts consuming events if not already running and returns this fixture. */
  public TestQueueEvents start() {
    if (!closed.get()) {
      queueEvents.start();
    }
    return this;
  }

  /**
   * Returns a snapshot of all recorded events in arrival order.
   *
   * @return all recorded events
   */
  public List<EventEntry> events() {
    return List.copyOf(recordedEvents);
  }

  /**
   * Returns a snapshot of recorded events of the given type.
   *
   * @param eventType event name such as {@code added}, {@code completed} or {@code failed}
   * @return recorded events matching the type
   */
  public List<EventEntry> events(String eventType) {
    return recordedEvents.stream().filter(entry -> Objects.equals(eventType, entry.event)).toList();
  }

  /**
   * Returns a snapshot of recorded events associated with the given job id.
   *
   * @param jobId job id
   * @return recorded events for the job
   */
  public List<EventEntry> eventsForJob(String jobId) {
    return recordedEvents.stream().filter(entry -> Objects.equals(jobId, entry.jobId)).toList();
  }

  /**
   * Polls until an event of the given type has been recorded.
   *
   * @param eventType event type
   * @param timeout maximum time to wait
   * @return the matching event
   */
  public EventEntry awaitEvent(String eventType, Duration timeout) {
    return awaitContains(entry -> Objects.equals(eventType, entry.event), timeout);
  }

  /**
   * Polls until an event of the given type has been recorded.
   *
   * @param eventType event type
   * @param timeoutMillis maximum time to wait in milliseconds
   * @return the matching event
   */
  public EventEntry awaitEvent(String eventType, long timeoutMillis) {
    return awaitEvent(eventType, Duration.ofMillis(timeoutMillis));
  }

  /**
   * Polls until an event of the given type for the given job has been recorded.
   *
   * @param eventType event type
   * @param jobId job id
   * @param timeout maximum time to wait
   * @return the matching event
   */
  public EventEntry awaitContains(String eventType, String jobId, Duration timeout) {
    return awaitContains(
        entry -> Objects.equals(eventType, entry.event) && Objects.equals(jobId, entry.jobId),
        timeout);
  }

  /**
   * Polls until an event of the given type for the given job has been recorded.
   *
   * @param eventType event type
   * @param jobId job id
   * @param timeoutMillis maximum time to wait in milliseconds
   * @return the matching event
   */
  public EventEntry awaitContains(String eventType, String jobId, long timeoutMillis) {
    return awaitContains(eventType, jobId, Duration.ofMillis(timeoutMillis));
  }

  /**
   * Polls until a recorded event satisfies the predicate.
   *
   * @param predicate event matcher
   * @param timeout maximum time to wait
   * @return the matching event
   */
  public EventEntry awaitContains(Predicate<EventEntry> predicate, Duration timeout) {
    Objects.requireNonNull(predicate, "predicate");
    Optional<EventEntry> match =
        Await.awaitValue(
            () -> recordedEvents.stream().filter(predicate).findFirst(),
            Optional::isPresent,
            timeout,
            "a matching queue event");
    return match.orElseThrow();
  }

  /**
   * Polls until a recorded event satisfies the predicate.
   *
   * @param predicate event matcher
   * @param timeoutMillis maximum time to wait in milliseconds
   * @return the matching event
   */
  public EventEntry awaitContains(Predicate<EventEntry> predicate, long timeoutMillis) {
    return awaitContains(predicate, Duration.ofMillis(timeoutMillis));
  }

  /** Closes the event consumer; safe to call multiple times. */
  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      Await.join(
          queueEvents.close(DEFAULT_CLOSE_TIMEOUT),
          DEFAULT_CLOSE_TIMEOUT.plusSeconds(5),
          "closing queue events");
    }
  }
}
