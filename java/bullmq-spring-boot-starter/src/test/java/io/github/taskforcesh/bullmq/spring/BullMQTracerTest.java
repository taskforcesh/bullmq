package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.spring.tracing.BullMQTracingAutoConfiguration.BullMQTracer;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

class BullMQTracerTest {

  @Test
  void nullProcessorStageFailsFutureAndRecordsSpan() throws Exception {
    InMemorySpanExporter exporter = InMemorySpanExporter.create();
    SdkTracerProvider provider =
        SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
    try {
      Tracer tracer = provider.get("bullmq-test");
      BullMQTracer bullMQTracer = new BullMQTracer(tracer);
      Job job = mock(Job.class);
      when(job.getId()).thenReturn("job-1");
      when(job.getName()).thenReturn("null-stage");
      when(job.attemptsMade()).thenReturn(0);

      CompletionStage<String> stage = bullMQTracer.traceProcessor("q", ignored -> null).apply(job);

      assertThat(stage.toCompletableFuture().isCompletedExceptionally()).isTrue();
      assertThat(
              stage.toCompletableFuture().handle((value, error) -> error).get(5, TimeUnit.SECONDS))
          .hasMessageContaining("processor returned null");

      SpanData span = exporter.getFinishedSpanItems().get(0);
      assertThat(span.getName()).isEqualTo("bullmq.job.process");
      assertThat(
              span.getAttributes()
                  .get(io.opentelemetry.api.common.AttributeKey.stringKey("bullmq.job.result")))
          .isEqualTo("failure");
      assertThat(
              span.getAttributes()
                  .get(io.opentelemetry.api.common.AttributeKey.stringKey("bullmq.job.error")))
          .contains("processor returned null");
      assertThat(span.hasEnded()).isTrue();
    } finally {
      provider.close();
    }
  }
}
