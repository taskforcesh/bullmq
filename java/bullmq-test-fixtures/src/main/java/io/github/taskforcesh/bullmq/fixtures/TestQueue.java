package io.github.taskforcesh.bullmq.fixtures;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.JobCounts;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.JobsOptions;

/**
 * Fluent wrapper around {@link Queue} that blocks on asynchronous operations and provides polling
 * helpers for integration tests.
 */
public final class TestQueue implements AutoCloseable {

  /** Default key prefix used by BullMQ. */
  public static final String DEFAULT_PREFIX = "bull";

  private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

  private final Queue queue;
  private final AtomicBoolean closed = new AtomicBoolean(false);

  /**
   * Creates a fixture wrapping an existing queue.
   *
   * @param queue queue instance to wrap
   */
  public TestQueue(Queue queue) {
    this.queue = Objects.requireNonNull(queue, "queue");
  }

  /**
   * Creates a fixture around a new queue using the supplied backend.
   *
   * @param backend queue backend
   * @param name queue name
   * @param prefix key prefix
   * @return a new test queue fixture
   */
  public static TestQueue create(IQueueBackend backend, String name, String prefix) {
    return new TestQueue(new Queue(backend, name, prefix));
  }

  /**
   * Creates a fixture around a new queue with the default {@code "bull"} prefix.
   *
   * @param backend queue backend
   * @param name queue name
   * @return a new test queue fixture
   */
  public static TestQueue create(IQueueBackend backend, String name) {
    return create(backend, name, DEFAULT_PREFIX);
  }

  /** Returns the wrapped queue. */
  public Queue queue() {
    return queue;
  }

  /** Returns the queue backend. */
  public IQueueBackend backend() {
    return queue.getBackend();
  }

  /** Returns the queue name. */
  public String name() {
    return queue.getName();
  }

  /** Returns the qualified queue name including the prefix. */
  public String qualifiedName() {
    return queue.getQualifiedName();
  }

  /**
   * Adds a job with default options and waits for it to be stored.
   *
   * @param name job name
   * @param data job data as a JSON string
   * @return the created job
   */
  public Job add(String name, String data) {
    return add(name, data, JobsOptions.builder().build());
  }

  /**
   * Adds a job with the given options and waits for it to be stored.
   *
   * @param name job name
   * @param data job data as a JSON string
   * @param options job options, may be {@code null}
   * @return the created job
   */
  public Job add(String name, String data, JobsOptions options) {
    return Await.join(queue.add(name, data, options), DEFAULT_TIMEOUT, "adding job " + name);
  }

  /**
   * Adds several jobs as one bulk operation and waits for all of them to be stored.
   *
   * @param jobs jobs to add
   * @return allocated job ids
   */
  public List<String> addBulk(List<AddJobOptions> jobs) {
    int size = jobs != null ? jobs.size() : 0;
    return Await.join(queue.addBulk(jobs), DEFAULT_TIMEOUT, "adding " + size + " jobs in bulk");
  }

  /**
   * Gets a job by id and waits for the lookup to finish.
   *
   * @param jobId job id
   * @return persisted job data or {@code null} when missing
   */
  public JobData getJob(String jobId) {
    return Await.join(queue.getJob(jobId), DEFAULT_TIMEOUT, "getting job " + jobId);
  }

  /**
   * Gets a hydrated job by id and waits for the lookup to finish.
   *
   * @param jobId job id
   * @return hydrated job or {@code null} when missing
   */
  public Job getJobAsJob(String jobId) {
    return Await.join(queue.getJobAsJob(jobId), DEFAULT_TIMEOUT, "getting job " + jobId);
  }

  /**
   * Gets the current state of a job.
   *
   * @param jobId job id
   * @return current job state
   */
  public JobState state(String jobId) {
    return Await.join(queue.getState(jobId), DEFAULT_TIMEOUT, "getting state of " + jobId);
  }

  /** Returns the job counts for all states. */
  public JobCounts counts() {
    return Await.join(queue.getJobCounts(), DEFAULT_TIMEOUT, "getting job counts");
  }

  /**
   * Returns the job count for the supplied state.
   *
   * @param state job state to count
   * @return number of jobs currently in that state
   */
  public long count(JobState state) {
    if (state == null) {
      throw new IllegalArgumentException("state must not be null");
    }
    JobCounts counts = counts();
    return switch (state) {
      case WAITING -> counts.waiting();
      case ACTIVE -> counts.active();
      case COMPLETED -> counts.completed();
      case FAILED -> counts.failed();
      case DELAYED -> counts.delayed();
      case UNKNOWN -> 0L;
    };
  }

  /** Returns the number of waiting jobs. */
  public long getWaitingCount() {
    return Await.join(queue.getWaitingCount(), DEFAULT_TIMEOUT, "getting waiting count");
  }

  /** Returns the number of active jobs. */
  public long getActiveCount() {
    return Await.join(queue.getActiveCount(), DEFAULT_TIMEOUT, "getting active count");
  }

  /** Returns the number of completed jobs. */
  public long getCompletedCount() {
    return Await.join(queue.getCompletedCount(), DEFAULT_TIMEOUT, "getting completed count");
  }

  /** Returns the number of failed jobs. */
  public long getFailedCount() {
    return Await.join(queue.getFailedCount(), DEFAULT_TIMEOUT, "getting failed count");
  }

  /** Returns the number of delayed jobs. */
  public long getDelayedCount() {
    return Await.join(queue.getDelayedCount(), DEFAULT_TIMEOUT, "getting delayed count");
  }

  /**
   * Polls until at least the expected number of jobs have completed.
   *
   * @param expected minimum completed job count
   * @param timeout maximum time to wait
   * @return this fixture for chaining
   */
  public TestQueue awaitCompleted(long expected, Duration timeout) {
    return awaitCount(JobState.COMPLETED, expected, timeout);
  }

  /**
   * Polls until at least the expected number of jobs have completed.
   *
   * @param expected minimum completed job count
   * @param timeoutMillis maximum time to wait in milliseconds
   * @return this fixture for chaining
   */
  public TestQueue awaitCompleted(long expected, long timeoutMillis) {
    return awaitCompleted(expected, Duration.ofMillis(timeoutMillis));
  }

  /**
   * Polls until at least the expected number of jobs are in the given state.
   *
   * @param state state to count
   * @param expected minimum job count
   * @param timeout maximum time to wait
   * @return this fixture for chaining
   */
  public TestQueue awaitCount(JobState state, long expected, Duration timeout) {
    Await.awaitValue(
        () -> count(state),
        value -> value >= expected,
        timeout,
        "at least " + expected + " " + state + " jobs");
    return this;
  }

  /**
   * Polls until a job reaches the expected state.
   *
   * @param jobId job id
   * @param expected expected state
   * @param timeout maximum time to wait
   * @return the observed expected state
   */
  public JobState awaitState(String jobId, JobState expected, Duration timeout) {
    return Await.awaitValue(
        () -> state(jobId),
        value -> value == expected,
        timeout,
        "job " + jobId + " to reach " + expected);
  }

  /**
   * Polls until a job reaches the expected state.
   *
   * @param jobId job id
   * @param expected expected state
   * @param timeoutMillis maximum time to wait in milliseconds
   * @return the observed expected state
   */
  public JobState awaitState(String jobId, JobState expected, long timeoutMillis) {
    return awaitState(jobId, expected, Duration.ofMillis(timeoutMillis));
  }

  /** Pauses and obliterates the queue, waiting for the operation to finish. */
  public void obliterate() {
    Await.join(queue.obliterate(), DEFAULT_TIMEOUT, "obliterating queue " + name());
  }

  /** Closes the underlying queue (and backend); safe to call multiple times. */
  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      queue.close();
    }
  }
}
