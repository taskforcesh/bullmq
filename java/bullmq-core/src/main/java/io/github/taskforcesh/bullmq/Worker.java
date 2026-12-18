package io.github.taskforcesh.bullmq;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.taskforcesh.bullmq.backend.ExtendLocksOptions;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.MoveStalledJobsOptions;
import io.github.taskforcesh.bullmq.backend.MoveToActiveOptions;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.MoveToFinishedResult;
import io.github.taskforcesh.bullmq.model.NextJobData;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Worker for processing jobs from a queue with concurrency, retries, backoff and lock renewal. */
public final class Worker {

  private final Queue queue;
  private final Function<Job, CompletionStage<String>> processor;
  private final WorkerOptions options;
  private final IQueueBackend backend;

  private final AtomicBoolean running = new AtomicBoolean(false);
  private final AtomicBoolean closing = new AtomicBoolean(false);
  private final AtomicLong activeJobs = new AtomicLong(0);
  private final ConcurrentHashMap<String, String> activeTokens = new ConcurrentHashMap<>();
  private final Semaphore slots;

  private final ExecutorService fetchExecutor;
  private final ExecutorService jobExecutor;
  private final ScheduledExecutorService scheduler;
  private final List<CompletableFuture<Void>> runningTasks = new CopyOnWriteArrayList<>();

  private ScheduledFuture<?> stalledCheckFuture;
  private ScheduledFuture<?> lockRenewalFuture;

  private volatile Consumer<Throwable> errorHandler = Throwable::printStackTrace;

  Worker(Queue queue, Function<Job, CompletionStage<String>> processor, WorkerOptions options) {
    this.queue = queue;
    this.processor = processor;
    this.options = options;
    this.backend = queue.getBackend();

    int concurrency = Math.max(1, options.concurrency);
    this.slots = new Semaphore(concurrency, true);
    this.fetchExecutor = singleThreadExecutor("bullmq-worker-fetch-" + queue.getName());
    this.jobExecutor = createExecutor(concurrency);
    this.scheduler =
        Executors.newScheduledThreadPool(
            2,
            r -> {
              Thread t = new Thread(r, "bullmq-worker-scheduler-" + queue.getName());
              t.setDaemon(true);
              return t;
            });
  }

  private static ExecutorService singleThreadExecutor(String name) {
    return Executors.newSingleThreadExecutor(
        r -> {
          Thread t = new Thread(r, name);
          t.setDaemon(true);
          return t;
        });
  }

  private static ExecutorService createExecutor(int concurrency) {
    if (isVirtualThreadsAvailable()) {
      try {
        return (ExecutorService)
            Executors.class.getMethod("newVirtualThreadPerTaskExecutor").invoke(null);
      } catch (Exception ignored) {
        // Fall through to the fixed pool.
      }
    }
    return Executors.newFixedThreadPool(
        concurrency,
        r -> {
          Thread t = new Thread(r, "bullmq-worker-" + System.nanoTime());
          t.setDaemon(true);
          return t;
        });
  }

  private static boolean isVirtualThreadsAvailable() {
    try {
      Class.forName("java.lang.Thread$Builder");
      return Thread.class.getMethod("startVirtualThread", Runnable.class) != null;
    } catch (Exception e) {
      return false;
    }
  }

  public static Worker create(Queue queue, Function<Job, CompletionStage<String>> processor) {
    return new Worker(queue, processor, WorkerOptions.builder().build());
  }

  public static Worker create(
      Queue queue, Function<Job, CompletionStage<String>> processor, WorkerOptions options) {
    return new Worker(queue, processor, options);
  }

  /** Sets a handler for errors raised by the processor or by the backend. */
  public void setErrorHandler(Consumer<Throwable> handler) {
    this.errorHandler = handler != null ? handler : Throwable::printStackTrace;
  }

  /** Starts the worker. Begins processing jobs from the queue. */
  public void start() {
    if (!running.compareAndSet(false, true)) {
      return;
    }
    closing.set(false);
    queue.connectBlocking();

    CompletableFuture<Void> loop = CompletableFuture.runAsync(this::processingLoop, fetchExecutor);
    runningTasks.add(loop);

    if (!options.skipStalledCheck) {
      stalledCheckFuture =
          scheduler.scheduleAtFixedRate(
              this::checkStalledJobs,
              options.stalledInterval,
              options.stalledInterval,
              TimeUnit.MILLISECONDS);
    }

    long renewalInterval = Math.max(1, options.lockRenewalInterval);
    lockRenewalFuture =
        scheduler.scheduleAtFixedRate(
            this::renewLocks, renewalInterval, renewalInterval, TimeUnit.MILLISECONDS);
  }

  /**
   * Acquires a processing slot before fetching. This prevents the fetch flood the previous loop
   * caused when several threads observed a free slot at the same time.
   */
  private void processingLoop() {
    while (running.get() && !closing.get()) {
      try {
        if (!slots.tryAcquire(200, TimeUnit.MILLISECONDS)) {
          continue;
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }

      boolean transferred = false;
      try {
        FetchResult fetched = fetchNextJob();
        NextJobData next = fetched.data;
        if (next == null || next.id == null || next.id.isEmpty()) {
          sleepQuietly(waitDelay(next));
          continue;
        }

        String token = fetched.token;
        Job job =
            new Job(
                backend,
                next.id,
                queue.getName(),
                toJobData(next),
                options.name != null ? options.name : "bull",
                options.lockDuration,
                limiterMap());
        activeJobs.incrementAndGet();
        activeTokens.put(job.getId(), token);
        rescheduleIfNeeded(job);

        CompletableFuture<Void> done = new CompletableFuture<>();
        done.whenComplete((ignored, error) -> slots.release());
        processJobSlot(job, token, done);
        transferred = true;
      } catch (Throwable t) {
        errorHandler.accept(t);
        sleepQuietly(200);
      } finally {
        if (!transferred) {
          slots.release();
        }
      }
    }
  }

  /**
   * When the fetched job was produced by a scheduler, enqueue the scheduler's next iteration. The
   * Lua update script only advances the scheduler when the producer id still owns the previous
   * iteration, so duplicate fetch attempts are harmless.
   */
  @SuppressWarnings("unchecked")
  private void rescheduleIfNeeded(Job job) {
    String schedulerId = job.getData() != null ? job.getData().repeatJobKey : null;
    if (schedulerId == null || schedulerId.isEmpty()) {
      return;
    }
    CompletableFuture.runAsync(
        () -> {
          try {
            if (!Boolean.TRUE.equals(
                backend.isJobScheduler(schedulerId).toCompletableFuture().join())) {
              return;
            }
            var opts = new ObjectMapper().readValue(job.getData().opts, Map.class);
            Object repeatObj = opts.get("repeat");
            Map<String, Object> repeat =
                repeatObj instanceof Map<?, ?> m
                    ? new java.util.LinkedHashMap<>((Map<String, Object>) m)
                    : new java.util.LinkedHashMap<>();
            long now = System.currentTimeMillis();
            long prev =
                repeat.get("prevMillis") instanceof Number n
                    ? n.longValue()
                    : job.getData().timestamp > 0 ? job.getData().timestamp : now;
            long next;
            Object everyObj = repeat.get("every");
            Object patternObj =
                repeat.containsKey("pattern") ? repeat.get("pattern") : repeat.get("cron");
            Object endObj = repeat.get("endDate");
            Long end = endObj instanceof Number n ? n.longValue() : null;
            if (everyObj instanceof Number n && n.longValue() > 0) {
              long every = n.longValue();
              next = (prev / every) * every + every;
              Object startObj = repeat.get("startDate");
              if (startObj instanceof Number sn && next < sn.longValue()) next = sn.longValue();
            } else if (patternObj != null) {
              String tz = repeat.get("tz") != null ? repeat.get("tz").toString() : null;
              next = JobScheduler.nextCronMillis(patternObj.toString(), tz, prev, end);
            } else {
              return;
            }
            if (end != null && next > end) {
              return;
            }
            Map<String, Object> delayedOpts = new java.util.LinkedHashMap<>(opts);
            delayedOpts.put("prevMillis", next);
            delayedOpts.put("repeat", repeat);
            backend
                .updateJobSchedulerNextMillis(
                    schedulerId, next, job.getData().data, delayedOpts, job.getId())
                .toCompletableFuture()
                .join();
          } catch (Throwable t) {
            errorHandler.accept(t);
          }
        },
        jobExecutor);
  }

  private record FetchResult(NextJobData data, String token) {}

  private FetchResult fetchNextJob() {
    var limiter = options.limiter;
    String token = generateToken();
    var optionsForFetch =
        new MoveToActiveOptions(
            queue.getName(),
            queue.getQualifiedName(),
            System.currentTimeMillis(),
            1,
            options.lockDuration,
            token,
            limiter != null ? limiter.key() : "",
            limiter != null ? limiter.maxJobs() : 0,
            limiter != null ? limiter.windowMs() : 0);
    try {
      return new FetchResult(
          backend.moveToActive(optionsForFetch).toCompletableFuture().join(), token);
    } catch (CompletionException e) {
      errorHandler.accept(e.getCause() != null ? e.getCause() : e);
      return new FetchResult(null, token);
    }
  }

  private long waitDelay(NextJobData next) {
    if (next == null) {
      return options.drainDelay > 0 ? options.drainDelay : 500;
    }
    long now = System.currentTimeMillis();
    if (next.rateLimitDelay > 0) {
      long cap = options.drainDelay > 0 ? options.drainDelay : 5000;
      return Math.max(1, Math.min(next.rateLimitDelay, cap));
    }
    if (next.delayUntil > 0) {
      return Math.max(
          1, Math.min(next.delayUntil - now, options.drainDelay > 0 ? options.drainDelay : 5000));
    }
    return options.drainDelay > 0 ? options.drainDelay : 500;
  }

  private JobData toJobData(NextJobData next) {
    return JobData.builder()
        .id(next.id)
        .name(next.name)
        .data(next.data != null ? next.data : "{}")
        .opts(next.opts != null ? next.opts : "{}")
        .timestamp(next.timestamp)
        .delay(next.delay)
        .attemptsMade(next.attemptsMade)
        .attempts(next.attempts > 0 ? next.attempts : 1)
        .returnValue(next.returnValue)
        .failedReason(next.failedReason)
        .processedOn(next.processedOn)
        .finishedOn(next.finishedOn)
        .repeatJobKey(next.repeatJobKey)
        .build();
  }

  /** Processes a job in the current slot; the completion releases the slot. */
  private void processJobSlot(Job job, String token, CompletableFuture<Void> done) {
    CompletionStage<String> stage;
    try {
      if (job.getData().deferredFailure != null && !job.getData().deferredFailure.isEmpty()) {
        stage =
            CompletableFuture.failedFuture(
                new IllegalStateException(job.getData().deferredFailure));
      } else {
        stage = processor.apply(job);
        if (stage == null) stage = CompletableFuture.completedFuture(null);
      }
    } catch (Throwable t) {
      stage = CompletableFuture.failedFuture(t);
    }

    final CompletionStage<String> result = stage;
    CompletableFuture.runAsync(
        () ->
            result
                .toCompletableFuture()
                .whenComplete(
                    (value, error) -> {
                      Throwable failure = error != null ? unwrap(error) : null;
                      CompletionStage<MoveToFinishedResult> finish =
                          failure == null
                              ? job.complete(value, token, !closing.get(), null, 0, null)
                              : handleJobFailure(job, token, failure);
                      finish.whenComplete(
                          (finishResult, finishError) -> {
                            if (finishError != null) {
                              errorHandler.accept(unwrap(finishError));
                            }
                            untrack(job);
                            if (finishError == null
                                && finishResult != null
                                && finishResult.next != null
                                && finishResult.next.id != null
                                && !finishResult.next.id.isEmpty()
                                && running.get()
                                && !closing.get()) {
                              Job nextJob =
                                  new Job(
                                      backend,
                                      finishResult.next.id,
                                      queue.getName(),
                                      toJobData(finishResult.next),
                                      options.name != null ? options.name : "bull",
                                      options.lockDuration,
                                      limiterMap());
                              activeJobs.incrementAndGet();
                              activeTokens.put(nextJob.getId(), token);
                              processJobSlot(nextJob, token, done);
                            } else {
                              done.complete(null);
                            }
                          });
                    }),
        jobExecutor);
  }

  private CompletionStage<MoveToFinishedResult> handleJobFailure(
      Job job, String token, Throwable error) {
    String reason = error.getMessage() != null ? error.getMessage() : error.getClass().getName();
    String stackTrace = getStackTrace(error);
    Map<String, Object> fields = Map.of("failedReason", reason, "stacktrace", stackTrace);

    boolean exhausted = job.attemptsMade() + 1 >= job.attempts();
    if (exhausted || error instanceof UnrecoverableException) {
      return job.fail(reason, stackTrace, token, !closing.get(), null, 0, fields);
    }

    long delay = calculateBackoff(job);
    if (delay < 0) {
      return job.fail(reason, stackTrace, token, !closing.get(), null, 0, fields);
    }
    if (delay == 0 && job.option("backoff") == null) {
      return backend
          .moveJobFromActiveToWait(job.getId(), token)
          .thenApply(code -> new MoveToFinishedResult(false, code, 0, false, false, null, 0));
    }
    return job.moveToDelayed(token, delay, false, !closing.get(), reason, stackTrace);
  }

  /** Returns -1 when a custom strategy rejects the retry, 0 when there is no backoff. */
  private long calculateBackoff(Job job) {
    Object raw = job.option("backoff");
    if (raw == null) return 0L;
    if (raw instanceof Number n) return Math.max(0, n.longValue());
    if (!(raw instanceof Map<?, ?> map)) return 0L;

    Object typeObj = map.get("type");
    String type = typeObj != null ? typeObj.toString() : "fixed";
    long delay = number(map.get("delay"), 0L);
    double jitter = number(map.get("jitter"), 0.0d);
    int attempt = job.attemptsMade() + 1;
    long base = type.equals("exponential") ? exponential(delay, attempt) : delay;
    if (jitter > 0) {
      double min = base * (1 - jitter);
      base = (long) Math.floor(min + Math.random() * base * jitter);
    }
    return Math.max(0, base);
  }

  private static long exponential(long delay, int attempt) {
    double value = Math.scalb((double) delay, Math.max(0, attempt - 1));
    return value >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.round(value);
  }

  private static long number(Object value, long fallback) {
    if (value instanceof Number n) return n.longValue();
    if (value instanceof String s) {
      try {
        return Long.parseLong(s);
      } catch (NumberFormatException ignored) {
        return fallback;
      }
    }
    return fallback;
  }

  private static double number(Object value, double fallback) {
    if (value instanceof Number n) return n.doubleValue();
    if (value instanceof String s) {
      try {
        return Double.parseDouble(s);
      } catch (NumberFormatException ignored) {
        return fallback;
      }
    }
    return fallback;
  }

  private Map<String, Object> limiterMap() {
    var limiter = options.limiter;
    if (limiter == null) return null;
    return Map.of("max", limiter.max, "duration", limiter.duration);
  }

  private void untrack(Job job) {
    if (job != null && job.getId() != null) {
      activeTokens.remove(job.getId());
    }
    activeJobs.decrementAndGet();
  }

  private Throwable unwrap(Throwable t) {
    if (t instanceof CompletionException && t.getCause() != null) return t.getCause();
    return t;
  }

  private String generateToken() {
    return java.util.UUID.randomUUID().toString();
  }

  private void checkStalledJobs() {
    if (!running.get() || closing.get()) return;
    var opts =
        new MoveStalledJobsOptions(
            queue.getName(),
            queue.getQualifiedName(),
            options.maxStalledCount,
            options.stalledInterval,
            System.currentTimeMillis());
    backend.moveStalledJobsToWait(opts).exceptionally(e -> 0L);
  }

  private void renewLocks() {
    if (!running.get() || closing.get() || activeTokens.isEmpty()) return;
    List<String> ids = new ArrayList<>(activeTokens.keySet());
    List<String> tokens = new ArrayList<>(activeTokens.values());
    backend
        .extendLocks(new ExtendLocksOptions(ids, tokens, options.lockDuration))
        .whenComplete(
            (failed, error) -> {
              if (error != null) {
                errorHandler.accept(unwrap(error));
                return;
              }
              if (failed != null) {
                failed.forEach(activeTokens::remove);
              }
            });
  }

  private void sleepQuietly(long ms) {
    if (ms <= 0) return;
    try {
      Thread.sleep(Math.min(ms, 5000));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** Stops the worker gracefully, waiting for active jobs to finish. */
  public CompletionStage<Void> close() {
    return close(Duration.ofSeconds(30));
  }

  /** Stops the worker gracefully with timeout. */
  public CompletionStage<Void> close(Duration timeout) {
    if (!running.compareAndSet(true, false)) {
      return CompletableFuture.completedFuture(null);
    }
    closing.set(true);
    cancelFuture(stalledCheckFuture);
    cancelFuture(lockRenewalFuture);

    return CompletableFuture.runAsync(
        () -> {
          long deadline = System.currentTimeMillis() + timeout.toMillis();
          while (activeJobs.get() > 0 && System.currentTimeMillis() < deadline) {
            try {
              Thread.sleep(50);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              break;
            }
          }
          shutdown();
        },
        fetchExecutor);
  }

  private void cancelFuture(ScheduledFuture<?> future) {
    if (future != null) future.cancel(false);
  }

  private void shutdown() {
    running.set(false);
    closing.set(true);
    scheduler.shutdownNow();
    fetchExecutor.shutdownNow();
    jobExecutor.shutdownNow();
    try {
      if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) scheduler.shutdownNow();
      if (!fetchExecutor.awaitTermination(5, TimeUnit.SECONDS)) fetchExecutor.shutdownNow();
      if (!jobExecutor.awaitTermination(5, TimeUnit.SECONDS)) jobExecutor.shutdownNow();
    } catch (InterruptedException e) {
      scheduler.shutdownNow();
      fetchExecutor.shutdownNow();
      jobExecutor.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }

  public boolean isRunning() {
    return running.get();
  }

  public boolean isClosing() {
    return closing.get();
  }

  public long getActiveJobCount() {
    return activeJobs.get();
  }

  public Queue getQueue() {
    return queue;
  }

  public WorkerOptions getOptions() {
    return options;
  }

  private static String getStackTrace(Throwable t) {
    var sw = new java.io.StringWriter();
    var pw = new java.io.PrintWriter(sw);
    t.printStackTrace(pw);
    return sw.toString();
  }

  /** Marker for failures that must not be retried. */
  public static final class UnrecoverableException extends RuntimeException {
    public UnrecoverableException(String message) {
      super(message);
    }
  }

  @Override
  public String toString() {
    return String.format(
        "Worker{queue=%s, running=%s, activeJobs=%d, concurrency=%d}",
        queue.getName(), running.get(), activeJobs.get(), options.concurrency);
  }
}
