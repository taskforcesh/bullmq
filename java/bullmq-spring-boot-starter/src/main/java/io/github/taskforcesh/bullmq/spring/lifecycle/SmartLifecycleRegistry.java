package io.github.taskforcesh.bullmq.spring.lifecycle;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;

import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.spring.BullMQProperties;
import io.github.taskforcesh.bullmq.spring.CancellationToken;
import io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.BullMQMetricsBinder;

/**
 * Spring {@link SmartLifecycle} managing BullMQ queues, event consumers and workers. Starts late
 * and stops early so that workers drain while the rest of the application context is still alive.
 */
public class SmartLifecycleRegistry implements SmartLifecycle {

  private static final Logger log = LoggerFactory.getLogger(SmartLifecycleRegistry.class);

  // The registry enforces the configured shutdown deadline itself. Passing a long timeout to the
  // core worker keeps it draining until the registry either sees all jobs finished or escalates to
  // a forced close, instead of the worker stopping its executors on its own deadline.
  private static final Duration WORKER_DRAIN_TIMEOUT = Duration.ofDays(365);

  private final Map<String, Queue> queues;
  private final Map<String, QueueEvents> queueEvents;
  private final Map<String, IQueueBackend> backends;
  private final BullMQProperties properties;
  private final ObjectProvider<BullMQMetricsBinder> metricsProvider;
  private final Map<String, WorkerEntry> workers = new ConcurrentHashMap<>();
  private final List<EventConsumerEntry> extraEventConsumers = new CopyOnWriteArrayList<>();
  private final Set<String> metricsAttached = ConcurrentHashMap.newKeySet();
  private volatile boolean running = false;

  public SmartLifecycleRegistry(
      Map<String, Queue> queues,
      Map<String, QueueEvents> queueEvents,
      Map<String, IQueueBackend> backends,
      BullMQProperties properties,
      ObjectProvider<BullMQMetricsBinder> metricsProvider) {
    this.queues = new LinkedHashMap<>(queues);
    this.queueEvents = new LinkedHashMap<>(queueEvents);
    this.backends = new LinkedHashMap<>(backends);
    this.properties = properties;
    this.metricsProvider = metricsProvider;
  }

  /**
   * Returns the managed queues keyed by queue name.
   *
   * @return queue map
   */
  public Map<String, Queue> getQueues() {
    return queues;
  }

  /**
   * Returns the managed queue event consumers keyed by queue name.
   *
   * @return queue events map
   */
  public Map<String, QueueEvents> getQueueEvents() {
    return queueEvents;
  }

  /**
   * Returns a managed queue by name, or {@code null}.
   *
   * @param queueName queue name
   * @return queue or null
   */
  public Queue getQueue(String queueName) {
    return queues.get(queueName);
  }

  /**
   * Returns the queue event consumer by name, or {@code null}.
   *
   * @param queueName queue name
   * @return queue events or null
   */
  public QueueEvents getQueueEvents(String queueName) {
    return queueEvents.get(queueName);
  }

  /**
   * Registers a dynamically created queue and backend so it is closed with the context.
   *
   * @param queueName queue name
   * @param queue queue instance
   * @param backend backend owned by the queue
   */
  public synchronized void registerQueue(String queueName, Queue queue, IQueueBackend backend) {
    queues.put(queueName, queue);
    if (backend != null) {
      backends.put(queueName, backend);
    }
    if (running) {
      try {
        queue.connect();
      } catch (Exception e) {
        log.warn("Failed to connect dynamically registered queue {}", queueName, e);
      }
      bindQueueMetrics(queueName, queue);
    }
  }

  /**
   * Registers a dynamically created queue events consumer.
   *
   * @param queueName queue name
   * @param events queue events consumer
   */
  public synchronized void registerQueueEvents(String queueName, QueueEvents events) {
    queueEvents.put(queueName, events);
    if (running) {
      attachMetricsListeners(queueName, events);
      if (eventsAutorun() && !events.isRunning()) {
        events.start();
      }
    }
  }

  /**
   * Registers an additional queue events consumer (for example one started from the beginning of
   * the event stream) so that it is started and closed with the context.
   *
   * @param queueName queue name
   * @param events queue events consumer
   */
  public synchronized void registerExtraQueueEvents(String queueName, QueueEvents events) {
    extraEventConsumers.add(new EventConsumerEntry(queueName, events));
    if (running && eventsAutorun() && !events.isRunning()) {
      events.start();
    }
  }

  /**
   * Registers a worker so it is started and stopped with the context.
   *
   * @param workerId worker identifier
   * @param queueName queue name
   * @param worker worker instance
   * @param token cooperative cancellation token
   */
  public synchronized void registerWorker(
      String workerId, String queueName, Worker worker, CancellationToken token) {
    workers.put(workerId, new WorkerEntry(queueName, worker, token));
    bindWorkerMetrics(workerId, queueName, worker);
    if (running && workerAutorun() && !worker.isRunning()) {
      worker.start();
    }
  }

  /**
   * Returns the number of registered workers.
   *
   * @return worker count
   */
  public int getWorkerCount() {
    return workers.size();
  }

  /**
   * Returns the registered workers keyed by worker identifier.
   *
   * @return worker map
   */
  public Map<String, Worker> getWorkers() {
    Map<String, Worker> result = new LinkedHashMap<>();
    workers.forEach((id, entry) -> result.put(id, entry.worker()));
    return result;
  }

  /**
   * Returns the cooperative cancellation token registered for a worker.
   *
   * @param workerId worker identifier
   * @return cancellation token, or {@code null}
   */
  public CancellationToken getCancellationToken(String workerId) {
    WorkerEntry entry = workers.get(workerId);
    return entry != null ? entry.token() : null;
  }

  @Override
  public synchronized void start() {
    if (running) {
      return;
    }
    for (Map.Entry<String, Queue> entry : queues.entrySet()) {
      try {
        entry.getValue().connect();
        entry.getValue().connectBlocking();
      } catch (Exception e) {
        log.warn("Failed to connect queue {}", entry.getKey(), e);
      }
      bindQueueMetrics(entry.getKey(), entry.getValue());
    }
    for (Map.Entry<String, QueueEvents> entry : queueEvents.entrySet()) {
      attachMetricsListeners(entry.getKey(), entry.getValue());
      if (eventsAutorun() && !entry.getValue().isRunning()) {
        entry.getValue().start();
      }
    }
    for (EventConsumerEntry entry : extraEventConsumers) {
      if (eventsAutorun() && !entry.events().isRunning()) {
        entry.events().start();
      }
    }
    for (Map.Entry<String, WorkerEntry> entry : workers.entrySet()) {
      WorkerEntry workerEntry = entry.getValue();
      bindWorkerMetrics(entry.getKey(), workerEntry.queueName(), workerEntry.worker());
      if (workerAutorun() && !workerEntry.worker().isRunning()) {
        workerEntry.worker().start();
      }
    }
    running = true;
  }

  @Override
  public synchronized void stop() {
    if (!running) {
      return;
    }
    running = false;

    Duration timeout = shutdownTimeout();
    boolean forceOnTimeout = forceOnTimeout();
    long timeoutMs = Math.max(1, timeout.toMillis());
    long deadline = System.currentTimeMillis() + timeoutMs;

    List<WorkerEntry> activeWorkers = new ArrayList<>();
    List<CompletableFuture<Void>> workerCloses = new ArrayList<>();
    for (Map.Entry<String, WorkerEntry> entry : workers.entrySet()) {
      WorkerEntry workerEntry = entry.getValue();
      boolean wasRunning = workerEntry.worker().isRunning();
      if (wasRunning) {
        activeWorkers.add(workerEntry);
      }
      try {
        CompletionStage<Void> stage = workerEntry.worker().close(WORKER_DRAIN_TIMEOUT, false);
        if (stage != null) {
          workerCloses.add(stage.toCompletableFuture());
        }
      } catch (Exception e) {
        log.warn("Failed to close BullMQ worker for queue {}", workerEntry.queueName(), e);
      }
    }

    boolean drained = awaitAll(workerCloses, deadline);
    if (!drained) {
      for (WorkerEntry entry : activeWorkers) {
        entry.token().cancel();
      }
      if (forceOnTimeout) {
        log.warn(
            "BullMQ graceful shutdown timed out after {} ms; forcing shutdown of {} worker(s)",
            timeout.toMillis(),
            activeWorkers.size());
        for (WorkerEntry entry : activeWorkers) {
          try {
            entry.worker().close(Duration.ZERO, true);
          } catch (Exception e) {
            log.warn("Failed to force close BullMQ worker for queue {}", entry.queueName(), e);
          }
        }
      } else {
        awaitAllUnbounded(workerCloses);
      }
    }

    closeEventConsumers(deadline);
    for (Map.Entry<String, Queue> entry : queues.entrySet()) {
      try {
        entry.getValue().close();
      } catch (Exception e) {
        log.warn("Failed to close queue {}", entry.getKey(), e);
      }
    }
    for (Map.Entry<String, IQueueBackend> entry : backends.entrySet()) {
      try {
        entry.getValue().close();
      } catch (Exception e) {
        log.warn("Failed to close backend for queue {}", entry.getKey(), e);
      }
    }
  }

  private void closeEventConsumers(long deadline) {
    for (Map.Entry<String, QueueEvents> entry : queueEvents.entrySet()) {
      closeEventConsumer(entry.getKey(), entry.getValue(), deadline);
    }
    for (EventConsumerEntry entry : extraEventConsumers) {
      closeEventConsumer(entry.queueName(), entry.events(), deadline);
    }
  }

  private void closeEventConsumer(String queueName, QueueEvents events, long deadline) {
    if (!events.isRunning()) {
      return;
    }
    try {
      long remaining = Math.max(1, deadline - System.currentTimeMillis());
      CompletionStage<Void> stage = events.close(Duration.ofMillis(remaining));
      if (stage != null) {
        stage.toCompletableFuture().get(remaining, TimeUnit.MILLISECONDS);
      }
    } catch (Exception e) {
      log.warn("Failed to close QueueEvents for queue {}", queueName, e);
    }
  }

  private boolean awaitAll(List<CompletableFuture<Void>> futures, long deadline) {
    if (futures.isEmpty()) {
      return true;
    }
    long remaining = Math.max(1, deadline - System.currentTimeMillis());
    try {
      CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
          .get(remaining, TimeUnit.MILLISECONDS);
      return true;
    } catch (TimeoutException e) {
      return false;
    } catch (Exception e) {
      log.warn("Error while waiting for BullMQ workers to drain", e);
      return false;
    }
  }

  private void awaitAllUnbounded(List<CompletableFuture<Void>> futures) {
    if (futures.isEmpty()) {
      return;
    }
    try {
      CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
    } catch (Exception e) {
      log.warn("Error while waiting for BullMQ workers to finish", e);
    }
  }

  @Override
  public void stop(Runnable callback) {
    try {
      stop();
    } finally {
      callback.run();
    }
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  @Override
  public int getPhase() {
    return Integer.MAX_VALUE;
  }

  private void bindQueueMetrics(String queueName, Queue queue) {
    BullMQMetricsBinder metrics = metricsProvider.getIfAvailable();
    if (metrics != null) {
      metrics.bindQueue(queueName, queue);
    }
  }

  private void bindWorkerMetrics(String workerId, String queueName, Worker worker) {
    BullMQMetricsBinder metrics = metricsProvider.getIfAvailable();
    if (metrics != null) {
      metrics.bindWorker(workerId, queueName, worker);
    }
  }

  private void attachMetricsListeners(String queueName, QueueEvents events) {
    BullMQMetricsBinder metrics = metricsProvider.getIfAvailable();
    if (metrics == null || !metricsAttached.add(queueName)) {
      return;
    }
    events.on("added", event -> metrics.recordEnqueued(queueName));
    events.on("completed", event -> metrics.recordCompleted(queueName));
    events.on("failed", event -> metrics.recordFailed(queueName));
  }

  private boolean workerAutorun() {
    return properties.getWorker() == null || properties.getWorker().isAutorun();
  }

  private boolean eventsAutorun() {
    return properties.getEvents() == null || properties.getEvents().isAutorun();
  }

  private Duration shutdownTimeout() {
    if (properties.getLifecycle() == null
        || properties.getLifecycle().getShutdownTimeout() == null) {
      return Duration.ofSeconds(30);
    }
    return properties.getLifecycle().getShutdownTimeout();
  }

  private boolean forceOnTimeout() {
    return properties.getLifecycle() == null || properties.getLifecycle().isForceOnTimeout();
  }

  private record WorkerEntry(String queueName, Worker worker, CancellationToken token) {}

  private record EventConsumerEntry(String queueName, QueueEvents events) {}
}
