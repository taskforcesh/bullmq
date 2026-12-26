package io.github.taskforcesh.bullmq.spring;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.BullMQMetricsBinder;
import io.github.taskforcesh.bullmq.spring.tracing.BullMQTracingAutoConfiguration.BullMQTracer;

/**
 * Decorates job processors with MDC context, error logging, Micrometer timing and OpenTelemetry
 * tracing. Both optional integrations are applied only when their beans are present.
 */
public class BullMQProcessorDecorator {

  private static final Logger log = LoggerFactory.getLogger(BullMQProcessorDecorator.class);

  private final BullMQTracer tracer;
  private final BullMQMetricsBinder metrics;

  public BullMQProcessorDecorator(BullMQTracer tracer, BullMQMetricsBinder metrics) {
    this.tracer = tracer;
    this.metrics = metrics;
  }

  /**
   * Decorates a processor for the given queue and worker.
   *
   * @param queueName queue name
   * @param workerId worker identifier used in MDC, metrics and logs
   * @param processor raw processor
   * @return decorated processor
   */
  public Function<Job, CompletionStage<String>> decorate(
      String queueName, String workerId, Function<Job, CompletionStage<String>> processor) {
    Function<Job, CompletionStage<String>> wrapped =
        job -> {
          int attempt = Math.max(1, job.attemptsMade() + 1);
          long startNanos = System.nanoTime();
          try (BullMQMdc.Scope ignored =
              BullMQMdc.open(queueName, job.getId(), workerId, attempt)) {
            CompletionStage<String> stage;
            try {
              stage = processor.apply(job);
              if (stage == null) {
                stage = CompletableFuture.completedFuture(null);
              }
            } catch (Throwable t) {
              recordDuration(queueName, workerId, startNanos);
              log.error(
                  "Error processing job {} (attempt {}) on queue {}",
                  job.getId(),
                  attempt,
                  queueName,
                  t);
              return CompletableFuture.failedFuture(t);
            }
            return stage.whenComplete(
                (value, error) -> {
                  recordDuration(queueName, workerId, startNanos);
                  try (BullMQMdc.Scope ignoredScope =
                      BullMQMdc.open(queueName, job.getId(), workerId, attempt)) {
                    if (error != null) {
                      log.error(
                          "Job {} (attempt {}) failed on queue {}",
                          job.getId(),
                          attempt,
                          queueName,
                          error);
                    }
                  }
                });
          }
        };
    if (tracer != null) {
      return tracer.traceProcessor(queueName, wrapped);
    }
    return wrapped;
  }

  private void recordDuration(String queueName, String workerId, long startNanos) {
    if (metrics != null) {
      metrics.recordDuration(queueName, workerId, System.nanoTime() - startNanos);
    }
  }
}
