package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.spring.lifecycle.SmartLifecycleRegistry;
import io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.BullMQMetricsBinder;

class SmartLifecycleRegistryTest {

  @SuppressWarnings("unchecked")
  private static ObjectProvider<BullMQMetricsBinder> noMetrics() {
    return mock(ObjectProvider.class);
  }

  private static SmartLifecycleRegistry registry(
      BullMQProperties properties,
      Map<String, Queue> queues,
      Map<String, QueueEvents> events,
      Map<String, IQueueBackend> backends) {
    return new SmartLifecycleRegistry(queues, events, backends, properties, noMetrics());
  }

  @Test
  void startAndStopAreIdempotentAndManageResources() {
    BullMQProperties properties = new BullMQProperties();
    Queue queue = mock(Queue.class);
    QueueEvents events = mock(QueueEvents.class);
    when(events.isRunning()).thenReturn(false, true);
    when(events.close(any(Duration.class))).thenReturn(CompletableFuture.completedFuture(null));
    IQueueBackend backend = mock(IQueueBackend.class);

    Map<String, Queue> queues = new LinkedHashMap<>();
    queues.put("q", queue);
    Map<String, QueueEvents> eventMap = new LinkedHashMap<>();
    eventMap.put("q", events);
    Map<String, IQueueBackend> backends = new LinkedHashMap<>();
    backends.put("q", backend);

    SmartLifecycleRegistry registry = registry(properties, queues, eventMap, backends);
    assertThat(registry.getQueue("q")).isSameAs(queue);
    assertThat(registry.getQueue("missing")).isNull();
    assertThat(registry.getQueueEvents("q")).isSameAs(events);
    assertThat(registry.getQueueEvents("missing")).isNull();
    assertThat(registry.getWorkers()).isEmpty();

    registry.start();
    registry.start();
    assertThat(registry.isRunning()).isTrue();
    assertThat(registry.getPhase()).isEqualTo(Integer.MAX_VALUE);
    verify(queue, times(1)).connect();
    verify(queue, times(1)).connectBlocking();
    verify(events, times(1)).start();

    registry.stop();
    registry.stop();
    assertThat(registry.isRunning()).isFalse();
    verify(events, times(1)).close(any(Duration.class));
    verify(queue, times(1)).close();
    verify(backend, times(1)).close();

    Runnable callback = mock(Runnable.class);
    registry.stop(callback);
    verify(callback).run();
  }

  @Test
  void registersDynamicResourcesWhileRunning() {
    BullMQProperties properties = new BullMQProperties();
    SmartLifecycleRegistry registry =
        registry(properties, new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
    registry.start();

    Queue dynamicQueue = mock(Queue.class);
    IQueueBackend backend = mock(IQueueBackend.class);
    registry.registerQueue("dyn", dynamicQueue, backend);
    verify(dynamicQueue).connect();

    Queue failingQueue = mock(Queue.class);
    doThrow(new RuntimeException("connect failed")).when(failingQueue).connect();
    registry.registerQueue("bad", failingQueue, null);

    QueueEvents dynamicEvents = mock(QueueEvents.class);
    when(dynamicEvents.isRunning()).thenReturn(false);
    registry.registerQueueEvents("dyn", dynamicEvents);
    verify(dynamicEvents).start();

    QueueEvents extraEvents = mock(QueueEvents.class);
    when(extraEvents.isRunning()).thenReturn(false);
    registry.registerExtraQueueEvents("dyn", extraEvents);
    verify(extraEvents).start();

    Worker worker = mock(Worker.class);
    when(worker.isRunning()).thenReturn(false);
    CancellationToken token = new CancellationToken();
    registry.registerWorker("w1", "dyn", worker, token);
    verify(worker).start();
    assertThat(registry.getWorkerCount()).isEqualTo(1);
    assertThat(registry.getWorkers()).containsEntry("w1", worker);
    assertThat(registry.getCancellationToken("w1")).isSameAs(token);
    assertThat(registry.getCancellationToken("missing")).isNull();

    registry.stop();
    assertThat(registry.isRunning()).isFalse();
  }

  @Test
  void startContinuesWhenQueueConnectFails() {
    Queue failingQueue = mock(Queue.class);
    doThrow(new RuntimeException("connect failed")).when(failingQueue).connect();
    Map<String, Queue> queues = new LinkedHashMap<>();
    queues.put("bad", failingQueue);
    SmartLifecycleRegistry registry =
        registry(new BullMQProperties(), queues, new LinkedHashMap<>(), new LinkedHashMap<>());

    registry.start();
    assertThat(registry.isRunning()).isTrue();
    registry.stop();
    assertThat(registry.isRunning()).isFalse();
  }

  @Test
  void stopHandlesWorkerQueueAndBackendCloseExceptions() {
    BullMQProperties properties = new BullMQProperties();
    Queue queue = mock(Queue.class);
    doThrow(new RuntimeException("queue close failed")).when(queue).close();
    IQueueBackend backend = mock(IQueueBackend.class);
    doThrow(new RuntimeException("backend close failed")).when(backend).close();
    Worker worker = mock(Worker.class);
    when(worker.isRunning()).thenReturn(true);
    when(worker.close(any(Duration.class), eq(false)))
        .thenThrow(new RuntimeException("worker close failed"));

    Map<String, Queue> queues = new LinkedHashMap<>();
    queues.put("q", queue);
    Map<String, IQueueBackend> backends = new LinkedHashMap<>();
    backends.put("q", backend);
    SmartLifecycleRegistry registry = registry(properties, queues, new LinkedHashMap<>(), backends);
    registry.registerWorker("w", "q", worker, new CancellationToken());

    registry.start();
    registry.stop();
    assertThat(registry.isRunning()).isFalse();
  }

  @Test
  void stopForceClosesWorkersAfterTimeoutAndCancelsTokens() {
    BullMQProperties properties = new BullMQProperties();
    properties.getLifecycle().setShutdownTimeout(Duration.ofMillis(10));
    properties.getLifecycle().setForceOnTimeout(true);
    Worker worker = mock(Worker.class);
    when(worker.isRunning()).thenReturn(true);
    when(worker.close(any(Duration.class), eq(false))).thenReturn(new CompletableFuture<>());
    when(worker.close(any(Duration.class), eq(true)))
        .thenReturn(CompletableFuture.completedFuture(null));
    CancellationToken token = new CancellationToken();

    SmartLifecycleRegistry registry =
        registry(properties, new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
    registry.registerWorker("w", "q", worker, token);
    registry.start();
    registry.stop();

    assertThat(token.isCancellationRequested()).isTrue();
    verify(worker).close(eq(Duration.ZERO), eq(true));
    assertThat(registry.isRunning()).isFalse();
  }

  @Test
  void stopWaitsUnboundedWhenForceDisabledAndHandlesFailedWorkerClose() {
    BullMQProperties properties = new BullMQProperties();
    properties.getLifecycle().setShutdownTimeout(Duration.ofMillis(1));
    properties.getLifecycle().setForceOnTimeout(false);
    Worker worker = mock(Worker.class);
    when(worker.isRunning()).thenReturn(true);
    when(worker.close(any(Duration.class), eq(false)))
        .thenReturn(CompletableFuture.failedFuture(new RuntimeException("close failed")));
    CancellationToken token = new CancellationToken();

    SmartLifecycleRegistry registry =
        registry(properties, new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
    registry.registerWorker("w", "q", worker, token);
    registry.start();
    registry.stop();

    assertThat(token.isCancellationRequested()).isTrue();
    assertThat(registry.isRunning()).isFalse();
  }

  @Test
  void stopClosesExtraConsumersAndHandlesQueueEventsCloseFailure() {
    BullMQProperties properties = new BullMQProperties();
    QueueEvents events = mock(QueueEvents.class);
    when(events.isRunning()).thenReturn(true);
    when(events.close(any(Duration.class)))
        .thenReturn(CompletableFuture.failedFuture(new RuntimeException("events close failed")));
    QueueEvents extra = mock(QueueEvents.class);
    when(extra.isRunning()).thenReturn(true);
    when(extra.close(any(Duration.class)))
        .thenReturn(CompletableFuture.failedFuture(new RuntimeException("extra close failed")));

    Map<String, QueueEvents> eventMap = new LinkedHashMap<>();
    eventMap.put("q", events);
    SmartLifecycleRegistry registry =
        registry(properties, new LinkedHashMap<>(), eventMap, new LinkedHashMap<>());
    registry.registerExtraQueueEvents("q", extra);
    registry.start();
    registry.stop();

    verify(events).close(any(Duration.class));
    verify(extra).close(any(Duration.class));
    assertThat(registry.isRunning()).isFalse();
  }

  @Test
  void stopFallsBackToDefaultTimeoutWhenLifecycleIsMissing() {
    BullMQProperties properties = new BullMQProperties();
    properties.setLifecycle(null);
    SmartLifecycleRegistry registry =
        registry(properties, new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
    registry.start();
    registry.stop();
    assertThat(registry.isRunning()).isFalse();
  }
}
