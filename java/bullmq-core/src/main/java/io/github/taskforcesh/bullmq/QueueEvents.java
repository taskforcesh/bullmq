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
  private final AtomicReference<String> lastEventId;

  private final Map<String, List<Consumer<EventEntry>>> listeners = new ConcurrentHashMap<>();
  private final ScheduledExecutorService scheduler;
  private final ExecutorService eventExecutor;
  private volatile io.github.taskforcesh.bullmq.backend.redis.RedisConnection eventConnection;

  private ScheduledFuture<?> consumeFuture;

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
   * Starts listening for events. Begins consuming events from the Redis stream using XREAD BLOCK.
   */
  public void start() {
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
          @SuppressWarnings("unchecked")
          Map<Object, Object> body = (Map<Object, Object>) (Map<?, ?>) entry.getBody();
          java.util.function.Function<Object, String> S =
              o ->
                  o == null
                      ? ""
                      : (o instanceof byte[] b
                          ? new String(b, java.nio.charset.StandardCharsets.UTF_8)
                          : String.valueOf(o));
          java.util.function.Function<String, String> get =
              k -> {
                for (var e : body.entrySet()) {
                  if (k.equals(S.apply(e.getKey()))) return S.apply(e.getValue());
                }
                return "";
              };
          String eventType = get.apply("event");
          if (eventType.isEmpty()) eventType = "unknown";
          String jobId = get.apply("jobId");
          String jobName = get.apply("name");
          if (jobName.isEmpty()) jobName = null;
          String returnValue = get.apply("returnvalue");
          String failedReason = get.apply("failedReason");
          String data = get.apply("data");
          String prev = get.apply("prev");
          String delay = get.apply("delay");
          String attemptsMade = get.apply("attemptsMade");
          long timestamp = 0L;
          try {
            String ts = get.apply("ms");
            if (ts.isEmpty()) ts = get.apply("timestamp");
            if (!ts.isEmpty()) timestamp = Long.parseLong(ts);
          } catch (Exception ignored) {
          }
          int attempts = 0;
          try {
            if (!attemptsMade.isEmpty()) attempts = Integer.parseInt(attemptsMade);
          } catch (Exception ignored) {
          }
          long delayMs = 0L;
          try {
            if (!delay.isEmpty()) delayMs = Long.parseLong(delay);
          } catch (Exception ignored) {
          }

          var eventEntry =
              EventEntry.builder()
                  .id(entryId)
                  .event(eventType)
                  .jobId(jobId.isEmpty() ? null : jobId)
                  .jobName(jobName)
                  .returnValue(returnValue.isEmpty() ? null : returnValue)
                  .failedReason(failedReason.isEmpty() ? null : failedReason)
                  .prev(prev.isEmpty() ? null : prev)
                  .progress(data.isEmpty() ? null : data)
                  .attemptsMade(attempts)
                  .delay(delayMs)
                  .timestamp(timestamp)
                  .build();

          // Notify listeners asynchronously
          notifyListeners(eventType, eventEntry);
        }
      }
    } catch (Exception e) {
      // Log error but continue consuming
      if (!closing.get()) {
        try {
          Thread.sleep(1000);
        } catch (InterruptedException ignored) {
        }
      }
    }
  }

  private void notifyListeners(String eventType, EventEntry eventEntry) {
    List<Consumer<EventEntry>> eventListeners = listeners.get(eventType);
    List<Consumer<EventEntry>> allListeners = listeners.get("*");

    if (eventListeners != null) {
      for (var listener : eventListeners) {
        try {
          eventExecutor.submit(() -> listener.accept(eventEntry));
        } catch (Exception e) {
          // Ignore listener errors
        }
      }
    }

    if (allListeners != null) {
      for (var listener : allListeners) {
        try {
          eventExecutor.submit(() -> listener.accept(eventEntry));
        } catch (Exception e) {
          // Ignore listener errors
        }
      }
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
