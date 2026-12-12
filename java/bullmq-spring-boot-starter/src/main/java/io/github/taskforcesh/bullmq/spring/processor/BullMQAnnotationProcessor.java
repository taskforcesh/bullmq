package io.github.taskforcesh.bullmq.spring.processor;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.QueueEvents;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.model.EventEntry;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;
import io.github.taskforcesh.bullmq.spring.annotation.BullListener;
import io.github.taskforcesh.bullmq.spring.annotation.BullWorker;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.util.ReflectionUtils;

/**
 * BeanPostProcessor for handling @BullWorker and @BullListener annotations.
 * Automatically creates and starts Workers and QueueEvents based on annotated methods.
 */
@AutoConfiguration
@Configuration
public class BullMQAnnotationProcessor implements BeanPostProcessor, ApplicationContextAware {

    private ApplicationContext applicationContext;
    private final List<Worker> workers = new ArrayList<>();
    private final List<QueueEvents> queueEventsList = new ArrayList<>();

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) throws BeansException {
        this.applicationContext = applicationContext;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        Class<?> beanClass = bean.getClass();

        // Process @BullWorker methods
        ReflectionUtils.doWithMethods(beanClass, method -> {
            BullWorker workerAnnotation = AnnotationUtils.findAnnotation(method, BullWorker.class);
            if (workerAnnotation != null) {
                processWorkerAnnotation(bean, beanName, method, workerAnnotation);
            }
        });

        // Process @BullListener methods
        ReflectionUtils.doWithMethods(beanClass, method -> {
            BullListener listenerAnnotation = AnnotationUtils.findAnnotation(method, BullListener.class);
            if (listenerAnnotation != null) {
                processListenerAnnotation(bean, beanName, method, listenerAnnotation);
            }
        });

        return bean;
    }

    private void processWorkerAnnotation(Object bean, String beanName, Method method, BullWorker annotation) {
        String queueName = annotation.queue();
        Queue queue = getOrCreateQueue(queueName);

        // Build WorkerOptions from annotation
        WorkerOptions options = WorkerOptions.builder()
            .concurrency(annotation.concurrency())
            .lockDuration(annotation.lockDuration())
            .lockRenewalInterval(annotation.lockRenewalInterval())
            .stalledInterval(annotation.stalledInterval())
            .maxStalledCount(annotation.maxStalledCount())
            .skipStalledCheck(annotation.skipStalledCheck())
            .build();

        // Create processor function from method
        Function<Job, CompletionStage<String>> processor = job -> {
            try {
                Object result = method.invoke(bean, job);
                if (result instanceof CompletionStage) {
                    return (CompletionStage<String>) result;
                } else if (result instanceof CompletableFuture) {
                    return (CompletableFuture<String>) result;
                } else {
                    return CompletableFuture.completedFuture(result != null ? result.toString() : "");
                }
            } catch (Exception e) {
                return CompletableFuture.failedFuture(e);
            }
        };

        Worker worker = Worker.create(queue, processor, options);
        worker.start();
        workers.add(worker);

        System.out.println("Started BullWorker: " + beanName + "." + method.getName() + " on queue: " + queueName);
    }

    private void processListenerAnnotation(Object bean, String beanName, Method method, BullListener annotation) {
        String queueName = annotation.queue();
        Queue queue = getOrCreateQueue(queueName);

        QueueEvents queueEvents = queue.createQueueEvents();
        String[] events = annotation.events();

        if (events.length == 0) {
            // Listen to all events
            queueEvents.on(event -> {
                try {
                    method.invoke(bean, event);
                } catch (Exception e) {
                    System.err.println("Error in BullListener: " + e.getMessage());
                }
            });
        } else {
            // Listen to specific events
            for (String eventType : events) {
                queueEvents.on(eventType, event -> {
                    try {
                        method.invoke(bean, event);
                    } catch (Exception e) {
                        System.err.println("Error in BullListener: " + e.getMessage());
                    }
                });
            }
        }

        queueEvents.start();
        queueEventsList.add(queueEvents);

        System.out.println("Started BullListener: " + beanName + "." + method.getName() + " on queue: " + queueName);
    }

    private Queue getOrCreateQueue(String queueName) {
        Map<String, IQueueBackend> backendMap = applicationContext.getBean("bullMQBackendMap", Map.class);
        IQueueBackend backend = backendMap != null ? backendMap.get(queueName) : null;

        if (backend == null) {
            // Fallback to default backend
            backend = applicationContext.getBean(IQueueBackend.class);
        }

        return new Queue(backend, queueName);
    }

    /**
     * Stops all workers and queue events on shutdown.
     */
    public void stopAll() {
        for (Worker worker : workers) {
            if (worker.isRunning()) {
                worker.close(java.time.Duration.ofSeconds(30)).toCompletableFuture().join();
            }
        }
        for (QueueEvents qe : queueEventsList) {
            if (qe.isRunning()) {
                qe.close(java.time.Duration.ofSeconds(10)).toCompletableFuture().join();
            }
        }
    }
}