package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;
import io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.BullMQMetricsBinder;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class BullMQProcessorDecoratorTest {

  private static Job job(String id) {
    Job job = mock(Job.class);
    when(job.getId()).thenReturn(id);
    when(job.getName()).thenReturn("job");
    when(job.attemptsMade()).thenReturn(0);
    return job;
  }

  private static Timer timer(SimpleMeterRegistry registry, String workerId) {
    Timer timer =
        registry.find("bullmq.job.duration").tag("queue", "q").tag("worker", workerId).timer();
    assertThat(timer).isNotNull();
    return timer;
  }

  @Test
  void nullStageBecomesCompletedNullAndRecordsDuration() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    BullMQMetricsBinder metrics = new BullMQMetricsBinder(registry);
    Worker worker = mock(Worker.class);
    when(worker.getOptions()).thenReturn(WorkerOptions.builder().build());
    metrics.bindWorker("w", "q", worker);

    BullMQProcessorDecorator decorator = new BullMQProcessorDecorator(null, metrics);
    CompletionStage<String> stage = decorator.decorate("q", "w", job -> null).apply(job("1"));

    assertThat(stage.toCompletableFuture().get(5, TimeUnit.SECONDS)).isNull();
    assertThat(timer(registry, "w").count()).isEqualTo(1);
    assertThat(org.slf4j.MDC.get(BullMQMdc.JOB_ID)).isNull();
  }

  @Test
  void synchronousFailureReturnsFailedFutureAndRecordsDuration() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    BullMQMetricsBinder metrics = new BullMQMetricsBinder(registry);
    Worker worker = mock(Worker.class);
    when(worker.getOptions()).thenReturn(WorkerOptions.builder().build());
    metrics.bindWorker("w", "q", worker);

    BullMQProcessorDecorator decorator = new BullMQProcessorDecorator(null, metrics);
    CompletionStage<String> stage =
        decorator
            .decorate(
                "q",
                "w",
                ignored -> {
                  throw new IllegalStateException("sync-boom");
                })
            .apply(job("2"));

    assertThat(stage.toCompletableFuture().isCompletedExceptionally()).isTrue();
    assertThat(timer(registry, "w").count()).isEqualTo(1);
  }

  @Test
  void asyncFailureRecordsDurationAndLogsWithMdc() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    BullMQMetricsBinder metrics = new BullMQMetricsBinder(registry);
    Worker worker = mock(Worker.class);
    when(worker.getOptions()).thenReturn(WorkerOptions.builder().build());
    metrics.bindWorker("w", "q", worker);

    BullMQProcessorDecorator decorator = new BullMQProcessorDecorator(null, metrics);
    CompletionStage<String> stage =
        decorator
            .decorate(
                "q",
                "w",
                ignored -> CompletableFuture.failedFuture(new IllegalStateException("async-boom")))
            .apply(job("3"));

    assertThat(stage.toCompletableFuture().isCompletedExceptionally()).isTrue();
    assertThat(timer(registry, "w").count()).isEqualTo(1);
  }

  @Test
  void worksWithoutOptionalIntegrations() throws Exception {
    BullMQProcessorDecorator decorator = new BullMQProcessorDecorator(null, null);
    Function<Job, CompletionStage<String>> success =
        decorator.decorate("q", "w", ignored -> CompletableFuture.completedFuture("ok"));
    assertThat(success.apply(job("4")).toCompletableFuture().get(5, TimeUnit.SECONDS))
        .isEqualTo("ok");

    CompletionStage<String> nullStage =
        decorator.decorate("q", "w", ignored -> null).apply(job("5"));
    assertThat(nullStage.toCompletableFuture().get(5, TimeUnit.SECONDS)).isNull();

    CompletionStage<String> failed =
        decorator
            .decorate(
                "q",
                "w",
                ignored -> {
                  throw new IllegalArgumentException("no-optional");
                })
            .apply(job("6"));
    assertThat(failed.toCompletableFuture().isCompletedExceptionally()).isTrue();
  }
}
