package io.github.taskforcesh.bullmq.fixtures;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/**
 * Fluent wrapper around {@link Worker} that starts immediately, records successfully processed job
 * ids and exposes polling helpers for integration tests.
 */
public final class TestWorker implements AutoCloseable {

  private static final Duration DEFAULT_CLOSE_TIMEOUT = Duration.ofSeconds(10);

  private final Worker worker;
  private final Set<String> processedIds = ConcurrentHashMap.newKeySet();
  private final AtomicBoolean closed = new AtomicBoolean(false);

  private TestWorker(
      Queue queue, Function<Job, CompletionStage<String>> processor, WorkerOptions options) {
    this.worker = Worker.create(queue, job -> track(job, processor), options);
  }

  /**
   * Creates and starts a worker with the default test options (stalled checks disabled) for a test
   * queue fixture.
   *
   * @param queue queue fixture to process jobs from
   * @param processor job processor delegating processing
   * @return a started worker fixture
   */
  public static TestWorker on(TestQueue queue, Function<Job, CompletionStage<String>> processor) {
    return on(Objects.requireNonNull(queue, "queue").queue(), processor);
  }

  /**
   * Creates and starts a worker with the default test options (stalled checks disabled).
   *
   * @param queue queue to process jobs from
   * @param processor job processor delegating processing
   * @return a started worker fixture
   */
  public static TestWorker on(Queue queue, Function<Job, CompletionStage<String>> processor) {
    return on(queue, processor, WorkerOptions.builder().skipStalledCheck(true).build());
  }

  /**
   * Creates and starts a worker with explicit options.
   *
   * @param queue queue to process jobs from
   * @param processor job processor delegating processing
   * @param options worker options, may be {@code null} to use defaults
   * @return a started worker fixture
   */
  public static TestWorker on(
      Queue queue, Function<Job, CompletionStage<String>> processor, WorkerOptions options) {
    Objects.requireNonNull(queue, "queue");
    Objects.requireNonNull(processor, "processor");
    WorkerOptions effective = options != null ? options : WorkerOptions.builder().build();
    TestWorker fixture = new TestWorker(queue, processor, effective);
    fixture.start();
    return fixture;
  }

  private CompletionStage<String> track(Job job, Function<Job, CompletionStage<String>> processor) {
    CompletionStage<String> stage;
    try {
      stage = processor.apply(job);
    } catch (Throwable t) {
      return CompletableFuture.failedFuture(t);
    }
    if (stage == null) {
      stage = CompletableFuture.completedFuture(null);
    }
    return stage.whenComplete(
        (value, error) -> {
          if (error == null && job != null && job.getId() != null) {
            processedIds.add(job.getId());
          }
        });
  }

  /** Returns the wrapped worker. */
  public Worker worker() {
    return worker;
  }

  /** Returns the queue processed by the wrapped worker. */
  public Queue queue() {
    return worker.getQueue();
  }

  /** Starts the worker if it is not already running and not closed; returns this fixture. */
  public TestWorker start() {
    if (!closed.get()) {
      worker.start();
    }
    return this;
  }

  /**
   * Returns a snapshot of the ids of jobs whose processor completed successfully.
   *
   * @return processed job ids
   */
  public Set<String> processedIds() {
    return Set.copyOf(processedIds);
  }

  /** Returns the number of jobs whose processor completed successfully. */
  public int processedCount() {
    return processedIds.size();
  }

  /**
   * Polls until at least the expected number of jobs have been processed successfully.
   *
   * @param expected minimum processed job count
   * @param timeout maximum time to wait
   * @return this fixture for chaining
   */
  public TestWorker awaitProcessed(int expected, Duration timeout) {
    Await.awaitValue(
        this::processedCount,
        count -> count >= expected,
        timeout,
        "at least " + expected + " processed jobs");
    return this;
  }

  /**
   * Polls until at least the expected number of jobs have been processed successfully.
   *
   * @param expected minimum processed job count
   * @param timeoutMillis maximum time to wait in milliseconds
   * @return this fixture for chaining
   */
  public TestWorker awaitProcessed(int expected, long timeoutMillis) {
    return awaitProcessed(expected, Duration.ofMillis(timeoutMillis));
  }

  /** Force-closes the worker; safe to call multiple times. */
  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      Await.join(worker.close(true), DEFAULT_CLOSE_TIMEOUT, "closing worker");
    }
  }
}
