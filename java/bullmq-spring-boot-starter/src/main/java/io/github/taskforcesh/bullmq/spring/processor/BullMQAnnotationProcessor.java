package io.github.taskforcesh.bullmq.spring.processor;

import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.util.ReflectionUtils;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.model.EventEntry;
import io.github.taskforcesh.bullmq.opts.RateLimiterOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;
import io.github.taskforcesh.bullmq.spring.BullMQComponentFactory;
import io.github.taskforcesh.bullmq.spring.BullMQMdc;
import io.github.taskforcesh.bullmq.spring.BullMQProcessorDecorator;
import io.github.taskforcesh.bullmq.spring.CancellationToken;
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
import io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.BullMQMetricsBinder;
import io.github.taskforcesh.bullmq.spring.tracing.BullMQTracingAutoConfiguration.BullMQTracer;

/**
 * BeanPostProcessor for {@code @BullWorker}, {@code @BullListener} and {@code @On*} annotations.
 * Annotated methods are collected while beans initialize and workers/listeners are created once all
 * singletons are available, then started and stopped by the Spring lifecycle.
 */
public class BullMQAnnotationProcessor
    implements BeanPostProcessor, SmartInitializingSingleton, ApplicationContextAware {

  private static final Logger log = LoggerFactory.getLogger(BullMQAnnotationProcessor.class);

  private static final Map<Class<? extends Annotation>, String> EVENT_ANNOTATIONS =
      new LinkedHashMap<>();

  static {
    EVENT_ANNOTATIONS.put(OnAdded.class, "added");
    EVENT_ANNOTATIONS.put(OnCompleted.class, "completed");
    EVENT_ANNOTATIONS.put(OnFailed.class, "failed");
    EVENT_ANNOTATIONS.put(OnStalled.class, "stalled");
    EVENT_ANNOTATIONS.put(OnDelayed.class, "delayed");
    EVENT_ANNOTATIONS.put(OnActive.class, "active");
    EVENT_ANNOTATIONS.put(OnWaiting.class, "waiting");
  }

  private final List<WorkerMethod> workerMethods = new CopyOnWriteArrayList<>();
  private final List<ListenerMethod> listenerMethods = new CopyOnWriteArrayList<>();
  private final AtomicInteger sequence = new AtomicInteger();
  private final AtomicBoolean initialized = new AtomicBoolean(false);
  private ApplicationContext applicationContext;

  @Override
  public void setApplicationContext(ApplicationContext applicationContext) throws BeansException {
    this.applicationContext = applicationContext;
  }

  @Override
  public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
    if (bean == null) {
      return null;
    }
    Class<?> targetClass = AopUtils.getTargetClass(bean);
    if (targetClass == null) {
      return bean;
    }
    ReflectionUtils.doWithMethods(
        targetClass,
        method -> {
          if (method.isBridge() || method.isSynthetic()) {
            return;
          }
          BullWorker worker = AnnotationUtils.findAnnotation(method, BullWorker.class);
          if (worker != null) {
            workerMethods.add(new WorkerMethod(bean, beanName, method, worker));
          }
          BullListener listener = AnnotationUtils.findAnnotation(method, BullListener.class);
          if (listener != null) {
            listenerMethods.add(
                new ListenerMethod(
                    bean,
                    beanName,
                    method,
                    listener.queue(),
                    listener.events(),
                    listener.startFromBeginning()));
          }
          for (Map.Entry<Class<? extends Annotation>, String> entry :
              EVENT_ANNOTATIONS.entrySet()) {
            Annotation annotation = AnnotationUtils.findAnnotation(method, entry.getKey());
            if (annotation != null) {
              Object queue = AnnotationUtils.getValue(annotation, "queue");
              String queueName = queue != null ? queue.toString() : "default";
              listenerMethods.add(
                  new ListenerMethod(
                      bean, beanName, method, queueName, new String[] {entry.getValue()}, false));
            }
          }
        });
    return bean;
  }

  @Override
  public void afterSingletonsInstantiated() {
    if (!initialized.compareAndSet(false, true)) {
      return;
    }
    if (workerMethods.isEmpty() && listenerMethods.isEmpty()) {
      return;
    }
    if (!applicationContext.containsBean("bullMQComponentFactory")) {
      log.warn("BullMQ annotations found but BullMQ auto-configuration is not active");
      return;
    }

    BullMQComponentFactory factory =
        applicationContext.getBean("bullMQComponentFactory", BullMQComponentFactory.class);
    SmartLifecycleRegistry registry =
        applicationContext.getBeanProvider(SmartLifecycleRegistry.class).getIfAvailable();
    BullMQTracer tracer = applicationContext.getBeanProvider(BullMQTracer.class).getIfAvailable();
    BullMQMetricsBinder metrics =
        applicationContext.getBeanProvider(BullMQMetricsBinder.class).getIfAvailable();
    ObjectMapper mapper = applicationContext.getBeanProvider(ObjectMapper.class).getIfAvailable();
    if (mapper == null) {
      mapper = new ObjectMapper().findAndRegisterModules();
    }
    BullMQProcessorDecorator decorator = new BullMQProcessorDecorator(tracer, metrics);

    Map<String, Queue> queues =
        registry != null ? registry.getQueues() : getMapBean("bullMQQueues");
    Map<String, QueueEvents> queueEvents =
        registry != null
            ? registry.getQueueEvents()
            : this.<QueueEvents>getMapBean("bullMQQueueEvents");

    for (WorkerMethod definition : workerMethods) {
      registerWorker(definition, factory, registry, queues, queueEvents, decorator, mapper);
    }
    for (ListenerMethod definition : listenerMethods) {
      registerListener(definition, factory, registry, queues, queueEvents, mapper);
    }
  }

  private void registerWorker(
      WorkerMethod definition,
      BullMQComponentFactory factory,
      SmartLifecycleRegistry registry,
      Map<String, Queue> queues,
      Map<String, QueueEvents> queueEvents,
      BullMQProcessorDecorator decorator,
      ObjectMapper mapper) {
    BullWorker annotation = definition.annotation();
    String queueName = annotation.queue() == null ? "default" : annotation.queue();
    Queue queue = ensureQueue(queueName, factory, registry, queues, queueEvents);

    WorkerOptions.Builder builder = factory.workerOptionsBuilder(queueName);
    if (annotation.concurrency() > 0) {
      builder.concurrency(annotation.concurrency());
    }
    if (annotation.lockDuration() > 0) {
      builder.lockDuration(annotation.lockDuration());
    }
    if (annotation.lockRenewalInterval() > 0) {
      builder.lockRenewalInterval(annotation.lockRenewalInterval());
    }
    if (annotation.stalledInterval() > 0) {
      builder.stalledInterval(annotation.stalledInterval());
    }
    if (annotation.maxStalledCount() >= 0) {
      builder.maxStalledCount(annotation.maxStalledCount());
    }
    if (annotation.skipStalledCheck()) {
      builder.skipStalledCheck(true);
    }
    if (annotation.limiterMax() > 0 && annotation.limiterDuration() > 0) {
      builder.limiter(
          RateLimiterOptions.builder()
              .max(annotation.limiterMax())
              .duration(annotation.limiterDuration())
              .groupKey(
                  annotation.limiterGroupKey() == null || annotation.limiterGroupKey().isEmpty()
                      ? null
                      : annotation.limiterGroupKey())
              .build());
    }
    WorkerOptions options = builder.build();

    String workerId =
        definition.beanName()
            + "."
            + definition.method().getName()
            + "#"
            + sequence.incrementAndGet();
    CancellationToken token = new CancellationToken();
    Function<Job, CompletionStage<String>> processor =
        job -> invokeWorker(definition, job, token, queueName, workerId, mapper);
    Function<Job, CompletionStage<String>> decorated =
        decorator.decorate(queueName, workerId, processor);

    Worker worker = Worker.create(queue, decorated, options);
    worker.setErrorHandler(error -> log.error("BullMQ worker error on queue {}", queueName, error));
    if (registry != null) {
      registry.registerWorker(workerId, queueName, worker, token);
    } else {
      worker.start();
    }
    log.info(
        "Registered BullWorker {}.{} on queue {} (workerId={})",
        definition.beanName(),
        definition.method().getName(),
        queueName,
        workerId);
  }

  private void registerListener(
      ListenerMethod definition,
      BullMQComponentFactory factory,
      SmartLifecycleRegistry registry,
      Map<String, Queue> queues,
      Map<String, QueueEvents> queueEvents,
      ObjectMapper mapper) {
    String queueName = definition.queue() == null ? "default" : definition.queue();
    Queue queue = ensureQueue(queueName, factory, registry, queues, queueEvents);
    QueueEvents events = queueEvents.get(queueName);
    if (events == null && registry != null) {
      events = registry.getQueueEvents(queueName);
    }
    if (definition.startFromBeginning()) {
      QueueEvents fromBeginning = factory.createQueueEvents(queue, "0-0");
      if (registry != null) {
        registry.registerExtraQueueEvents(queueName, fromBeginning);
      } else if (!fromBeginning.isRunning()) {
        fromBeginning.start();
      }
      events = fromBeginning;
    }
    if (events == null) {
      log.warn(
          "Could not register BullMQ listener {}.{}: no QueueEvents for queue {}",
          definition.beanName(),
          definition.method().getName(),
          queueName);
      return;
    }
    String listenerId = definition.beanName() + "." + definition.method().getName();
    Queue targetQueue = queue;
    java.util.function.Consumer<EventEntry> consumer =
        event -> invokeListener(definition, event, targetQueue, queueName, listenerId, mapper);
    String[] eventTypes = definition.events();
    if (eventTypes == null || eventTypes.length == 0) {
      events.on(consumer);
    } else {
      for (String eventType : eventTypes) {
        events.on(eventType, consumer);
      }
    }
    log.info(
        "Registered BullListener {}.{} on queue {}",
        definition.beanName(),
        definition.method().getName(),
        queueName);
  }

  private Queue ensureQueue(
      String queueName,
      BullMQComponentFactory factory,
      SmartLifecycleRegistry registry,
      Map<String, Queue> queues,
      Map<String, QueueEvents> queueEvents) {
    Queue queue = queues.get(queueName);
    if (queue == null && registry != null) {
      queue = registry.getQueue(queueName);
    }
    if (queue == null) {
      IQueueBackend backend = factory.createBackend(queueName);
      queue = factory.createQueue(queueName, backend);
      queue.connect();
      if (registry != null) {
        registry.registerQueue(queueName, queue, backend);
      } else {
        queues.put(queueName, queue);
      }
    }
    ensureQueueEvents(queueName, queue, factory, registry, queueEvents);
    return queue;
  }

  private QueueEvents ensureQueueEvents(
      String queueName,
      Queue queue,
      BullMQComponentFactory factory,
      SmartLifecycleRegistry registry,
      Map<String, QueueEvents> queueEvents) {
    QueueEvents events = queueEvents.get(queueName);
    if (events == null && registry != null) {
      events = registry.getQueueEvents(queueName);
    }
    if (events == null) {
      events = factory.createQueueEvents(queue);
      if (registry != null) {
        registry.registerQueueEvents(queueName, events);
      } else {
        queueEvents.put(queueName, events);
        if (!events.isRunning()) {
          events.start();
        }
      }
    }
    return events;
  }

  private CompletionStage<String> invokeWorker(
      WorkerMethod definition,
      Job job,
      CancellationToken token,
      String queueName,
      String workerId,
      ObjectMapper mapper) {
    try {
      Object[] arguments =
          resolveWorkerArguments(definition.method(), job, token, queueName, mapper);
      ReflectionUtils.makeAccessible(definition.method());
      Method invocable =
          AopUtils.selectInvocableMethod(definition.method(), definition.bean().getClass());
      Object result = invocable.invoke(definition.bean(), arguments);
      if (result instanceof CompletionStage<?> stage) {
        return stage.thenApply(value -> value == null ? "" : String.valueOf(value));
      }
      return CompletableFuture.completedFuture(result == null ? "" : String.valueOf(result));
    } catch (InvocationTargetException e) {
      Throwable target = e.getTargetException() != null ? e.getTargetException() : e;
      log.debug(
          "BullWorker {}.{} threw on queue {} job {}",
          definition.beanName(),
          definition.method().getName(),
          queueName,
          job != null ? job.getId() : null,
          target);
      return CompletableFuture.failedFuture(target);
    } catch (Throwable t) {
      log.debug(
          "Failed to invoke BullWorker {}.{} on queue {} job {}",
          definition.beanName(),
          definition.method().getName(),
          queueName,
          job != null ? job.getId() : null,
          t);
      return CompletableFuture.failedFuture(t);
    }
  }

  private Object[] resolveWorkerArguments(
      Method method, Job job, CancellationToken token, String queueName, ObjectMapper mapper) {
    Parameter[] parameters = method.getParameters();
    Object[] arguments = new Object[parameters.length];
    for (int i = 0; i < parameters.length; i++) {
      Parameter parameter = parameters[i];
      Class<?> type = parameter.getType();
      if (parameter.isAnnotationPresent(JobId.class)) {
        arguments[i] = job.getId();
      } else if (parameter.isAnnotationPresent(JobName.class)) {
        arguments[i] = job.getName();
      } else if (parameter.isAnnotationPresent(QueueName.class)) {
        arguments[i] = queueName;
      } else if (parameter.isAnnotationPresent(JobData.class)) {
        arguments[i] = convertData(job.getDataString(), type, mapper);
      } else if (CancellationToken.class.isAssignableFrom(type)) {
        arguments[i] = token;
      } else if (Job.class.isAssignableFrom(type)) {
        arguments[i] = job;
      } else if (String.class.equals(type)) {
        arguments[i] = job.getDataString();
      } else if (Map.class.isAssignableFrom(type)) {
        arguments[i] = parseMap(job.getDataString(), mapper);
      } else {
        arguments[i] = convertData(job.getDataString(), type, mapper);
      }
    }
    return arguments;
  }

  private void invokeListener(
      ListenerMethod definition,
      EventEntry event,
      Queue queue,
      String queueName,
      String listenerId,
      ObjectMapper mapper) {
    int attempt = Math.max(1, event.attemptsMade);
    try (BullMQMdc.Scope ignored = BullMQMdc.open(queueName, event.jobId, listenerId, attempt)) {
      EventPayload payload = resolveEventPayload(definition.method(), event, queue);
      Object[] arguments =
          resolveListenerArguments(definition.method(), event, payload, queueName, mapper);
      ReflectionUtils.makeAccessible(definition.method());
      Method invocable =
          AopUtils.selectInvocableMethod(definition.method(), definition.bean().getClass());
      invocable.invoke(definition.bean(), arguments);
    } catch (InvocationTargetException e) {
      Throwable target = e.getTargetException() != null ? e.getTargetException() : e;
      log.error(
          "BullMQ listener {}.{} failed for event {} on queue {}",
          definition.beanName(),
          definition.method().getName(),
          event.event,
          queueName,
          target);
    } catch (Throwable t) {
      log.error(
          "BullMQ listener {}.{} could not be invoked for event {} on queue {}",
          definition.beanName(),
          definition.method().getName(),
          event.event,
          queueName,
          t);
    }
  }

  private EventPayload resolveEventPayload(Method method, EventEntry event, Queue queue) {
    String data = event.jobData;
    String name = event.jobName;
    boolean needsData = false;
    boolean needsName = false;
    for (Parameter parameter : method.getParameters()) {
      Class<?> type = parameter.getType();
      if (parameter.isAnnotationPresent(JobName.class)) {
        needsName = true;
      } else if (parameter.isAnnotationPresent(JobData.class)) {
        needsData = true;
      } else if (!parameter.isAnnotationPresent(JobId.class)
          && !parameter.isAnnotationPresent(QueueName.class)
          && !EventEntry.class.isAssignableFrom(type)
          && !String.class.equals(type)) {
        needsData = true;
      }
    }
    if ((needsData && data == null) || (needsName && name == null)) {
      io.github.taskforcesh.bullmq.model.JobData stored = fetchJob(event.jobId, queue);
      if (stored != null) {
        if (data == null) {
          data = stored.data;
        }
        if (name == null) {
          name = stored.name;
        }
      }
    }
    return new EventPayload(data, name);
  }

  private io.github.taskforcesh.bullmq.model.JobData fetchJob(String jobId, Queue queue) {
    if (jobId == null || queue == null) {
      return null;
    }
    try {
      CompletionStage<io.github.taskforcesh.bullmq.model.JobData> stage = queue.getJob(jobId);
      if (stage == null) {
        return null;
      }
      return stage.toCompletableFuture().get(2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.debug(
          "Interrupted while loading job {} for event payload on queue {}",
          jobId,
          queue.getName(),
          e);
      return null;
    } catch (TimeoutException e) {
      log.warn(
          "Timed out loading job {} for event payload on queue {} after 2s",
          jobId,
          queue.getName());
      return null;
    } catch (Exception e) {
      log.debug("Could not load job {} for event payload on queue {}", jobId, queue.getName(), e);
      return null;
    }
  }

  private Object[] resolveListenerArguments(
      Method method,
      EventEntry event,
      EventPayload payload,
      String queueName,
      ObjectMapper mapper) {
    Parameter[] parameters = method.getParameters();
    Object[] arguments = new Object[parameters.length];
    for (int i = 0; i < parameters.length; i++) {
      Parameter parameter = parameters[i];
      Class<?> type = parameter.getType();
      if (EventEntry.class.isAssignableFrom(type)) {
        arguments[i] = event;
      } else if (parameter.isAnnotationPresent(QueueName.class)) {
        arguments[i] = queueName;
      } else if (parameter.isAnnotationPresent(JobId.class)) {
        arguments[i] = event.jobId;
      } else if (parameter.isAnnotationPresent(JobName.class)) {
        arguments[i] = payload.name();
      } else if (parameter.isAnnotationPresent(JobData.class)) {
        arguments[i] = convertData(payload.data(), type, mapper);
      } else if (String.class.equals(type)) {
        arguments[i] = event.jobId;
      } else if (Map.class.isAssignableFrom(type)) {
        arguments[i] = parseMap(payload.data(), mapper);
      } else {
        arguments[i] = convertData(payload.data(), type, mapper);
      }
    }
    return arguments;
  }

  private Object convertData(String data, Class<?> type, ObjectMapper mapper) {
    if (String.class.equals(type)) {
      return data;
    }
    if (data == null || data.isEmpty()) {
      return null;
    }
    try {
      return mapper.readValue(data, type);
    } catch (Exception e) {
      throw new IllegalArgumentException(
          "Cannot deserialize BullMQ job data into " + type.getName(), e);
    }
  }

  private Map<String, Object> parseMap(String data, ObjectMapper mapper) {
    if (data == null || data.isEmpty()) {
      return new LinkedHashMap<>();
    }
    try {
      return mapper.readValue(data, new TypeReference<Map<String, Object>>() {});
    } catch (Exception e) {
      throw new IllegalArgumentException("Cannot deserialize BullMQ job data into a Map", e);
    }
  }

  @SuppressWarnings("unchecked")
  private <T> Map<String, T> getMapBean(String name) {
    if (applicationContext.containsBean(name)) {
      Object bean = applicationContext.getBean(name);
      if (bean instanceof Map<?, ?> map) {
        return (Map<String, T>) map;
      }
    }
    return new LinkedHashMap<>();
  }

  private record WorkerMethod(Object bean, String beanName, Method method, BullWorker annotation) {}

  private record ListenerMethod(
      Object bean,
      String beanName,
      Method method,
      String queue,
      String[] events,
      boolean startFromBeginning) {}

  private record EventPayload(String data, String name) {}
}
