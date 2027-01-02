package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;
import io.github.taskforcesh.bullmq.spring.annotation.BullWorker;
import io.github.taskforcesh.bullmq.spring.tracing.BullMQTracingAutoConfiguration.BullMQTracer;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

@SpringBootTest(
    classes = {SpringBootTestApplication.class, BullMQTracingIntegrationTest.TracingConfig.class},
    properties = {
      "bullmq.prefix=tracing",
      "bullmq.events.blocking-timeout=300",
      "bullmq.worker.lock-renewal-interval=0",
      "bullmq.queues.tracing.default-job-options.attempts=1",
      "bullmq.queues.tracing-helper.default-job-options.attempts=1"
    })
class BullMQTracingIntegrationTest extends SpringTestSupport {

  @Autowired private InMemorySpanExporter exporter;
  @Autowired private BullMQTracer bullMQTracer;
  @Autowired private Tracer tracer;

  @Autowired
  @Qualifier("bullMQQueues")
  private Map<String, Queue> queues;

  @BeforeEach
  void resetExporter() {
    exporter.reset();
  }

  @Test
  void recordsSpansForSuccessfulAndFailedAnnotatedWorkers() throws Exception {
    Queue queue = queues.get("tracing");

    Job ok = queue.add("ok-job", "{}").toCompletableFuture().get(10, TimeUnit.SECONDS);
    assertThat(awaitState(queue, ok.getId(), JobState.COMPLETED)).isTrue();
    SpanData okSpan = awaitSpan(ok.getId());

    assertThat(okSpan.getName()).isEqualTo("bullmq.job.process");
    assertThat(okSpan.getKind()).isEqualTo(SpanKind.CONSUMER);
    assertThat(
            okSpan
                .getAttributes()
                .get(io.opentelemetry.api.common.AttributeKey.stringKey("bullmq.queue")))
        .isEqualTo("tracing");
    assertThat(
            okSpan
                .getAttributes()
                .get(io.opentelemetry.api.common.AttributeKey.stringKey("bullmq.job.id")))
        .isEqualTo(ok.getId());
    assertThat(
            okSpan
                .getAttributes()
                .get(io.opentelemetry.api.common.AttributeKey.stringKey("bullmq.job.name")))
        .isEqualTo("ok-job");
    assertThat(
            okSpan
                .getAttributes()
                .get(io.opentelemetry.api.common.AttributeKey.longKey("bullmq.job.attempt")))
        .isEqualTo(1L);
    assertThat(
            okSpan
                .getAttributes()
                .get(io.opentelemetry.api.common.AttributeKey.doubleKey("bullmq.job.duration")))
        .isGreaterThanOrEqualTo(0.0);
    assertThat(
            okSpan
                .getAttributes()
                .get(io.opentelemetry.api.common.AttributeKey.stringKey("bullmq.job.result")))
        .isEqualTo("success");
    assertThat(okSpan.hasEnded()).isTrue();

    Job failed =
        queue
            .add("fail-job", "{}", JobsOptions.builder().attempts(1).build())
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
    assertThat(awaitState(queue, failed.getId(), JobState.FAILED)).isTrue();
    SpanData failedSpan = awaitSpan(failed.getId());

    assertThat(failedSpan.getName()).isEqualTo("bullmq.job.process");
    assertThat(
            failedSpan
                .getAttributes()
                .get(io.opentelemetry.api.common.AttributeKey.stringKey("bullmq.job.result")))
        .isEqualTo("failure");
    assertThat(
            failedSpan
                .getAttributes()
                .get(io.opentelemetry.api.common.AttributeKey.stringKey("bullmq.job.error")))
        .contains("trace-boom");
    assertThat(failedSpan.getEvents()).anyMatch(event -> "exception".equals(event.getName()));
    assertThat(failedSpan.hasEnded()).isTrue();
  }

  @Test
  void exposesHelperSpansAndTracedWorkerFactory() throws Exception {
    Span enqueue = bullMQTracer.startJobEnqueueSpan("tracing", "helper");
    enqueue.end();
    Span operation = bullMQTracer.startQueueOperationSpan("tracing", "getJob");
    operation.end();
    assertThat(bullMQTracer.getTracer()).isSameAs(tracer);

    Queue queue = queues.get("tracing-helper");
    Job job = queue.add("helper-job", "{}").toCompletableFuture().get(10, TimeUnit.SECONDS);
    Worker worker =
        bullMQTracer.createTracedWorker(
            queue,
            ignored -> CompletableFuture.completedFuture("traced"),
            WorkerOptions.builder().skipStalledCheck(true).build());
    worker.start();
    try {
      assertThat(awaitState(queue, job.getId(), JobState.COMPLETED)).isTrue();
      SpanData span = awaitSpan(job.getId());
      assertThat(
              span.getAttributes()
                  .get(io.opentelemetry.api.common.AttributeKey.stringKey("bullmq.job.result")))
          .isEqualTo("success");
    } finally {
      worker.close(true).toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    assertThat(exporter.getFinishedSpanItems())
        .anyMatch(span -> span.getName().equals("bullmq.job.enqueue"))
        .anyMatch(span -> span.getName().equals("bullmq.queue.getJob"));
  }

  @Test
  void recordsSynchronousProcessorFailure() throws Exception {
    Queue queue = queues.get("tracing-helper");
    Job job = queue.add("sync-fail", "{}").toCompletableFuture().get(10, TimeUnit.SECONDS);
    try {
      CompletionStage<String> stage =
          bullMQTracer
              .traceProcessor(
                  "tracing-helper",
                  ignored -> {
                    throw new IllegalStateException("sync-boom");
                  })
              .apply(job);
      assertThat(stage.toCompletableFuture().isCompletedExceptionally()).isTrue();
      SpanData span = awaitSpan(job.getId());
      assertThat(
              span.getAttributes()
                  .get(io.opentelemetry.api.common.AttributeKey.stringKey("bullmq.job.result")))
          .isEqualTo("failure");
      assertThat(
              span.getAttributes()
                  .get(io.opentelemetry.api.common.AttributeKey.stringKey("bullmq.job.error")))
          .contains("sync-boom");
    } finally {
      queue.drain(false).toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
  }

  private SpanData awaitSpan(String jobId) throws Exception {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline) {
      for (SpanData span : exporter.getFinishedSpanItems()) {
        String id =
            span.getAttributes()
                .get(io.opentelemetry.api.common.AttributeKey.stringKey("bullmq.job.id"));
        if (jobId.equals(id) && span.getName().equals("bullmq.job.process")) {
          return span;
        }
      }
      Thread.sleep(25);
    }
    throw new AssertionError("Span was not exported for job " + jobId);
  }

  private static boolean awaitState(Queue queue, String jobId, JobState expected) throws Exception {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline) {
      JobState state = queue.getState(jobId).toCompletableFuture().get(5, TimeUnit.SECONDS);
      if (state == expected) {
        return true;
      }
      Thread.sleep(25);
    }
    return false;
  }

  @Configuration
  static class TracingConfig {

    @Bean
    InMemorySpanExporter spanExporter() {
      return InMemorySpanExporter.create();
    }

    @Bean(destroyMethod = "shutdown")
    SdkTracerProvider tracerProvider(InMemorySpanExporter exporter) {
      return SdkTracerProvider.builder()
          .addSpanProcessor(SimpleSpanProcessor.create(exporter))
          .build();
    }

    @Bean
    Tracer tracer(SdkTracerProvider provider) {
      return provider.get("bullmq-test");
    }

    @Bean
    TracingWorker tracingWorker() {
      return new TracingWorker();
    }
  }

  public static class TracingWorker {

    @BullWorker(queue = "tracing")
    public String process(Job job) {
      if ("fail-job".equals(job.getName())) {
        throw new IllegalStateException("trace-boom");
      }
      return "ok";
    }
  }
}
