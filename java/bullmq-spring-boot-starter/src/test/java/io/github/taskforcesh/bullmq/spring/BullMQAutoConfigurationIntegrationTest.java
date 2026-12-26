package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.opts.QueueOptions;
import io.github.taskforcesh.bullmq.spring.lifecycle.SmartLifecycleRegistry;
import io.github.taskforcesh.bullmq.spring.lifecycle.WorkerFactory;

@SpringBootTest(
    classes = SpringBootTestApplication.class,
    properties = {
      "bullmq.prefix=testauto",
      "bullmq.queues.emails.default-job-options.attempts=3",
      "bullmq.queues.emails.limiter.max=2",
      "bullmq.queues.emails.limiter.duration=1000"
    })
class BullMQAutoConfigurationIntegrationTest extends SpringTestSupport {

  @Autowired private BullMQProperties properties;
  @Autowired private BullMQComponentFactory factory;
  @Autowired private IQueueBackend defaultBackend;
  @Autowired private SmartLifecycleRegistry lifecycle;
  @Autowired private WorkerFactory workerFactory;

  @Autowired
  @Qualifier("bullMQBackendMap")
  private Map<String, IQueueBackend> backends;

  @Autowired
  @Qualifier("bullMQQueues")
  private Map<String, Queue> queues;

  @Autowired
  @Qualifier("bullMQQueueEvents")
  private Map<String, QueueEvents> queueEvents;

  @Test
  void createsOneBackendPerConfiguredQueueAndReusesIt() {
    assertThat(properties.getPrefix()).isEqualTo("testauto");
    assertThat(backends).containsOnlyKeys("emails");
    assertThat(defaultBackend).isSameAs(backends.get("emails"));
    assertThat(queues).containsOnlyKeys("emails");
    assertThat(queues.get("emails").getName()).isEqualTo("emails");
    assertThat(queues.get("emails").getBackend()).isSameAs(backends.get("emails"));
    assertThat(queueEvents).containsOnlyKeys("emails");
    assertThat(queueEvents.get("emails").getQueue()).isSameAs(queues.get("emails"));
    assertThat(lifecycle.isRunning()).isTrue();
    assertThat(queueEvents.get("emails").isRunning()).isTrue();

    QueueOptions options = factory.queueOptions("emails");
    assertThat(options.getPrefix()).isEqualTo("testauto");
    assertThat(options.getLimiter()).isNotNull();
    assertThat(options.getLimiter().maxJobs()).isEqualTo(2);
    assertThat(options.getLimiter().windowMs()).isEqualTo(1000);
    assertThat(options.getDefaultJobOptions()).isNotNull();
    assertThat(options.getDefaultJobOptions().attempts).isEqualTo(3);
  }

  @Test
  void componentFactoryCreatesWorkerReusingQueueBackend() throws Exception {
    Queue queue = queues.get("emails");
    Worker worker =
        factory.createWorker(
            queue,
            job -> java.util.concurrent.CompletableFuture.completedFuture("ok"),
            io.github.taskforcesh.bullmq.opts.WorkerOptions.builder()
                .lockRenewalInterval(0)
                .skipStalledCheck(true)
                .build());
    assertThat(worker.getQueue()).isSameAs(queue);
    worker.close(true).toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  @Test
  void workerFactoryProcessesJobAndRegistersWorkerWithLifecycle() throws Exception {
    Queue queue = queues.get("emails");
    String jobId =
        queue
            .add("welcome", "{\"to\":\"user@example.com\"}")
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS)
            .getId();

    Worker worker =
        workerFactory.createWorker(
            "emails",
            null,
            (Job job) ->
                java.util.concurrent.CompletableFuture.completedFuture(
                    "processed:" + job.getDataString()));

    assertThat(lifecycle.getWorkerCount()).isGreaterThanOrEqualTo(1);
    assertThat(worker.isRunning()).isTrue();

    // Wait for the job to complete.
    String returnValue = null;
    long deadline = System.currentTimeMillis() + 10000;
    while (System.currentTimeMillis() < deadline) {
      var stored = queue.getJob(jobId).toCompletableFuture().get(2, TimeUnit.SECONDS);
      if (stored != null && stored.returnValue != null) {
        returnValue = stored.returnValue;
        break;
      }
      Thread.sleep(50);
    }
    assertThat(returnValue).contains("processed:");
  }
}
