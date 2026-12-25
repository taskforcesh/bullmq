package io.github.taskforcesh.bullmq;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.model.EventEntry;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;

/**
 * QueueEvents for consuming queue events (job added, completed, failed, etc.). Uses Redis streams
 * (XREAD BLOCK) for real-time event consumption.
 */
public final class QueueEvents {

  private final Queue queue;
  private final QueueEventsOptions options;
  private final IQueueBackend backend;

  private final AtomicBoolean running = new AtomicBoolean(false);
  private final AtomicBoolean closing = new AtomicBoolean(false);
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final AtomicReference<String> lastEventId;

  private final Map<String, List<Consumer<EventEntry>>> listeners = new ConcurrentHashMap<>();
  private final ScheduledExecutorService scheduler;
  private final ExecutorService eventExecutor;
  private volatile io.github.taskforcesh.bullmq.backend.redis.RedisConnection eventConnection;

  private ScheduledFuture<?> consumeFuture;
  private volatile Consumer<Throwable> errorHandler = Throwable::printStackTrace;

  /**
   * Creates a new QueueEvents consumer.
   *
   * @param queue Queue to listen to events from
   */
  public QueueEvents(Queue queue) {
    this(queue, QueueEventsOptions.builder().build());
  }

  /**
   * Creates a new QueueEvents consumer with options.
   *
   * @param queue Queue to listen to events from
   * @param options QueueEvents options
   */
  public QueueEvents(Queue queue, QueueEventsOptions options) {
    this.queue = queue;
    this.options = options;
    this.backend = queue.getBackend();
    String start =
        options.lastEventId != null && !options.lastEventId.isEmpty() ? options.lastEventId : "0-0";
    this.lastEventId = new AtomicReference<>(start);

    this.scheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "bullmq-queueevents-" + queue.getName());
              t.setDaemon(true);
              return t;
            });
    this.eventExecutor = createExecutor();
  }

  private static ExecutorService createExecutor() {
    if (isVirtualThreadsAvailable()) {
      try {
        return (ExecutorService)
            Executors.class.getMethod("newVirtualThreadPerTaskExecutor").invoke(null);
      } catch (Exception e) {
        // Fall through to fixed thread pool
      }
    }
    return Executors.newCachedThreadPool();
  }

  private static boolean isVirtualThreadsAvailable() {
    try {
      Class.forName("java.lang.Thread$Builder");
      return Thread.class.getMethod("startVirtualThread", Runnable.class) != null;
    } catch (Exception e) {
      return false;
    }
  }

  /**
   * Sets a handler for errors raised by event listeners or by the stream consumer.
   *
   * @param handler error handler, or {@code null} to restore the default stack-trace printer
   */
  public void setErrorHandler(Consumer<Throwable> handler) {
    this.errorHandler = handler != null ? handler : Throwable::printStackTrace;
  }

  /**
   * Starts listening for events. Begins consuming events from the Redis stream using XREAD BLOCK.
   *
   * <p>A consumer is single-use: once closed, its executors are terminated and a new instance must
   * be created instead of calling {@code start()} again.
   */
  public void start() {
    if (closed.get()) {
      throw new IllegalStateException("QueueEvents has been closed and cannot be restarted");
    }
    if (!running.compareAndSet(false, true)) {
      return; // Already running
    }
    closing.set(false);

    // Use a dedicated blocking connection so closing this consumer never
    // interrupts the queue's command connection or a worker's marker wait.
    if (backend instanceof io.github.taskforcesh.bullmq.backend.redis.RedisBackend redisBackend) {
      if (eventConnection == null || eventConnection.isClosed()) {
        eventConnection = redisBackend.getConnection().newDedicatedConnection("-events");
      }
    } else {
      queue.connectBlocking();
    }

    // Start event consumption loop
    consumeFuture =
        scheduler.scheduleWithFixedDelay(this::consumeEvents, 0, 100, TimeUnit.MILLISECONDS);
  }

  private void consumeEvents() {
    if (!running.get() || closing.get()) return;

    try {
      String eventsKey = queue.getKeys().getEventsKey();
      String lastId = lastEventId.get();

      // Use XREAD BLOCK with the configured blocking timeout
      io.github.taskforcesh.bullmq.backend.redis.RedisConnection connection = this.eventConnection;
      if (connection == null
          && backend
              instanceof io.github.taskforcesh.bullmq.backend.redis.RedisBackend redisBackend) {
        connection = redisBackend.getConnection();
      }
      if (connection == null) return;

      var sync = connection.blockingStreams();
      var streamOffset = io.lettuce.core.XReadArgs.StreamOffset.from(eventsKey.getBytes(), lastId);
      long blockMs = Math.max(1, options.blockingTimeout);
      var xreadArgs = io.lettuce.core.XReadArgs.Builder.block(blockMs);
      xreadArgs.count(100);

      // Block for up to blockingTimeout ms waiting for events
      // Results is List<StreamMessage<byte[], byte[]>>
      var results = sync.xread(xreadArgs, streamOffset);

      if (results != null) {
        for (var entry : results) {
          String entryId = entry.getId();
          lastEventId.set(entryId);

          // Parse event from stream entry
          Map<?, ?> body = entry.getBody();
          EventEntry eventEntry = parseEventEntry(entryId, body);

          // Notify listeners asynchronously
          notifyListeners(eventEntry.event, eventEntry);
        }
      }
    } catch (Exception e) {
      // Report the failure and continue consuming after a short backoff.
      if (!closing.get()) {
        reportError(e);
        try {
          Thread.sleep(1000);
        } catch (InterruptedException ignored) {
        }
      }
    }
  }

  /**
   * Decodes one Redis stream entry into an {@link EventEntry}. Stream events emitted by the Lua
   * scripts carry only the fields relevant to each event type; absent fields stay {@code null} or
   * zero.
   */
  static EventEntry parseEventEntry(String entryId, Map<?, ?> body) {
    java.util.function.Function<Object, String> asString =
        value ->
            value == null
                ? null
                : value instanceof byte[] bytes
                    ? new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
                    : String.valueOf(value);
    java.util.function.Function<String, String> field =
        key -> {
          if (body == null) {
            return null;
          }
          for (var entry : body.entrySet()) {
            if (key.equals(asString.apply(entry.getKey()))) {
              String value = asString.apply(entry.getValue());
              return value == null || value.isEmpty() ? null : value;
            }
          }
          return null;
        };
    java.util.function.Function<String[], String> firstField =
        keys -> {
          for (String key : keys) {
            String value = field.apply(key);
            if (value != null) {
              return value;
            }
          }
          return null;
        };

    String eventType = field.apply("event");
    if (eventType == null) {
      eventType = "unknown";
    }
    String progressData = "progress".equals(eventType) ? field.apply("data") : null;
    Object progress = progressData != null ? progressData : field.apply("progress");

    return EventEntry.builder()
        .id(entryId)
        .event(eventType)
        .jobId(field.apply("jobId"))
        .jobName(field.apply("name"))
        .jobData(field.apply("jobData"))
        .jobOpts(field.apply("jobOpts"))
        .returnValue(firstField.apply(new String[] {"returnvalue", "returnValue"}))
        .failedReason(field.apply("failedReason"))
        .stackTrace(firstField.apply(new String[] {"stacktrace", "stackTrace"}))
        .prev(field.apply("prev"))
        .next(field.apply("next"))
        .progress(progress)
        .attemptsMade(parseInt(field.apply("attemptsMade")))
        .delay(parseLong(field.apply("delay")))
        .priority(parseInt(field.apply("priority")))
        .timestamp(parseLong(firstField.apply(new String[] {"ms", "timestamp"})))
        .count(parseLong(field.apply("count")))
        .deduplicationId(field.apply("deduplicationId"))
        .deduplicatedJobId(field.apply("deduplicatedJobId"))
        .build();
  }

  private static int parseInt(String value) {
    if (value == null) {
      return 0;
    }
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }

  private static long parseLong(String value) {
    if (value == null) {
      return 0L;
    }
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException ignored) {
      return 0L;
    }
  }

  void notifyListeners(String eventType, EventEntry eventEntry) {
    dispatch(listeners.get(eventType), eventEntry);
    dispatch(listeners.get("*"), eventEntry);
  }

  private void dispatch(List<Consumer<EventEntry>> eventListeners, EventEntry eventEntry) {
    if (eventListeners == null) {
      return;
    }
    for (var listener : eventListeners) {
      try {
        eventExecutor.submit(
            () -> {
              try {
                listener.accept(eventEntry);
              } catch (Throwable t) {
                reportError(t);
              }
            });
      } catch (RejectedExecutionException e) {
        if (!closing.get()) {
          reportError(e);
        }
      }
    }
  }

  private void reportError(Throwable error) {
    if (error == null) {
      return;
    }
    try {
      errorHandler.accept(error);
    } catch (Throwable handlerFailure) {
      // Never let a failing error handler kill the consumer or hide the original failure.
      error.printStackTrace();
      handlerFailure.printStackTrace();
    }
  }

  /** Stops the event consumer gracefully. */
  public CompletionStage<Void> close() {
    return close(Duration.ofSeconds(10));
  }

  /**
   * Stops the event consumer gracefully with timeout.
   *
   * @param timeout Maximum time to wait for shutdown
   */
  public CompletionStage<Void> close(Duration timeout) {
    if (!running.compareAndSet(true, false)) {
      return CompletableFuture.completedFuture(null); // Already stopped
    }
    closed.set(true);
    closing.set(true);

    // Stop consumption
    if (consumeFuture != null) {
      consumeFuture.cancel(false);
    }

    // Tear down the dedicated blocking connection to abort any in-flight XREAD BLOCK immediately.
    var connection = eventConnection;
    eventConnection = null;
    if (connection != null) {
      try {
        connection.close();
      } catch (Exception ignored) {
        // Best effort: closing an already broken connection is harmless.
      }
    } else if (backend instanceof io.github.taskforcesh.bullmq.backend.redis.RedisBackend) {
      // Fallback connections are owned by the queue; interrupt the read without closing the queue.
      if (backend instanceof io.github.taskforcesh.bullmq.backend.redis.RedisBackend redisBackend) {
        redisBackend.getConnection().closeBlocking();
      }
    }

    // Shutdown executors
    return CompletableFuture.runAsync(
        () -> {
          try {
            scheduler.shutdown();
            if (!scheduler.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
              scheduler.shutdownNow();
            }

            eventExecutor.shutdown();
            if (!eventExecutor.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
              eventExecutor.shutdownNow();
            }
          } catch (InterruptedException e) {
            scheduler.shutdownNow();
            eventExecutor.shutdownNow();
            Thread.currentThread().interrupt();
          }
        });
  }

  /** Checks if the consumer is running. */
  public boolean isRunning() {
    return running.get();
  }

  /** Checks if the consumer is closing. */
  public boolean isClosing() {
    return closing.get();
  }

  /** Gets the queue this consumer listens to. */
  public Queue getQueue() {
    return queue;
  }

  /** Gets the QueueEvents options. */
  public QueueEventsOptions getOptions() {
    return options;
  }

  /** Gets the last consumed event ID. */
  public String getLastEventId() {
    return lastEventId.get();
  }

  /**
   * Registers a listener for a specific event type.
   *
   * @param eventType Event type (e.g., "added", "completed", "failed", "progress", "stalled",
   *     "waiting", "delayed")
   * @param listener Event listener
   * @return this for chaining
   */
  public QueueEvents on(String eventType, Consumer<EventEntry> listener) {
    listeners.computeIfAbsent(eventType, k -> new CopyOnWriteArrayList<>()).add(listener);
    return this;
  }

  /**
   * Registers a listener for all event types.
   *
   * @param listener Event listener
   * @return this for chaining
   */
  public QueueEvents on(Consumer<EventEntry> listener) {
    return on("*", listener);
  }

  /**
   * Removes a listener for a specific event type.
   *
   * @param eventType Event type
   * @param listener Event listener to remove
   * @return this for chaining
   */
  public QueueEvents off(String eventType, Consumer<EventEntry> listener) {
    List<Consumer<EventEntry>> list = listeners.get(eventType);
    if (list != null) {
      list.remove(listener);
    }
    return this;
  }

  /**
   * Removes all listeners for a specific event type.
   *
   * @param eventType Event type
   * @return this for chaining
   */
  public QueueEvents off(String eventType) {
    listeners.remove(eventType);
    return this;
  }

  @Override
  public String toString() {
    return String.format(
        "QueueEvents{queue=%s, running=%s, listeners=%d}",
        queue.getName(), running.get(), listeners.size());
  }
}
