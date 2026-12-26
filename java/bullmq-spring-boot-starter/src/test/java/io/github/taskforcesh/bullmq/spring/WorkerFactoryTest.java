package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;
import io.github.taskforcesh.bullmq.spring.lifecycle.SmartLifecycleRegistry;
import io.github.taskforcesh.bullmq.spring.lifecycle.WorkerFactory;
import io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.BullMQMetricsBinder;
import io.github.taskforcesh.bullmq.spring.tracing.BullMQTracingAutoConfiguration.BullMQTracer;

class WorkerFactoryTest {

  @SuppressWarnings("unchecked")
  @Test
  void createsQueueAndWorkerWhenQueueIsNotRegistered() {
    SmartLifecycleRegistry registry = mock(SmartLifecycleRegistry.class);
    BullMQComponentFactory factory = mock(BullMQComponentFactory.class);
    ObjectProvider<BullMQTracer> tracerProvider = mock(ObjectProvider.class);
    ObjectProvider<BullMQMetricsBinder> metricsProvider = mock(ObjectProvider.class);

    IQueueBackend backend = mock(IQueueBackend.class);
    Queue queue = mock(Queue.class);
    when(queue.getBackend()).thenReturn(backend);
    when(queue.getName()).thenReturn("new-queue");
    when(registry.getQueue("new-queue")).thenReturn(null);
    when(registry.getWorkerCount()).thenReturn(0);
    when(factory.createBackend("new-queue")).thenReturn(backend);
    when(factory.createQueue("new-queue", backend)).thenReturn(queue);
    when(factory.workerOptions("new-queue"))
        .thenReturn(WorkerOptions.builder().lockRenewalInterval(0).build());

    WorkerFactory workerFactory =
        new WorkerFactory(registry, factory, tracerProvider, metricsProvider);
    Worker worker =
        workerFactory.createWorker(
            "new-queue",
            (QueueBaseOptions) null,
            (Job job) -> CompletableFuture.completedFuture("ok"));

    assertThat(worker.getQueue()).isSameAs(queue);
    verify(queue).connect();
    verify(registry).registerQueue("new-queue", queue, backend);
    verify(registry).registerWorker(eq("worker-new-queue-0"), eq("new-queue"), eq(worker), any());
  }

  @SuppressWarnings("unchecked")
  @Test
  void usesExistingQueueAndExplicitWorkerOptions() {
    SmartLifecycleRegistry registry = mock(SmartLifecycleRegistry.class);
    BullMQComponentFactory factory = mock(BullMQComponentFactory.class);
    ObjectProvider<BullMQTracer> tracerProvider = mock(ObjectProvider.class);
    ObjectProvider<BullMQMetricsBinder> metricsProvider = mock(ObjectProvider.class);

    Queue queue = mock(Queue.class);
    IQueueBackend backend = mock(IQueueBackend.class);
    when(queue.getBackend()).thenReturn(backend);
    when(queue.getName()).thenReturn("existing");
    when(registry.getQueue("existing")).thenReturn(queue);
    when(registry.getWorkerCount()).thenReturn(2);

    WorkerOptions options = WorkerOptions.builder().concurrency(4).lockRenewalInterval(0).build();
    WorkerFactory workerFactory =
        new WorkerFactory(registry, factory, tracerProvider, metricsProvider);
    Worker worker =
        workerFactory.createWorker(
            "existing", null, (Job job) -> CompletableFuture.completedFuture("ok"), options);

    assertThat(worker.getQueue()).isSameAs(queue);
    assertThat(worker.getOptions().concurrency).isEqualTo(4);
    verify(registry).registerWorker(eq("worker-existing-2"), eq("existing"), eq(worker), any());
  }
}
