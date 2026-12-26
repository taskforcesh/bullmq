package io.github.taskforcesh.bullmq.spring.tracing;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;

/**
 * Auto-configuration for BullMQ OpenTelemetry tracing. Instruments job processing with spans that
 * carry queue, job id, job name, attempt and duration attributes.
 */
@AutoConfiguration
@ConditionalOnClass(Tracer.class)
public class BullMQTracingAutoConfiguration {

  private static final String INSTRUMENTATION_NAME = "io.github.taskforcesh.bullmq";

  @Bean
  @ConditionalOnMissingBean
  public BullMQTracer bullMQTracer(ObjectProvider<Tracer> tracerProvider) {
    Tracer tracer = tracerProvider.getIfAvailable();
    if (tracer == null) {
      tracer = GlobalOpenTelemetry.getTracer(INSTRUMENTATION_NAME);
    }
    return new BullMQTracer(tracer);
  }

  /** BullMQ tracer for creating spans around queue/worker operations. */
  public static class BullMQTracer {

    private final Tracer tracer;

    public BullMQTracer(Tracer tracer) {
      this.tracer = tracer;
    }

    /**
     * Creates a span for job processing.
     *
     * @param queueName queue name
     * @param jobId job id
     * @param jobName job name
     * @return started span
     */
    public Span startJobProcessingSpan(String queueName, String jobId, String jobName) {
      return tracer
          .spanBuilder("bullmq.job.process")
          .setSpanKind(SpanKind.CONSUMER)
          .setAttribute("bullmq.queue", queueName)
          .setAttribute("bullmq.job.id", jobId)
          .setAttribute("bullmq.job.name", jobName)
          .startSpan();
    }

    /**
     * Creates a span for job enqueueing.
     *
     * @param queueName queue name
     * @param jobName job name
     * @return started span
     */
    public Span startJobEnqueueSpan(String queueName, String jobName) {
      return tracer
          .spanBuilder("bullmq.job.enqueue")
          .setSpanKind(SpanKind.PRODUCER)
          .setAttribute("bullmq.queue", queueName)
          .setAttribute("bullmq.job.name", jobName)
          .startSpan();
    }

    /**
     * Creates a span for queue operations.
     *
     * @param queueName queue name
     * @param operation operation name
     * @return started span
     */
    public Span startQueueOperationSpan(String queueName, String operation) {
      return tracer
          .spanBuilder("bullmq.queue." + operation)
          .setSpanKind(SpanKind.INTERNAL)
          .setAttribute("bullmq.queue", queueName)
          .setAttribute("bullmq.operation", operation)
          .startSpan();
    }

    /**
     * Wraps a job processor with tracing. The span is made current while the processor runs and
     * records the attempt, duration and result attributes when the returned stage completes.
     *
     * @param queueName queue name
     * @param processor processor to wrap
     * @return traced processor
     */
    public Function<Job, CompletionStage<String>> traceProcessor(
        String queueName, Function<Job, CompletionStage<String>> processor) {
      return job -> {
        long startNanos = System.nanoTime();
        Span span = startJobProcessingSpan(queueName, job.getId(), job.getName());
        span.setAttribute("bullmq.job.attempt", job.attemptsMade() + 1);
        try (Scope ignored = span.makeCurrent()) {
          CompletionStage<String> stage = processor.apply(job);
          if (stage == null) {
            throw new IllegalStateException("processor returned null");
          }
          return stage
              .toCompletableFuture()
              .whenComplete(
                  (result, error) -> {
                    try (Scope ignoredScope = span.makeCurrent()) {
                      span.setAttribute(
                          "bullmq.job.duration", (System.nanoTime() - startNanos) / 1_000_000.0);
                      if (error != null) {
                        span.recordException(error);
                        span.setAttribute("bullmq.job.result", "failure");
                        span.setAttribute("bullmq.job.error", String.valueOf(error.getMessage()));
                      } else {
                        span.setAttribute("bullmq.job.result", "success");
                      }
                    } finally {
                      span.end();
                    }
                  });
        } catch (Throwable t) {
          try (Scope ignored = span.makeCurrent()) {
            span.setAttribute(
                "bullmq.job.duration", (System.nanoTime() - startNanos) / 1_000_000.0);
            span.recordException(t);
            span.setAttribute("bullmq.job.result", "failure");
            span.setAttribute("bullmq.job.error", String.valueOf(t.getMessage()));
          } finally {
            span.end();
          }
          return CompletableFuture.failedFuture(t);
        }
      };
    }

    /**
     * Creates a traced Worker.
     *
     * @param queue queue to process
     * @param processor job processor
     * @param options worker options
     * @return traced worker
     */
    public Worker createTracedWorker(
        Queue queue, Function<Job, CompletionStage<String>> processor, WorkerOptions options) {
      Function<Job, CompletionStage<String>> tracedProcessor =
          traceProcessor(queue.getName(), processor);
      return Worker.create(queue, tracedProcessor, options);
    }

    public Tracer getTracer() {
      return tracer;
    }
  }
}
