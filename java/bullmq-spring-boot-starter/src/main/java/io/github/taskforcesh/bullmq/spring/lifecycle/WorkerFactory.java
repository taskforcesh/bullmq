package io.github.taskforcesh.bullmq.spring.lifecycle;

import java.util.concurrent.CompletionStage;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;
import io.github.taskforcesh.bullmq.spring.BullMQComponentFactory;
import io.github.taskforcesh.bullmq.spring.BullMQProcessorDecorator;
import io.github.taskforcesh.bullmq.spring.CancellationToken;
import io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.BullMQMetricsBinder;
import io.github.taskforcesh.bullmq.spring.tracing.BullMQTracingAutoConfiguration.BullMQTracer;

/**
 * Factory bean for creating Workers with lifecycle, tracing and metrics integration. Workers reuse
 * the queue backend instead of opening new connections.
 */
public class WorkerFactory {

  private static final Logger log = LoggerFactory.getLogger(WorkerFactory.class);

  private final SmartLifecycleRegistry registry;
  private final BullMQComponentFactory factory;
  private final ObjectProvider<BullMQTracer> tracerProvider;
  private final ObjectProvider<BullMQMetricsBinder> metricsProvider;

  public WorkerFactory(
      SmartLifecycleRegistry registry,
      BullMQComponentFactory factory,
      ObjectProvider<BullMQTracer> tracerProvider,
      ObjectProvider<BullMQMetricsBinder> metricsProvider) {
    this.registry = registry;
    this.factory = factory;
    this.tracerProvider = tracerProvider;
    this.metricsProvider = metricsProvider;
  }

  /**
   * Creates a worker using the configured {@code bullmq.worker.*} options.
   *
   * @param queueName queue name
   * @param queueOptions optional queue base options (kept for API compatibility)
   * @param processor job processor
   * @return created worker
   */
  public Worker createWorker(
      String queueName,
      QueueBaseOptions queueOptions,
      Function<Job, CompletionStage<String>> processor) {
    return createWorker(queueName, queueOptions, processor, null);
  }

  /**
   * Creates a worker and registers it with the lifecycle registry.
   *
   * @param queueName queue name
   * @param queueOptions optional queue base options (kept for API compatibility)
   * @param processor job processor
   * @param workerOptions explicit worker options, or {@code null} to use configuration properties
   * @return created worker
   */
  public Worker createWorker(
      String queueName,
      QueueBaseOptions queueOptions,
      Function<Job, CompletionStage<String>> processor,
      WorkerOptions workerOptions) {
    Queue queue = registry.getQueue(queueName);
    if (queue == null) {
      IQueueBackend backend = factory.createBackend(queueName);
      queue = factory.createQueue(queueName, backend);
      queue.connect();
      registry.registerQueue(queueName, queue, backend);
    }
    WorkerOptions options =
        workerOptions != null ? workerOptions : factory.workerOptions(queueName);
    String workerId = "worker-" + queueName + "-" + registry.getWorkerCount();
    BullMQProcessorDecorator decorator =
        new BullMQProcessorDecorator(
            tracerProvider.getIfAvailable(), metricsProvider.getIfAvailable());
    Function<Job, CompletionStage<String>> decorated =
        decorator.decorate(queueName, workerId, processor);
    Worker worker = Worker.create(queue, decorated, options);
    worker.setErrorHandler(error -> log.error("BullMQ worker error on queue {}", queueName, error));
    registry.registerWorker(workerId, queueName, worker, new CancellationToken());
    return worker;
  }
}
