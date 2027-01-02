package io.github.taskforcesh.bullmq;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.MoveStalledJobsOptions;
import io.github.taskforcesh.bullmq.backend.MoveToActiveOptions;
import io.github.taskforcesh.bullmq.exception.DelayedException;
import io.github.taskforcesh.bullmq.exception.RateLimitException;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.MoveToFinishedResult;
import io.github.taskforcesh.bullmq.model.NextJobData;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.RepeatOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Worker for processing jobs from a queue with concurrency, retries, backoff and lock renewal. */
public final class Worker {

  private final Queue queue;
  private final Function<Job, CompletionStage<String>> processor;
  private final WorkerOptions options;
  private final IQueueBackend backend;

  private final AtomicBoolean running = new AtomicBoolean(false);
  private final AtomicBoolean closing = new AtomicBoolean(false);
  private final AtomicBoolean forceShutdownStarted = new AtomicBoolean(false);
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final AtomicBoolean terminated = new AtomicBoolean(false);
  private final AtomicLong activeJobs = new AtomicLong(0);
  private volatile CompletableFuture<Void> closeFuture;
  private final AtomicLong limitUntil = new AtomicLong(0);
  private final LockManager lockManager;
  private final List<Consumer<List<String>>> lockRenewalFailedListeners =
      new CopyOnWriteArrayList<>();
  private final List<Consumer<List<String>>> locksRenewedListeners = new CopyOnWriteArrayList<>();
  private final Semaphore slots;

  private final ExecutorService fetchExecutor;
  private final ExecutorService jobExecutor;
  private final ScheduledExecutorService scheduler;
  private final List<CompletableFuture<Void>> runningTasks = new CopyOnWriteArrayList<>();
  private volatile CompletableFuture<Void> processingLoopFuture;

  private ScheduledFuture<?> stalledCheckFuture;
  private ScheduledFuture<?> guardFuture;

  private volatile Consumer<Throwable> errorHandler = Throwable::printStackTrace;

  Worker(Queue queue, Function<Job, CompletionStage<String>> processor, WorkerOptions options) {
    this.queue = queue;
    this.processor = processor;
    this.options = options;
    this.backend = queue.getBackend();
    this.lockManager =
        new LockManager(
            backend,
            options.lockRenewalInterval,
            options.lockDuration,
            error -> errorHandler.accept(error),
            ids -> lockRenewalFailedListeners.forEach(listener -> listener.accept(ids)),
            ids -> locksRenewedListeners.forEach(listener -> listener.accept(ids)));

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

  /**
   * Registers a listener invoked when the worker can no longer renew the lock of one or more jobs.
   * Such jobs are left for stalled recovery by another worker.
   *
   * @param listener receives the job ids whose locks could not be renewed
   * @return this worker for chaining
   */
  public Worker onLockRenewalFailed(Consumer<List<String>> listener) {
    if (listener != null) {
      lockRenewalFailedListeners.add(listener);
    }
    return this;
  }

  /**
   * Registers a listener invoked when the locks of one or more jobs were renewed.
   *
   * @param listener receives the job ids whose locks were renewed
   * @return this worker for chaining
   */
  public Worker onLocksRenewed(Consumer<List<String>> listener) {
    if (listener != null) {
      locksRenewedListeners.add(listener);
    }
    return this;
  }

  /**
   * Starts the worker. Begins processing jobs from the queue.
   *
   * <p>A worker is single-use: once closed, its executors are terminated and a new instance must be
   * created instead of calling {@code start()} again.
   */
  public void start() {
    if (closed.get()) {
      throw new IllegalStateException("Worker has been closed and cannot be restarted");
    }
    if (!running.compareAndSet(false, true)) {
      return;
    }
    closeFuture = null;
    closing.set(false);
    queue.connectBlocking();

    CompletableFuture<Void> loop = CompletableFuture.runAsync(this::processingLoop, fetchExecutor);
    processingLoopFuture = loop;
    runningTasks.add(loop);

    if (!options.skipStalledCheck) {
      stalledCheckFuture =
          scheduler.scheduleAtFixedRate(
              this::checkStalledJobs,
              options.stalledInterval,
              options.stalledInterval,
              TimeUnit.MILLISECONDS);
    }

    long guardInterval = Math.max(1, options.guardInterval);
    guardFuture =
        scheduler.scheduleAtFixedRate(
            this::promoteDueDelayedJobs, guardInterval, guardInterval, TimeUnit.MILLISECONDS);

    lockManager.start();
  }

  /**
   * Acquires a processing slot before fetching. This prevents the fetch flood the previous loop
   * caused when several threads observed a free slot at the same time.
   */
  private void processingLoop() {
    while (running.get() && !closing.get()) {
      if (limitUntil.get() > System.currentTimeMillis()) {
        waitForRateLimit();
        continue;
      }

      try {
        if (!slots.tryAcquire(200, TimeUnit.MILLISECONDS)) {
          continue;
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }

      // A processor may set the rate limit while this thread waits for a slot. Recheck after
      // acquiring so the just-requeued job is not immediately fetched again.
      if (limitUntil.get() > System.currentTimeMillis()) {
        slots.release();
        waitForRateLimit();
        continue;
      }

      boolean transferred = false;
      try {
        FetchResult fetched = fetchNextJob();
        NextJobData next = fetched.data;
        if (next == null || next.id == null || next.id.isEmpty()) {
          handleIdle(next);
          continue;
        }

        String token = fetched.token;
        if (!running.get() || closing.get()) {
          // Closing started while the fetch was in flight. Do not start processing a job that
          // shutdown has stopped waiting for; return it to wait so another worker can pick it up.
          requeueFetchedJob(next.id, token);
          continue;
        }
        limitUntil.set(0);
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
        long lockGeneration = lockManager.trackJob(job.getId(), token, System.currentTimeMillis());
        rescheduleIfNeeded(job);

        CompletableFuture<Void> done = new CompletableFuture<>();
        done.whenComplete((ignored, error) -> slots.release());
        processJobSlot(job, token, lockGeneration, done);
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
    try {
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
                  opts.get("prevMillis") instanceof Number n
                      ? n.longValue()
                      : repeat.get("prevMillis") instanceof Number rn
                          ? rn.longValue()
                          : job.getData().timestamp > 0 ? job.getData().timestamp : now;

              var repeatBuilder = RepeatOptions.builder();
              Object everyObj = repeat.get("every");
              if (everyObj instanceof Number n) {
                repeatBuilder.every(n.longValue());
              }
              Object patternObj =
                  repeat.containsKey("pattern") ? repeat.get("pattern") : repeat.get("cron");
              if (patternObj != null) {
                repeatBuilder.cron(patternObj.toString());
              }
              if (repeat.get("tz") != null) {
                repeatBuilder.tz(repeat.get("tz").toString());
              }
              Object startObj = repeat.get("startDate");
              Long start = RepeatStrategy.toMillis(startObj);
              if (start != null) {
                repeatBuilder.startDate(start);
              }
              Object endObj = repeat.get("endDate");
              Long end = RepeatStrategy.toMillis(endObj);
              if (end != null) {
                repeatBuilder.endDate(end);
              }
              if (repeat.get("immediately") != null) {
                repeatBuilder.immediately(
                    Boolean.parseBoolean(repeat.get("immediately").toString()));
              }
              Object offsetObj = repeat.get("offset");
              Long offset = RepeatStrategy.toMillis(offsetObj);
              if (offset != null) {
                repeatBuilder.offset(offset);
              }
              Long next = RepeatStrategy.getNextMillis(prev, repeatBuilder.build());
              if (next == null) {
                return;
              }
              if (end != null && next > end) {
                return;
              }
              if (next < now) {
                next = now;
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
    } catch (RejectedExecutionException e) {
      if (!closing.get()) {
        errorHandler.accept(e);
      }
    }
  }

  /**
   * Returns a job fetched right as shutdown began to the wait list. When the backend is already
   * unavailable (for example during a forced shutdown) the job is left active and will be recovered
   * by stalled-job processing.
   */
  private void requeueFetchedJob(String jobId, String token) {
    try {
      backend.moveJobFromActiveToWait(jobId, token).toCompletableFuture().join();
    } catch (Throwable t) {
      if (!closing.get()) {
        errorHandler.accept(unwrap(t));
      }
    }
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

  private void handleIdle(NextJobData next) {
    long now = System.currentTimeMillis();
    if (next != null && next.rateLimitDelay > 0) {
      limitUntil.set(now + next.rateLimitDelay);
      return;
    }
    if (next != null && next.delayUntil > 0) {
      long delta = next.delayUntil - now;
      if (delta > 0) {
        sleepLoop(Math.min(delta, maxBlockMs()));
      }
      return;
    }
    waitForJob();
  }

  private long maxBlockMs() {
    long drain = Math.max(1000, options.drainDelay);
    return Math.min(drain, 10000);
  }

  private void waitForRateLimit() {
    long remaining = limitUntil.get() - System.currentTimeMillis();
    if (remaining <= 0) {
      limitUntil.set(0);
      return;
    }
    long cap = Math.max(1, options.maximumRateLimitDelay);
    sleepLoop(Math.min(remaining, cap));
    limitUntil.set(0);
  }

  private void waitForJob() {
    // Short blocking slices keep close responsive while waking instantly on new jobs.
    double blockSeconds = Math.max(0.1, Math.min(1.0, maxBlockMs() / 1000.0));
    try {
      backend.waitForJob(blockSeconds).toCompletableFuture().join();
    } catch (Exception e) {
      if (!closing.get()) {
        errorHandler.accept(unwrap(e));
        sleepQuietly(200);
      }
    }
  }

  private void sleepLoop(long ms) {
    long deadline = System.currentTimeMillis() + ms;
    while (running.get() && !closing.get()) {
      long remaining = deadline - System.currentTimeMillis();
      if (remaining <= 0) return;
      try {
        Thread.sleep(Math.min(remaining, 50));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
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
        .deferredFailure(next.deferredFailure)
        .build();
  }

  /** Processes a job in the current slot; the completion releases the slot. */
  private void processJobSlot(
      Job job, String token, long lockGeneration, CompletableFuture<Void> done) {
    CompletionStage<String> stage;
    try {
      if (job.getData().deferredFailure != null && !job.getData().deferredFailure.isEmpty()) {
        stage =
            CompletableFuture.failedFuture(
                new io.github.taskforcesh.bullmq.exception.UnrecoverableException(
                    job.getData().deferredFailure));
      } else {
        stage = processor.apply(job);
        if (stage == null) stage = CompletableFuture.completedFuture(null);
      }
    } catch (Throwable t) {
      stage = CompletableFuture.failedFuture(t);
    }

    final CompletionStage<String> result = stage;
    try {
      CompletableFuture.runAsync(
          () ->
              result
                  .toCompletableFuture()
                  .whenComplete(
                      (value, error) -> {
                        Throwable failure = error != null ? unwrap(error) : null;
                        CompletionStage<MoveToFinishedResult> finish;
                        if (failure == null) {
                          finish = job.complete(value, token, !closing.get(), null, 0, null);
                        } else if (isDelayed(failure)) {
                          // Manual processor already moved the job to delayed.
                          finish = CompletableFuture.completedFuture(null);
                        } else if (isRateLimit(failure)) {
                          // Manual rate limit: put the job back in wait without consuming an
                          // attempt.
                          finish = handleManualRateLimit(job, token);
                        } else {
                          finish = handleJobFailure(job, token, failure);
                        }
                        finish.whenComplete(
                            (finishResult, finishError) -> {
                              if (finishError != null) {
                                errorHandler.accept(unwrap(finishError));
                              }
                              untrack(job, token, lockGeneration);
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
                                long nextGeneration =
                                    lockManager.trackJob(
                                        nextJob.getId(), token, System.currentTimeMillis());
                                processJobSlot(nextJob, token, nextGeneration, done);
                              } else {
                                done.complete(null);
                              }
                            });
                      }),
          jobExecutor);
    } catch (RejectedExecutionException e) {
      // The executor was shut down concurrently (forced close). Leave the job for stalled
      // recovery and release the processing slot.
      untrack(job, token, lockGeneration);
      done.complete(null);
      if (!closing.get()) {
        errorHandler.accept(e);
      }
    }
  }

  private static boolean isDelayed(Throwable error) {
    return error instanceof DelayedException
        || (error.getMessage() != null
            && DelayedException.DEFAULT_MESSAGE.equals(error.getMessage()));
  }

  private static boolean isRateLimit(Throwable error) {
    return error instanceof RateLimitException
        || (error.getMessage() != null
            && RateLimitException.DEFAULT_MESSAGE.equals(error.getMessage()));
  }

  private CompletionStage<MoveToFinishedResult> handleManualRateLimit(Job job, String token) {
    CompletableFuture<MoveToFinishedResult> result = new CompletableFuture<>();
    job.moveToWait(token)
        .whenComplete(
            (ttl, error) -> {
              if (error != null) {
                errorHandler.accept(unwrap(error));
              } else if (ttl != null && ttl > 0) {
                limitUntil.set(System.currentTimeMillis() + ttl);
              }
              result.complete(null);
            });
    return result;
  }

  private CompletionStage<MoveToFinishedResult> handleJobFailure(
      Job job, String token, Throwable error) {
    String reason = error.getMessage() != null ? error.getMessage() : error.getClass().getName();
    String stackTrace = getStackTrace(error);
    Map<String, Object> fields = Map.of("failedReason", reason, "stacktrace", stackTrace);

    boolean exhausted = job.attemptsMade() + 1 >= job.attempts();
    if (exhausted || isUnrecoverable(error)) {
      return job.fail(reason, stackTrace, token, !closing.get(), null, 0, fields);
    }

    BackoffOptions backoff = backoffFrom(job);
    return Backoffs.calculate(backoff, job.attemptsMade() + 1, error, job, options.backoffStrategy)
        .thenCompose(
            delay -> {
              if (delay != null && delay < 0) {
                return job.fail(reason, stackTrace, token, !closing.get(), null, 0, fields);
              }
              long retryDelay = delay != null ? delay : 0L;
              if (retryDelay == 0) {
                boolean lifo = Boolean.TRUE.equals(job.option("lifo"));
                return backend
                    .retryActiveJob(job.getId(), lifo, token, reason, stackTrace)
                    .thenApply(ok -> new MoveToFinishedResult(false, 0, 0, false, false, null, 0));
              }
              long now = System.currentTimeMillis();
              long safeDelay = Math.min(retryDelay, Long.MAX_VALUE - now);
              return job.moveToDelayed(token, safeDelay, false, !closing.get(), reason, stackTrace);
            });
  }

  private static boolean isUnrecoverable(Throwable error) {
    return error instanceof UnrecoverableException
        || error instanceof io.github.taskforcesh.bullmq.exception.UnrecoverableException;
  }

  /** Coerces the persisted backoff option into typed options for {@link Backoffs}. */
  private static BackoffOptions backoffFrom(Job job) {
    Object raw = job.option("backoff");
    if (raw == null) {
      return null;
    }
    if (raw instanceof Number n) {
      return BackoffOptions.fixed(Math.max(0L, n.longValue()));
    }
    if (!(raw instanceof Map<?, ?> map)) {
      return null;
    }
    Object typeObj = map.get("type");
    String type = typeObj != null ? typeObj.toString() : "fixed";
    long delay = Math.max(0L, number(map.get("delay"), 0L));
    double jitter = number(map.get("jitter"), 0.0d);
    if (Double.isNaN(jitter) || jitter < 0 || jitter > 1) {
      jitter = 0;
    }
    return new BackoffOptions(type, delay, jitter);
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

  private void untrack(Job job, String token, long lockGeneration) {
    if (job != null && job.getId() != null) {
      lockManager.untrackJob(job.getId(), token, lockGeneration);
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

  private void promoteDueDelayedJobs() {
    if (!running.get() || closing.get()) return;
    long now = System.currentTimeMillis();
    backend
        .moveJobsToWait("delayed", 1000, now)
        .whenComplete(
            (cursor, error) -> {
              if (error != null) {
                if (!closing.get()) errorHandler.accept(unwrap(error));
              } else if (cursor != null && cursor != 0L && running.get() && !closing.get()) {
                promoteDueDelayedJobs();
              }
            });
  }

  /**
   * Manually rate limits the queue for {@code expireMs} milliseconds. Call this from a processor
   * and then throw {@link RateLimitException} to move the current job back to wait without
   * consuming an attempt.
   *
   * @param expireMs rate limit duration in milliseconds
   * @return completion when the rate-limit key is set
   */
  public CompletionStage<Void> rateLimit(long expireMs) {
    return backend.setRateLimit(expireMs);
  }

  /**
   * Manually rate limits the queue and throws {@link RateLimitException} to signal the current
   * processor should requeue the job without consuming an attempt.
   *
   * @param expireMs rate limit duration in milliseconds
   * @throws RateLimitException always
   */
  public void rateLimitAndThrow(long expireMs) {
    rateLimit(expireMs).toCompletableFuture().join();
    throw new RateLimitException();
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
    return close(Duration.ofSeconds(30), false);
  }

  /** Stops the worker gracefully with timeout. */
  public CompletionStage<Void> close(Duration timeout) {
    return close(timeout, false);
  }

  /**
   * Stops the worker, waiting for active jobs to finish.
   *
   * @param force when true, cancels blocking waits immediately and leaves active jobs in the active
   *     state for stalled recovery by another worker
   */
  public CompletionStage<Void> close(boolean force) {
    return close(force ? Duration.ZERO : Duration.ofSeconds(30), force);
  }

  /**
   * Stops the worker with timeout.
   *
   * @param timeout maximum time to wait for active jobs
   * @param force when true, cancels blocking waits immediately and leaves active jobs in the active
   *     state for stalled recovery
   */
  public CompletionStage<Void> close(Duration timeout, boolean force) {
    if (force) {
      if (!terminated.get() && (running.get() || closing.get())) {
        forceShutdown();
      }
      CompletableFuture<Void> existing = closeFuture;
      return existing != null ? existing : CompletableFuture.completedFuture(null);
    }
    synchronized (this) {
      if (closeFuture != null) {
        return closeFuture;
      }
      if (!running.compareAndSet(true, false)) {
        closeFuture = CompletableFuture.completedFuture(null);
        return closeFuture;
      }
      closed.set(true);
      closing.set(true);
      cancelFuture(stalledCheckFuture);
      cancelFuture(guardFuture);
      lockManager.close();

      CompletableFuture<Void> future = new CompletableFuture<>();
      closeFuture = future;
      CompletableFuture.runAsync(
          () -> {
            long deadline = System.currentTimeMillis() + Math.max(0, timeout.toMillis());
            while (activeJobs.get() > 0
                && !forceShutdownStarted.get()
                && System.currentTimeMillis() < deadline) {
              try {
                Thread.sleep(50);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
              }
            }
            if (!forceShutdownStarted.get()) {
              // Let the processing loop notice the closing flag and return any job fetched in
              // flight before the executors are terminated. Otherwise the late continuation is
              // rejected by the shutting-down job executor and the job remains orphaned.
              awaitProcessingLoop(Duration.ofSeconds(5));
              shutdown(false);
              terminated.set(true);
            }
            future.complete(null);
          });
      return future;
    }
  }

  private void forceShutdown() {
    if (!forceShutdownStarted.compareAndSet(false, true)) {
      return;
    }
    closed.set(true);
    running.set(false);
    closing.set(true);
    cancelFuture(stalledCheckFuture);
    cancelFuture(guardFuture);
    lockManager.close();
    if (backend instanceof io.github.taskforcesh.bullmq.backend.redis.RedisBackend redisBackend) {
      redisBackend.getConnection().closeBlocking();
    }
    scheduler.shutdownNow();
    fetchExecutor.shutdownNow();
    jobExecutor.shutdownNow();
    terminated.set(true);
  }

  private void cancelFuture(ScheduledFuture<?> future) {
    if (future != null) future.cancel(false);
  }

  private void awaitProcessingLoop(Duration maxWait) {
    CompletableFuture<Void> loop = processingLoopFuture;
    if (loop == null) {
      return;
    }
    try {
      loop.get(Math.max(0, maxWait.toMillis()), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception ignored) {
      // Timeout or loop failure: proceed with shutting down the executors.
    }
  }

  private void shutdown() {
    shutdown(false);
  }

  private void shutdown(boolean force) {
    running.set(false);
    closing.set(true);
    if (force) {
      forceShutdown();
      return;
    }
    scheduler.shutdown();
    fetchExecutor.shutdown();
    jobExecutor.shutdown();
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

  /**
   * Returns whether the worker is currently paused by a rate limit.
   *
   * @return true while the worker is waiting for the rate limit window to expire
   */
  public boolean isRateLimited() {
    return limitUntil.get() > System.currentTimeMillis();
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
