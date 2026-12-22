package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
import io.github.taskforcesh.bullmq.model.EventEntry;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.spring.annotation.BullListener;
import io.github.taskforcesh.bullmq.spring.annotation.BullWorker;
import io.github.taskforcesh.bullmq.spring.annotation.JobData;
import io.github.taskforcesh.bullmq.spring.annotation.JobId;
import io.github.taskforcesh.bullmq.spring.annotation.JobName;
import io.github.taskforcesh.bullmq.spring.annotation.OnActive;
import io.github.taskforcesh.bullmq.spring.annotation.OnAdded;
import io.github.taskforcesh.bullmq.spring.annotation.OnCompleted;
import io.github.taskforcesh.bullmq.spring.annotation.OnDelayed;
import io.github.taskforcesh.bullmq.spring.annotation.OnFailed;
import io.github.taskforcesh.bullmq.spring.annotation.OnStalled;
import io.github.taskforcesh.bullmq.spring.annotation.OnWaiting;
import io.github.taskforcesh.bullmq.spring.annotation.QueueName;
import io.github.taskforcesh.bullmq.spring.lifecycle.SmartLifecycleRegistry;

@SpringBootTest(
    classes = {SpringBootTestApplication.class, BullMQAnnotationIntegrationTest.TestConfig.class},
    properties = {
      "bullmq.prefix=ann",
      "bullmq.events.blocking-timeout=300",
      "bullmq.worker.lock-renewal-interval=0",
      "bullmq.queues.worker-all.default-job-options.attempts=1",
      "bullmq.queues.worker-void.default-job-options.attempts=1",
      "bullmq.queues.worker-stage.default-job-options.attempts=1",
      "bullmq.queues.worker-error.default-job-options.attempts=1",
      "bullmq.queues.listeners.default-job-options.attempts=1"
    })
class BullMQAnnotationIntegrationTest extends SpringTestSupport {

  @Autowired private WorkerBean workerBean;
  @Autowired private ListenerBean listenerBean;
  @Autowired private SmartLifecycleRegistry lifecycle;

  @Autowired
  @Qualifier("bullMQQueues")
  private Map<String, Queue> queues;

  @BeforeEach
  void reset() {
    workerBean.reset();
    listenerBean.reset();
  }

  @Test
  void invokesAnnotatedWorkerWithAllSupportedParameters() throws Exception {
    Queue queue = queues.get("worker-all");
    String data = "{\"to\":\"user@example.com\",\"count\":2}";
    Job job = awaitJob(queue.add("all-params", data));

    Captured captured = workerBean.awaitCaptured(job.getId());
    assertThat(captured.data()).isEqualTo(data);
    assertThat(captured.jobId()).isEqualTo(job.getId());
    assertThat(captured.jobName()).isEqualTo("all-params");
    assertThat(captured.queueName()).isEqualTo("worker-all");
    assertThat(captured.tokenCancelled()).isFalse();
    assertThat(captured.jobData()).isNotNull();
    assertThat(captured.map()).containsEntry("to", "user@example.com");
    assertThat(captured.map()).containsEntry("count", 2);
    assertThat(captured.payload()).isNotNull();
    assertThat(captured.payload().getTo()).isEqualTo("user@example.com");
    assertThat(captured.payload().getCount()).isEqualTo(2);

    assertThat(awaitState(queue, job.getId(), JobState.COMPLETED)).isTrue();
    assertThat(awaitData(queue.getJob(job.getId())).returnValue)
        .isEqualTo("processed:" + job.getId());

    Worker worker =
        lifecycle.getWorkers().values().stream()
            .filter(candidate -> candidate.getQueue().getName().equals("worker-all"))
            .findFirst()
            .orElseThrow();
    assertThat(worker.getOptions().concurrency).isEqualTo(2);
    assertThat(worker.getOptions().lockDuration).isEqualTo(20000);
    assertThat(worker.getOptions().lockRenewalInterval).isEqualTo(5000);
    assertThat(worker.getOptions().stalledInterval).isEqualTo(1000);
    assertThat(worker.getOptions().maxStalledCount).isEqualTo(3);
    assertThat(worker.getOptions().skipStalledCheck).isTrue();
  }

  @Test
  void supportsVoidReturnAndRawStringParameter() throws Exception {
    Queue queue = queues.get("worker-void");
    Job job = awaitJob(queue.add("void-job", "{\"raw\":true}"));

    workerBean.awaitVoidInvocation(job.getId());
    assertThat(workerBean.voidData(job.getId())).isEqualTo("{\"raw\":true}");
    assertThat(awaitState(queue, job.getId(), JobState.COMPLETED)).isTrue();
  }

  @Test
  void supportsCompletionStageReturnAndLimiterOverrides() throws Exception {
    Queue queue = queues.get("worker-stage");
    Job job = awaitJob(queue.add("stage-job", "{\"to\":\"async@example.com\"}"));

    assertThat(awaitState(queue, job.getId(), JobState.COMPLETED)).isTrue();
    assertThat(awaitData(queue.getJob(job.getId())).returnValue)
        .isEqualTo("async:async@example.com");

    Worker worker =
        lifecycle.getWorkers().values().stream()
            .filter(candidate -> candidate.getQueue().getName().equals("worker-stage"))
            .findFirst()
            .orElseThrow();
    assertThat(worker.getOptions().limiter).isNotNull();
    assertThat(worker.getOptions().limiter.maxJobs()).isEqualTo(5);
    assertThat(worker.getOptions().limiter.windowMs()).isEqualTo(1000);
    assertThat(worker.getOptions().limiter.key()).isEqualTo("stage-group");
  }

  @Test
  void processorExceptionMarksJobAsFailed() throws Exception {
    Queue queue = queues.get("worker-error");
    Job job = awaitJob(queue.add("error-job", "{}"));

    assertThat(awaitState(queue, job.getId(), JobState.FAILED)).isTrue();
    assertThat(awaitData(queue.getJob(job.getId())).failedReason).contains("boom");
  }

  @Test
  void deliversEventAnnotationsAndListenerFilters() throws Exception {
    Queue queue = queues.get("listeners");

    Job normal = awaitJob(queue.add("normal-job", "{\"to\":\"listener@example.com\",\"count\":3}"));
    assertThat(awaitState(queue, normal.getId(), JobState.COMPLETED)).isTrue();

    listenerBean.awaitEvent("added", normal.getId());
    listenerBean.awaitEvent("waiting", normal.getId());
    listenerBean.awaitEvent("active", normal.getId());
    listenerBean.awaitEvent("completed", normal.getId());

    EventEntry added = listenerBean.firstEvent("added", normal.getId());
    assertThat(added.jobId).isEqualTo(normal.getId());
    assertThat(listenerBean.addedQueue(normal.getId())).isEqualTo("listeners");

    EventEntry completed = listenerBean.firstEvent("completed", normal.getId());
    assertThat(completed.jobId).isEqualTo(normal.getId());
    assertThat(listenerBean.completedName(normal.getId())).isEqualTo("normal-job");
    assertThat(listenerBean.completedData(normal.getId()))
        .isEqualTo("{\"to\":\"listener@example.com\",\"count\":3}");
    assertThat(listenerBean.completedMap(normal.getId()))
        .containsEntry("to", "listener@example.com");
    assertThat(listenerBean.completedQueue(normal.getId())).isEqualTo("listeners");

    Job failed = awaitJob(queue.add("fail", "{}", JobsOptions.builder().attempts(1).build()));
    assertThat(awaitState(queue, failed.getId(), JobState.FAILED)).isTrue();
    listenerBean.awaitEvent("failed", failed.getId());
    assertThat(listenerBean.firstEvent("failed", failed.getId()).jobId).isEqualTo(failed.getId());
    assertThat(listenerBean.failedIds()).contains(failed.getId());

    Job delayed =
        awaitJob(
            queue.add(
                "delayed-job",
                "{\"to\":\"delayed@example.com\",\"count\":1}",
                JobsOptions.builder().delay(150L).attempts(1).build()));
    assertThat(awaitState(queue, delayed.getId(), JobState.COMPLETED)).isTrue();
    listenerBean.awaitEvent("delayed", delayed.getId());
    EventEntry delayedEvent = listenerBean.firstEvent("delayed", delayed.getId());
    assertThat(delayedEvent.jobId).isEqualTo(delayed.getId());
    assertThat(listenerBean.delayedName(delayed.getId())).isEqualTo("delayed-job");
    assertThat(listenerBean.delayedPayload(delayed.getId()).getTo())
        .isEqualTo("delayed@example.com");

    listenerBean.awaitContains(listenerBean.completedOnlyIds(), normal.getId());
    assertThat(listenerBean.completedOnlyIds()).doesNotContain(failed.getId());
    listenerBean.awaitContains(listenerBean.startFromBeginningIds(), normal.getId());
    listenerBean.awaitCatchAllContains(normal.getId(), "added", "waiting", "active", "completed");
    listenerBean.awaitCatchAllContains(failed.getId(), "failed");
    listenerBean.awaitCatchAllContains(
        delayed.getId(), "added", "delayed", "waiting", "active", "completed");
  }

  @Test
  void deliversStalledEventAnnotation() throws Exception {
    Queue stalledQueue = lifecycle.getQueue("stalled");
    assertThat(stalledQueue).isNotNull();
    Job job = awaitJob(stalledQueue.add("slow-job", "{}"));

    listenerBean.awaitEvent("stalled", job.getId());
    assertThat(listenerBean.firstEvent("stalled", job.getId()).jobId).isEqualTo(job.getId());
  }

  private static Job awaitJob(CompletionStage<Job> stage) throws Exception {
    return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  private static io.github.taskforcesh.bullmq.model.JobData awaitData(
      CompletionStage<io.github.taskforcesh.bullmq.model.JobData> stage) throws Exception {
    return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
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
  static class TestConfig {

    @Bean
    WorkerBean workerBean() {
      return new WorkerBean();
    }

    @Bean
    ListenerBean listenerBean() {
      return new ListenerBean();
    }
  }

  public static class Payload {
    private String to;
    private int count;

    public String getTo() {
      return to;
    }

    public void setTo(String to) {
      this.to = to;
    }

    public int getCount() {
      return count;
    }

    public void setCount(int count) {
      this.count = count;
    }
  }

  record Captured(
      String data,
      String jobId,
      String jobName,
      String queueName,
      boolean tokenCancelled,
      Job jobData,
      Map<String, Object> map,
      Payload payload) {}

  public static class WorkerBean {

    private final Map<String, Captured> captured = new ConcurrentHashMap<>();
    private final Map<String, String> voidData = new ConcurrentHashMap<>();
    private final Map<String, Boolean> voidInvoked = new ConcurrentHashMap<>();
    private final AtomicInteger sequence = new AtomicInteger();

    void reset() {
      captured.clear();
      voidData.clear();
      voidInvoked.clear();
    }

    @BullWorker(
        queue = "worker-all",
        concurrency = 2,
        lockDuration = 20000,
        lockRenewalInterval = 5000,
        stalledInterval = 1000,
        maxStalledCount = 3,
        skipStalledCheck = true)
    public String processAll(
        @JobData String data,
        @JobId String jobId,
        @JobName String jobName,
        @QueueName String queueName,
        CancellationToken token,
        Job job,
        Map<String, Object> map,
        Payload payload) {
      captured.put(
          jobId,
          new Captured(
              data, jobId, jobName, queueName, token.isCancellationRequested(), job, map, payload));
      return "processed:" + jobId;
    }

    @BullWorker(queue = "worker-void")
    public void processVoid(String data, @JobId String jobId) {
      voidData.put(jobId, data);
      voidInvoked.put(jobId, true);
    }

    @BullWorker(
        queue = "worker-stage",
        limiterMax = 5,
        limiterDuration = 1000,
        limiterGroupKey = "stage-group")
    public CompletionStage<String> processStage(@JobData Payload payload) {
      return CompletableFuture.supplyAsync(() -> "async:" + payload.getTo());
    }

    @BullWorker(queue = "worker-error")
    public String processError(Job job) {
      throw new IllegalStateException("boom:" + job.getName());
    }

    @BullWorker(queue = "listeners")
    public String processListenerJob(Job job) {
      if ("fail".equals(job.getName())) {
        throw new IllegalStateException("listener failure");
      }
      return "ok:" + job.getId();
    }

    @BullWorker(queue = "stalled", concurrency = 1, lockDuration = 250, stalledInterval = 100)
    public String processStalled(Job job) {
      try {
        Thread.sleep(1500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return "slow";
    }

    Captured awaitCaptured(String jobId) throws Exception {
      long deadline = System.currentTimeMillis() + 10_000;
      while (System.currentTimeMillis() < deadline) {
        Captured value = captured.get(jobId);
        if (value != null) {
          return value;
        }
        Thread.sleep(25);
      }
      throw new AssertionError("Worker was not invoked for job " + jobId);
    }

    void awaitVoidInvocation(String jobId) throws Exception {
      long deadline = System.currentTimeMillis() + 10_000;
      while (System.currentTimeMillis() < deadline) {
        if (Boolean.TRUE.equals(voidInvoked.get(jobId))) {
          return;
        }
        Thread.sleep(25);
      }
      throw new AssertionError("Void worker was not invoked for job " + jobId);
    }

    String voidData(String jobId) {
      return voidData.get(jobId);
    }
  }

  public static class ListenerBean {

    private final Map<String, List<EventEntry>> byEvent = new ConcurrentHashMap<>();
    private final Map<String, String> addedQueue = new ConcurrentHashMap<>();
    private final Map<String, String> completedName = new ConcurrentHashMap<>();
    private final Map<String, String> completedData = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> completedMap = new ConcurrentHashMap<>();
    private final Map<String, String> completedQueue = new ConcurrentHashMap<>();
    private final Map<String, String> delayedName = new ConcurrentHashMap<>();
    private final Map<String, Payload> delayedPayload = new ConcurrentHashMap<>();
    private final List<String> failedIds = new CopyOnWriteArrayList<>();
    private final List<String> completedOnlyIds = new CopyOnWriteArrayList<>();
    private final List<String> startFromBeginningIds = new CopyOnWriteArrayList<>();
    private final Map<String, List<String>> catchAll = new ConcurrentHashMap<>();

    void reset() {
      byEvent.clear();
      addedQueue.clear();
      completedName.clear();
      completedData.clear();
      completedMap.clear();
      completedQueue.clear();
      delayedName.clear();
      delayedPayload.clear();
      failedIds.clear();
      completedOnlyIds.clear();
      startFromBeginningIds.clear();
      catchAll.clear();
    }

    @OnAdded(queue = "listeners")
    public void onAdded(EventEntry event, @JobId String jobId, @QueueName String queueName) {
      record(event);
      addedQueue.put(jobId, queueName);
    }

    @OnWaiting(queue = "listeners")
    public void onWaiting(String jobId) {
      record(EventEntry.builder().event("waiting").jobId(jobId).build());
    }

    @OnActive(queue = "listeners")
    public void onActive(@JobId String jobId) {
      record(EventEntry.builder().event("active").jobId(jobId).build());
    }

    @OnDelayed(queue = "listeners")
    public void onDelayed(
        EventEntry event, @JobId String jobId, @JobName String jobName, @JobData Payload payload) {
      record(event);
      delayedName.put(jobId, jobName);
      delayedPayload.put(jobId, payload);
    }

    @OnCompleted(queue = "listeners")
    public void onCompleted(
        EventEntry event,
        @JobId String jobId,
        @JobName String jobName,
        @QueueName String queueName,
        @JobData String data,
        Map<String, Object> map) {
      record(event);
      completedName.put(jobId, jobName);
      completedData.put(jobId, data);
      completedMap.put(jobId, map);
      completedQueue.put(jobId, queueName);
    }

    @OnFailed(queue = "listeners")
    public void onFailed(EventEntry event, @JobId String jobId) {
      record(event);
      failedIds.add(jobId);
    }

    @OnStalled(queue = "stalled")
    public void onStalled(EventEntry event, @JobId String jobId) {
      record(event);
    }

    @BullListener(
        queue = "listeners",
        events = {"completed"})
    public void completedOnly(EventEntry event) {
      if (event.jobId != null) {
        completedOnlyIds.add(event.jobId);
      }
    }

    @BullListener(
        queue = "listeners",
        events = {"completed"},
        startFromBeginning = true)
    public void completedFromBeginning(EventEntry event) {
      if (event.jobId != null) {
        startFromBeginningIds.add(event.jobId);
      }
    }

    @BullListener(queue = "listeners")
    public void catchAll(EventEntry event) {
      if (event.jobId != null) {
        catchAll.computeIfAbsent(event.jobId, key -> new CopyOnWriteArrayList<>()).add(event.event);
      }
    }

    private void record(EventEntry event) {
      if (event.event == null) {
        return;
      }
      byEvent.computeIfAbsent(event.event, key -> new CopyOnWriteArrayList<>()).add(event);
    }

    void awaitEvent(String event, String jobId) throws Exception {
      long deadline = System.currentTimeMillis() + 10_000;
      while (System.currentTimeMillis() < deadline) {
        if (firstEvent(event, jobId) != null) {
          return;
        }
        Thread.sleep(25);
      }
      throw new AssertionError("Event " + event + " not received for job " + jobId);
    }

    EventEntry firstEvent(String event, String jobId) {
      List<EventEntry> entries = byEvent.get(event);
      if (entries == null) {
        return null;
      }
      return entries.stream().filter(entry -> jobId.equals(entry.jobId)).findFirst().orElse(null);
    }

    String addedQueue(String jobId) {
      return addedQueue.get(jobId);
    }

    String completedName(String jobId) {
      return completedName.get(jobId);
    }

    String completedData(String jobId) {
      return completedData.get(jobId);
    }

    Map<String, Object> completedMap(String jobId) {
      return completedMap.get(jobId);
    }

    String completedQueue(String jobId) {
      return completedQueue.get(jobId);
    }

    String delayedName(String jobId) {
      return delayedName.get(jobId);
    }

    Payload delayedPayload(String jobId) {
      return delayedPayload.get(jobId);
    }

    List<String> failedIds() {
      return failedIds;
    }

    List<String> completedOnlyIds() {
      return completedOnlyIds;
    }

    List<String> startFromBeginningIds() {
      return startFromBeginningIds;
    }

    List<String> catchAllEventTypes(String jobId) {
      return catchAll.getOrDefault(jobId, List.of());
    }

    void awaitCatchAllContains(String jobId, String... expected) throws Exception {
      long deadline = System.currentTimeMillis() + 10_000;
      while (System.currentTimeMillis() < deadline) {
        List<String> events = catchAllEventTypes(jobId);
        if (events.containsAll(List.of(expected))) {
          return;
        }
        Thread.sleep(25);
      }
      throw new AssertionError(
          "Catch-all listener did not receive " + List.of(expected) + " for job " + jobId);
    }

    void awaitContains(List<String> values, String expected) throws Exception {
      long deadline = System.currentTimeMillis() + 10_000;
      while (System.currentTimeMillis() < deadline) {
        if (values.contains(expected)) {
          return;
        }
        Thread.sleep(25);
      }
      throw new AssertionError("List did not contain " + expected);
    }
  }
}
