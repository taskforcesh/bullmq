package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.model.EventEntry;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;
import io.github.taskforcesh.bullmq.spring.annotation.BullListener;
import io.github.taskforcesh.bullmq.spring.annotation.BullWorker;
import io.github.taskforcesh.bullmq.spring.annotation.JobData;
import io.github.taskforcesh.bullmq.spring.annotation.JobId;
import io.github.taskforcesh.bullmq.spring.annotation.JobName;
import io.github.taskforcesh.bullmq.spring.annotation.OnAdded;
import io.github.taskforcesh.bullmq.spring.annotation.OnCompleted;
import io.github.taskforcesh.bullmq.spring.annotation.QueueName;
import io.github.taskforcesh.bullmq.spring.lifecycle.SmartLifecycleRegistry;
import io.github.taskforcesh.bullmq.spring.processor.BullMQAnnotationProcessor;

class BullMQAnnotationProcessorTest {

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

  public static class NoRegistryListenerBean {
    final List<String> calls = new CopyOnWriteArrayList<>();

    @OnAdded(queue = "created")
    public void added(
        EventEntry event,
        @JobId String jobId,
        @QueueName String queueName,
        @JobName String jobName,
        @JobData String data,
        Map<String, Object> map,
        Payload payload,
        String rawId) {
      calls.add(
          "added:"
              + jobId
              + ":"
              + queueName
              + ":"
              + jobName
              + ":"
              + data
              + ":"
              + map.get("to")
              + ":"
              + payload.getTo()
              + ":"
              + rawId
              + ":"
              + event.event);
    }

    @BullListener(queue = "created")
    public void catchAll(EventEntry event) {
      calls.add("catch:" + event.event + ":" + event.jobId);
    }

    @BullListener(
        queue = "created",
        events = {"completed"},
        startFromBeginning = true)
    public void fromBeginning(
        @JobName String jobName, @JobData Payload payload, @JobData String data) {
      calls.add(
          "fromBeginning:"
              + jobName
              + ":"
              + (payload != null ? payload.getTo() : "null")
              + ":"
              + data);
    }

    @OnCompleted(queue = "created")
    public void failing(EventEntry event) {
      throw new IllegalStateException("listener-boom:" + event.jobId);
    }

    @BullListener(
        queue = "created",
        events = {"failed"})
    public void badPayload(@JobData Payload payload) {
      calls.add("badPayload:" + payload);
    }

    @BullListener(
        queue = "created",
        events = {"waiting"})
    public void mapListener(Map<String, Object> map, @JobData Payload payload) {
      calls.add("map:" + map.get("to") + ":" + payload.getTo());
    }

    @BullListener(
        queue = "created",
        events = {"delayed"})
    public void badMap(Map<String, Object> map) {
      calls.add("badMap:" + map);
    }
  }

  public static class RegistryBean {
    @BullWorker(
        queue = "q",
        concurrency = 3,
        lockDuration = 1000,
        lockRenewalInterval = 200,
        stalledInterval = 300,
        maxStalledCount = 2,
        skipStalledCheck = true,
        limiterMax = 2,
        limiterDuration = 100)
    public CompletionStage<String> stage(@JobData Payload payload) {
      return CompletableFuture.completedFuture(null);
    }

    @BullWorker(queue = "q", limiterMax = 2, limiterDuration = 100)
    public String limited(Job job) {
      return "ok:" + job.getId();
    }

    @BullWorker(queue = "q")
    public String bad(@JobData Payload payload) {
      return "bad";
    }

    @BullListener(queue = "q", startFromBeginning = true)
    public void fromBeginning(@JobId String jobId) {}

    @BullListener(
        queue = "q2",
        events = {"added"})
    public void q2Listener(EventEntry event) {}
  }

  @SuppressWarnings("unchecked")
  private static ApplicationContext context(
      BullMQComponentFactory factory, Map<Class<?>, Object> providerValues) {
    ApplicationContext context = mock(ApplicationContext.class);
    when(context.containsBean("bullMQComponentFactory")).thenReturn(true);
    when(context.getBean("bullMQComponentFactory", BullMQComponentFactory.class))
        .thenReturn(factory);
    when(context.getBeanProvider(any(Class.class)))
        .thenAnswer(
            invocation -> {
              Class<?> type = invocation.getArgument(0);
              ObjectProvider<Object> provider = mock(ObjectProvider.class);
              when(provider.getIfAvailable()).thenReturn(providerValues.get(type));
              return provider;
            });
    return context;
  }

  private static Map<String, List<Consumer<EventEntry>>> captureOn(
      QueueEvents events, Map<String, List<Consumer<EventEntry>>> consumers) {
    when(events.on(anyString(), any(Consumer.class)))
        .thenAnswer(
            invocation -> {
              String type = invocation.getArgument(0);
              Consumer<EventEntry> consumer = invocation.getArgument(1);
              consumers.computeIfAbsent(type, key -> new ArrayList<>()).add(consumer);
              return events;
            });
    when(events.on(any(Consumer.class)))
        .thenAnswer(
            invocation -> {
              Consumer<EventEntry> consumer = invocation.getArgument(0);
              consumers.computeIfAbsent("*", key -> new ArrayList<>()).add(consumer);
              return events;
            });
    return consumers;
  }

  private static void deliver(
      Map<String, List<Consumer<EventEntry>>> consumers, String type, EventEntry event) {
    for (Consumer<EventEntry> consumer : consumers.getOrDefault(type, List.of())) {
      consumer.accept(event);
    }
  }

  @Test
  void ignoresNullUnannotatedBeansAndMissingAutoConfiguration() {
    BullMQAnnotationProcessor processor = new BullMQAnnotationProcessor();
    ApplicationContext emptyContext = mock(ApplicationContext.class);
    processor.setApplicationContext(emptyContext);

    assertThat(processor.postProcessAfterInitialization(null, "null")).isNull();
    Object plain = new Object();
    assertThat(processor.postProcessAfterInitialization(plain, "plain")).isSameAs(plain);
    processor.afterSingletonsInstantiated();
    processor.afterSingletonsInstantiated();
    verify(emptyContext, never()).containsBean("bullMQComponentFactory");

    BullMQAnnotationProcessor noConfig = new BullMQAnnotationProcessor();
    ApplicationContext context = mock(ApplicationContext.class);
    when(context.containsBean("bullMQComponentFactory")).thenReturn(false);
    noConfig.setApplicationContext(context);
    NoRegistryListenerBean bean = new NoRegistryListenerBean();
    assertThat(noConfig.postProcessAfterInitialization(bean, "bean")).isSameAs(bean);
    noConfig.afterSingletonsInstantiated();
    noConfig.afterSingletonsInstantiated();
    verify(context, times(1)).containsBean("bullMQComponentFactory");
  }

  @Test
  void registersListenersWithoutRegistryAndDeliversEvents() {
    BullMQComponentFactory factory = mock(BullMQComponentFactory.class);
    IQueueBackend backend = mock(IQueueBackend.class);
    Queue queue = mock(Queue.class);
    QueueEvents events = mock(QueueEvents.class);
    QueueEvents fromBeginning = mock(QueueEvents.class);
    when(queue.getName()).thenReturn("created");
    when(factory.createBackend("created")).thenReturn(backend);
    when(factory.createQueue("created", backend)).thenReturn(queue);
    when(factory.createQueueEvents(queue)).thenReturn(events);
    when(factory.createQueueEvents(queue, "0-0")).thenReturn(fromBeginning);
    when(events.isRunning()).thenReturn(false);
    when(fromBeginning.isRunning()).thenReturn(false);
    when(queue.getJob("id2"))
        .thenReturn(
            CompletableFuture.completedFuture(
                io.github.taskforcesh.bullmq.model.JobData.builder()
                    .id("id2")
                    .name("stored-name")
                    .data("{\"to\":\"stored@example.com\",\"count\":7}")
                    .build()));
    when(queue.getJob("bad")).thenThrow(new RuntimeException("job load failed"));
    Map<String, List<Consumer<EventEntry>>> eventConsumers = captureOn(events, new HashMap<>());
    Map<String, List<Consumer<EventEntry>>> beginningConsumers =
        captureOn(fromBeginning, new HashMap<>());

    ApplicationContext context = mock(ApplicationContext.class);
    when(context.containsBean("bullMQComponentFactory")).thenReturn(true);
    when(context.getBean("bullMQComponentFactory", BullMQComponentFactory.class))
        .thenReturn(factory);
    when(context.getBeanProvider(any(Class.class)))
        .thenAnswer(
            invocation -> {
              Class<?> type = invocation.getArgument(0);
              ObjectProvider<Object> provider = mock(ObjectProvider.class);
              when(provider.getIfAvailable())
                  .thenReturn(type == ObjectMapper.class ? new ObjectMapper() : null);
              return provider;
            });
    when(context.containsBean("bullMQQueues")).thenReturn(false);
    when(context.containsBean("bullMQQueueEvents")).thenReturn(false);

    NoRegistryListenerBean bean = new NoRegistryListenerBean();
    BullMQAnnotationProcessor processor = new BullMQAnnotationProcessor();
    processor.setApplicationContext(context);
    processor.postProcessAfterInitialization(bean, "listenerBean");
    processor.afterSingletonsInstantiated();

    assertThat(eventConsumers)
        .containsKeys("added", "*", "completed", "failed", "waiting", "delayed");
    assertThat(beginningConsumers).containsKey("completed");

    EventEntry addedEvent =
        EventEntry.builder()
            .event("added")
            .jobId("id1")
            .jobName("job-name")
            .jobData("{\"to\":\"a@example.com\",\"count\":2}")
            .attemptsMade(0)
            .build();
    deliver(eventConsumers, "added", addedEvent);
    deliver(eventConsumers, "*", addedEvent);
    assertThat(bean.calls).anyMatch(call -> call.startsWith("added:id1:created:job-name:"));
    assertThat(bean.calls).contains("catch:added:id1");

    EventEntry fromBeginningEvent =
        EventEntry.builder().event("completed").jobId("id2").attemptsMade(2).build();
    deliver(beginningConsumers, "completed", fromBeginningEvent);
    assertThat(bean.calls)
        .contains(
            "fromBeginning:stored-name:stored@example.com:{\"to\":\"stored@example.com\",\"count\":7}");

    deliver(
        beginningConsumers,
        "completed",
        EventEntry.builder().event("completed").jobId("bad").build());
    deliver(
        beginningConsumers,
        "completed",
        EventEntry.builder().event("completed").jobId(null).build());

    deliver(
        eventConsumers,
        "completed",
        EventEntry.builder().event("completed").jobId("failing").build());

    deliver(
        eventConsumers,
        "failed",
        EventEntry.builder().event("failed").jobId("bad-json").jobData("not-json").build());

    EventEntry waitingEvent =
        EventEntry.builder()
            .event("waiting")
            .jobId("waiting-id")
            .jobData("{\"to\":\"map@example.com\",\"count\":3}")
            .build();
    deliver(eventConsumers, "waiting", waitingEvent);
    assertThat(bean.calls).contains("map:map@example.com:map@example.com");

    deliver(
        eventConsumers,
        "delayed",
        EventEntry.builder().event("delayed").jobId("bad-map").jobData("not-json").build());

    // Events that already carry name/data do not require a job lookup.
    verify(queue, never()).getJob("id1");
    verify(queue, never()).getJob("bad-json");
    verify(queue, never()).getJob("waiting-id");
    verify(queue, never()).getJob("bad-map");
    verify(queue).getJob("id2");
  }

  @Test
  void registersWorkersAndListenersWithRegistry() throws Exception {
    BullMQComponentFactory factory = mock(BullMQComponentFactory.class);
    when(factory.workerOptionsBuilder(anyString()))
        .thenAnswer(invocation -> WorkerOptions.builder());
    Queue queue = mock(Queue.class);
    when(queue.getName()).thenReturn("q");
    Queue queue2 = mock(Queue.class);
    when(queue2.getName()).thenReturn("q2");
    QueueEvents events = mock(QueueEvents.class);
    QueueEvents fromBeginning = mock(QueueEvents.class);
    QueueEvents events2 = mock(QueueEvents.class);
    when(factory.createQueueEvents(queue, "0-0")).thenReturn(fromBeginning);
    when(factory.createQueueEvents(queue2)).thenReturn(events2);
    when(events2.isRunning()).thenReturn(false);

    Map<String, Queue> queues = new LinkedHashMap<>();
    queues.put("q", queue);
    queues.put("q2", queue2);
    Map<String, QueueEvents> queueEvents = new LinkedHashMap<>();
    queueEvents.put("q", events);

    SmartLifecycleRegistry registry = mock(SmartLifecycleRegistry.class);
    when(registry.getQueues()).thenReturn(queues);
    when(registry.getQueueEvents()).thenReturn(queueEvents);
    when(registry.getQueue("q")).thenReturn(queue);
    when(registry.getQueue("q2")).thenReturn(queue2);
    when(registry.getQueueEvents("q")).thenReturn(events);
    when(registry.getQueueEvents("q2")).thenReturn(null);

    ApplicationContext context = mock(ApplicationContext.class);
    when(context.containsBean("bullMQComponentFactory")).thenReturn(true);
    when(context.getBean("bullMQComponentFactory", BullMQComponentFactory.class))
        .thenReturn(factory);
    when(context.getBeanProvider(any(Class.class)))
        .thenAnswer(
            invocation -> {
              Class<?> type = invocation.getArgument(0);
              ObjectProvider<Object> provider = mock(ObjectProvider.class);
              if (type == SmartLifecycleRegistry.class) {
                when(provider.getIfAvailable()).thenReturn(registry);
              } else if (type == ObjectMapper.class) {
                when(provider.getIfAvailable()).thenReturn(new ObjectMapper());
              } else {
                when(provider.getIfAvailable()).thenReturn(null);
              }
              return provider;
            });

    RegistryBean bean = new RegistryBean();
    BullMQAnnotationProcessor processor = new BullMQAnnotationProcessor();
    processor.setApplicationContext(context);
    processor.postProcessAfterInitialization(bean, "registryBean");

    Worker worker = mock(Worker.class);
    List<Function<Job, CompletionStage<String>>> processors = new ArrayList<>();
    try (MockedStatic<Worker> workers = mockStatic(Worker.class)) {
      workers
          .when(() -> Worker.create(any(), any(), any()))
          .thenAnswer(
              invocation -> {
                processors.add(invocation.getArgument(1));
                return worker;
              });
      processor.afterSingletonsInstantiated();
    }

    assertThat(processors).hasSize(3);
    verify(registry, times(3)).registerWorker(anyString(), anyString(), any(), any());
    verify(registry).registerExtraQueueEvents("q", fromBeginning);
    verify(registry).registerQueueEvents("q2", events2);

    Job validJob = mock(Job.class);
    when(validJob.getId()).thenReturn("id");
    when(validJob.getName()).thenReturn("name");
    when(validJob.getDataString()).thenReturn("{\"to\":\"x@example.com\",\"count\":1}");
    when(validJob.attemptsMade()).thenReturn(0);

    List<String> results = new ArrayList<>();
    for (Function<Job, CompletionStage<String>> jobProcessor : processors) {
      results.add(jobProcessor.apply(validJob).toCompletableFuture().get(5, TimeUnit.SECONDS));
    }
    assertThat(results).containsExactlyInAnyOrder("", "ok:id", "bad");

    Job invalidJob = mock(Job.class);
    when(invalidJob.getId()).thenReturn("bad");
    when(invalidJob.getName()).thenReturn("bad");
    when(invalidJob.getDataString()).thenReturn("not-json");
    when(invalidJob.attemptsMade()).thenReturn(0);
    int failures = 0;
    for (Function<Job, CompletionStage<String>> jobProcessor : processors) {
      if (jobProcessor.apply(invalidJob).toCompletableFuture().isCompletedExceptionally()) {
        failures++;
      }
    }
    assertThat(failures).isEqualTo(2);
  }
}
