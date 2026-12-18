package io.github.taskforcesh.bullmq.spring.tracing;

import java.util.function.Function;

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
 * Auto-configuration for BullMQ OpenTelemetry tracing. Instruments Queue and Worker operations with
 * distributed tracing.
 */
@AutoConfiguration
@ConditionalOnClass(Tracer.class)
public class BullMQTracingAutoConfiguration {

  private static final String INSTRUMENTATION_NAME = "io.github.taskforcesh.bullmq";
  private static final Tracer TRACER = GlobalOpenTelemetry.getTracer(INSTRUMENTATION_NAME);

  @Bean
  @ConditionalOnMissingBean
  public BullMQTracer bullMQTracer() {
    return new BullMQTracer(TRACER);
  }

  /** BullMQ tracer for creating spans around queue/worker operations. */
  public static class BullMQTracer {

    private final Tracer tracer;

    public BullMQTracer(Tracer tracer) {
      this.tracer = tracer;
    }

    /** Creates a span for job processing. */
    public Span startJobProcessingSpan(String queueName, String jobId, String jobName) {
      return tracer
          .spanBuilder("bullmq.job.process")
          .setSpanKind(SpanKind.CONSUMER)
          .setAttribute("bullmq.queue", queueName)
          .setAttribute("bullmq.job.id", jobId)
          .setAttribute("bullmq.job.name", jobName)
          .startSpan();
    }

    /** Creates a span for job enqueueing. */
    public Span startJobEnqueueSpan(String queueName, String jobName) {
      return tracer
          .spanBuilder("bullmq.job.enqueue")
          .setSpanKind(SpanKind.PRODUCER)
          .setAttribute("bullmq.queue", queueName)
          .setAttribute("bullmq.job.name", jobName)
          .startSpan();
    }

    /** Creates a span for queue operations. */
    public Span startQueueOperationSpan(String queueName, String operation) {
      return tracer
          .spanBuilder("bullmq.queue." + operation)
          .setSpanKind(SpanKind.INTERNAL)
          .setAttribute("bullmq.queue", queueName)
          .setAttribute("bullmq.operation", operation)
          .startSpan();
    }

    /** Wraps a job processor with tracing. */
    public Function<Job, java.util.concurrent.CompletionStage<String>> traceProcessor(
        String queueName, Function<Job, java.util.concurrent.CompletionStage<String>> processor) {
      return job -> {
        Span span = startJobProcessingSpan(queueName, job.getId(), job.getName());
        try {
          java.util.concurrent.CompletionStage<String> stage = processor.apply(job);
          if (stage == null) {
            throw new IllegalStateException("processor returned null");
          }
          return stage
              .toCompletableFuture()
              .whenComplete(
                  (result, error) -> {
                    try (Scope ignored = span.makeCurrent()) {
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
            span.recordException(t);
            span.setAttribute("bullmq.job.result", "failure");
            span.setAttribute("bullmq.job.error", String.valueOf(t.getMessage()));
          } finally {
            span.end();
          }
          return java.util.concurrent.CompletableFuture.failedFuture(t);
        }
      };
    }

    /** Creates a traced Worker. */
    public Worker createTracedWorker(
        Queue queue,
        Function<Job, java.util.concurrent.CompletionStage<String>> processor,
        WorkerOptions options) {
      Function<Job, java.util.concurrent.CompletionStage<String>> tracedProcessor =
          traceProcessor(queue.getName(), processor);
      return Worker.create(queue, tracedProcessor, options);
    }

    public Tracer getTracer() {
      return tracer;
    }
  }
}
