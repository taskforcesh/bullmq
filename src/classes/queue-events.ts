import { JobProgress } from '../types';
import {
  BackendFactory,
  IoredisListener,
  IQueueBackend,
  QueueEventsOptions,
  StreamReadRaw,
} from '../interfaces';
import { ConnectionOptions } from '../interfaces/redis-options';
import { array2obj, compareEventIds, QUEUE_EVENT_SUFFIX } from '../utils';
import { QueueBase } from './queue-base';
import { RedisQueueBackend } from './redis-queue-backend';
import type { DefaultQueueOptions } from '../types/default-queue-options';
import type { NoInferType } from '../types/no-infer';

export interface QueueEventsListener<ReturnType = any> extends IoredisListener {
  /**
   * Listen to 'active' event.
   *
   * This event is triggered when a job enters the 'active' state, meaning it is being processed.
   *
   * @param args - An object containing details about the job that became active.
   *   - `jobId`: The unique identifier of the job that entered the active state.
   *   - `prev`: The previous state of the job before it became active (e.g., 'waiting'), if applicable.
   *
   * @param id - The identifier of the event.
   */

  active: (args: { jobId: string; prev?: string }, id: string) => void;

  /**
   * Listen to 'added' event.
   *
   * This event is triggered when a job is created and added to the queue.
   *
   * @param args - An object containing details about the newly added job.
   *   - `jobId` - The unique identifier of the job that was added.
   *   - `name` - The name of the job, typically indicating its type or purpose.
   * @param id - The identifier of the event.
   */
  added: (args: { jobId: string; name: string }, id: string) => void;

  /**
   * Listen to 'cleaned' event.
   *
   * This event is triggered when jobs are cleaned (e.g., removed) from the queue, typically via a cleanup method.
   *
   * @param args - An object containing the count of cleaned jobs.
   *   - `count` - The number of jobs that were cleaned, represented as a string due to Redis serialization.
   * @param id - The identifier of the event.
   */
  cleaned: (args: { count: string }, id: string) => void;

  /**
   * Listen to 'completed' event.
   *
   * This event is triggered when a job has successfully completed its execution.
   *
   * @param args - An object containing details about the completed job.
   *   - `jobId` - The unique identifier of the job that completed.
   *   - `returnvalue` - The value returned by the job's processor, deserialized from JSON.
   *   - `prev` - The previous state of the job before completion (e.g., 'active'), if applicable.
   * @param id - The identifier of the event.
   */
  completed: (
    args: { jobId: string; returnvalue: ReturnType; prev?: string },
    id: string,
  ) => void;

  /**
   * Listen to 'deduplicated' event.
   *
   * This event is triggered when a job is not added to the queue because a job with the same deduplicationId
   * already exists.
   *
   * @param args - An object containing details about the deduplicated job.
   *  - `jobId` - The unique identifier of the job that was attempted to be added.
   *  - `deduplicationId` - The deduplication identifier that caused the job to be deduplicated.
   *  - `deduplicatedJobId` - The unique identifier of the existing job that caused the deduplication.
   * @param id - The identifier of the event.
   */
  deduplicated: (
    args: { jobId: string; deduplicationId: string; deduplicatedJobId: string },
    id: string,
  ) => void;

  /**
   * Listen to 'delayed' event.
   *
   * This event is triggered when a job is scheduled with a delay before it becomes active.
   *
   * @param args - An object containing details about the delayed job.
   *  - `jobId` - The unique identifier of the job that was delayed.
   *  - `delay` - The timestamp at which the job will become active, in milliseconds
   *    elapsed since January 1, 1970 UTC.
   * @param id - The identifier of the event.
   */
  delayed: (args: { jobId: string; delay: number }, id: string) => void;

  /**
   * Listen to 'drained' event.
   *
   * This event is triggered when the queue has drained its waiting list, meaning there are no jobs
   * in the 'waiting' state.
   * Note that there could still be delayed jobs waiting their timers to expire
   * and this event will still be triggered as long as the waiting list has emptied.
   *
   * @param id - The identifier of the event.
   */
  drained: (id: string) => void;

  /**
   * Listen to 'duplicated' event.
   *
   * This event is triggered when a job is not created because a job with the same identifier already exists.
   *
   * @param args - An object containing the job identifier.
   *  - `jobId` - The unique identifier of the job that was attempted to be added.
   * @param id - The identifier of the event.
   */
  duplicated: (args: { jobId: string }, id: string) => void;

  /**
   * Listen to 'error' event.
   *
   * This event is triggered when an error in the Redis backend is thrown.
   *
   * @param args - The error that was thrown.
   */
  error: (args: Error) => void;

  /**
   * Listen to 'failed' event.
   *
   * This event is triggered when a job fails by throwing an exception during execution.
   *
   * @param args - An object containing details about the failed job.
   *  - `jobId` - The unique identifier of the job that failed.
   *  - `failedReason` - The reason or message describing why the job failed.
   *  - `prev` - The previous state of the job before failure (e.g., 'active'), if applicable.
   * @param id - The identifier of the event.
   */
  failed: (
    args: { jobId: string; failedReason: string; prev?: string },
    id: string,
  ) => void;

  /**
   * Listen to 'paused' event.
   *
   * This event is triggered when the queue is paused, halting the processing of new jobs.
   *
   * @param args - An empty object (no additional data provided).
   * @param id - The identifier of the event.
   */
  paused: (args: object, id: string) => void;

  /**
   * Listen to 'progress' event.
   *
   * This event is triggered when a job updates its progress via the `Job#updateProgress()` method, allowing
   * progress or custom data to be communicated externally.
   *
   * @param args - An object containing the job identifier and progress data.
   *  - `jobId` - The unique identifier of the job reporting progress.
   *  - `data` - The progress data, which can be a number (e.g., percentage) or an object with custom data.
   * @param id - The identifier of the event.
   */
  progress: (args: { jobId: string; data: JobProgress }, id: string) => void;

  /**
   * Listen to 'removed' event.
   *
   * This event is triggered when a job is manually removed from the queue.
   *
   * @param args - An object containing details about the removed job.
   *  - `jobId` - The unique identifier of the job that was removed.
   *  - `prev` - The previous state of the job before removal (e.g., 'active' or 'waiting').
   * @param id - The identifier of the event.
   */
  removed: (args: { jobId: string; prev: string }, id: string) => void;

  /**
   * Listen to 'resumed' event.
   *
   * This event is triggered when the queue is resumed, allowing job processing to continue.
   *
   * @param args - An empty object (no additional data provided).
   * @param id - The identifier of the event.
   */
  resumed: (args: object, id: string) => void;

  /**
   * Listen to 'retries-exhausted' event.
   *
   * This event is triggered when a job has exhausted its maximum retry attempts after repeated failures.
   *
   * @param args - An object containing details about the job that exhausted retries.
   *  - `jobId` - The unique identifier of the job that exhausted its retries.
   *  - `attemptsMade` - The number of retry attempts made, represented as a string
   * (due to Redis serialization).
   * @param id - The identifier of the event.
   */
  'retries-exhausted': (
    args: { jobId: string; attemptsMade: string },
    id: string,
  ) => void;

  /**
   * Listen to 'stalled' event.
   *
   * This event is triggered when a job moves from 'active' back to 'waiting' or
   * 'failed' because the processor could not renew its lock, indicating a
   * potential processing issue.
   *
   * @param args - An object containing the job identifier.
   *  - `jobId` - The unique identifier of the job that stalled.
   * @param id - The identifier of the event.
   */
  stalled: (args: { jobId: string }, id: string) => void;

  /**
   * Listen to 'waiting' event.
   *
   * This event is triggered when a job enters the 'waiting' state, indicating it is queued and
   * awaiting processing.
   *
   * @param args - An object containing details about the job in the waiting state.
   *  - `jobId` - The unique identifier of the job that is waiting.
   *  - `prev` - The previous state of the job before entering 'waiting' (e.g., 'stalled'),
   * if applicable.
   * @param id - The identifier of the event.
   */

  waiting: (args: { jobId: string; prev?: string }, id: string) => void;

  /**
   * Listen to 'waiting-children' event.
   *
   * This event is triggered when a job enters the 'waiting-children' state, indicating it is
   * waiting for its child jobs to complete.
   *
   * @param args - An object containing the job identifier.
   *  - `jobId` - The unique identifier of the job waiting for its children.
   * @param id - The identifier of the event.
   */
  'waiting-children': (args: { jobId: string }, id: string) => void;
}

type CustomParameters<T> = T extends (...args: infer Args) => void
  ? Args
  : never;

type KeyOf<T extends object> = Extract<keyof T, string>;

/**
 * The QueueEvents class is used for listening to the global events
 * emitted by a given queue.
 *
 * This class requires a dedicated redis connection.
 *
 */
export class QueueEvents<
  ReturnType = any,
  B extends IQueueBackend = RedisQueueBackend,
  ConnectionOptionsType = ConnectionOptions,
> extends QueueBase<B, ConnectionOptionsType> {
  private running = false;
  private blocking = false;
  private lastProcessedEventId: string | null = null;
  private cursorReadyPromise: Promise<void> | null = null;
  private resolveCursorReadyFn: (() => void) | null = null;
  private eventFenceWaiters: { targetId: string; resolve: () => void }[] = [];

  constructor(
    name: string,
    opts: QueueEventsOptions<NoInferType<ConnectionOptionsType>>,
    backendFactory: BackendFactory<B, ConnectionOptionsType>,
  );
  constructor(
    name: string,
    opts: QueueEventsOptions<NoInferType<ConnectionOptionsType>>,
    backendFactory?: undefined,
  );
  constructor(
    name: string,
    ...args: DefaultQueueOptions<
      B,
      ConnectionOptionsType,
      RedisQueueBackend,
      QueueEventsOptions
    >
  );
  constructor(
    name: string,
    opts?: QueueEventsOptions<ConnectionOptionsType>,
    backendFactory?: BackendFactory<B, ConnectionOptionsType>,
  ) {
    const { autorun = true } = opts ?? {};
    const queueOptions = opts && { ...opts };
    if (queueOptions) {
      delete queueOptions.autorun;
    }
    super(name, queueOptions, backendFactory, true);

    this.opts = Object.assign(
      {
        blockingTimeout: 10000,
      },
      this.opts,
    );

    if (autorun) {
      this.run().catch(error => this.emit('error', error));
    }
  }

  emit<
    QEL extends QueueEventsListener<ReturnType> =
      QueueEventsListener<ReturnType>,
    U extends KeyOf<QEL> = KeyOf<QEL>,
  >(event: U, ...args: CustomParameters<QEL[U]>): boolean {
    return super.emit(event, ...args);
  }

  off<
    QEL extends QueueEventsListener<ReturnType> =
      QueueEventsListener<ReturnType>,
    U extends KeyOf<QEL> = KeyOf<QEL>,
  >(eventName: U, listener: QEL[U]): this {
    super.off(eventName, listener as (...args: any[]) => void);
    return this;
  }

  on<
    QEL extends QueueEventsListener<ReturnType> =
      QueueEventsListener<ReturnType>,
    U extends KeyOf<QEL> = KeyOf<QEL>,
  >(event: U, listener: QEL[U]): this {
    super.on(event, listener as (...args: any[]) => void);
    return this;
  }

  once<
    QEL extends QueueEventsListener<ReturnType> =
      QueueEventsListener<ReturnType>,
    U extends KeyOf<QEL> = KeyOf<QEL>,
  >(event: U, listener: QEL[U]): this {
    super.once(event, listener as (...args: any[]) => void);
    return this;
  }

  /**
   * Resolves once the initial event stream cursor has been established
   * (immediately if `run()` has not been started or the cursor is already
   * known).
   */
  waitForInitialCursor(): Promise<void> {
    return this.cursorReadyPromise ?? Promise.resolve();
  }

  /**
   * Returns the latest event stream id fully emitted by this consumer, or
   * `null` if no concrete cursor has been established yet.
   */
  getLastProcessedEventId(): string | null {
    return this.lastProcessedEventId;
  }

  /**
   * Resolves once this consumer has emitted events through at least `targetId`,
   * or when the consumer closes.
   */
  waitForEventId(targetId: string): Promise<void> {
    if (
      this.closing ||
      (this.lastProcessedEventId &&
        compareEventIds(this.lastProcessedEventId, targetId) >= 0)
    ) {
      return Promise.resolve();
    }
    return new Promise<void>(resolve => {
      this.eventFenceWaiters.push({ targetId, resolve });
    });
  }

  private resolveCursorReady(): void {
    const resolve = this.resolveCursorReadyFn;
    this.resolveCursorReadyFn = null;
    if (resolve) {
      resolve();
    }
  }

  private advanceProcessedEventId(id: string): void {
    if (
      !this.lastProcessedEventId ||
      compareEventIds(id, this.lastProcessedEventId) > 0
    ) {
      this.lastProcessedEventId = id;
    }
    if (this.eventFenceWaiters.length > 0) {
      const remaining: { targetId: string; resolve: () => void }[] = [];
      for (const waiter of this.eventFenceWaiters) {
        if (compareEventIds(id, waiter.targetId) >= 0) {
          waiter.resolve();
        } else {
          remaining.push(waiter);
        }
      }
      this.eventFenceWaiters = remaining;
    }
  }

  private flushEventFenceWaiters(): void {
    if (this.eventFenceWaiters.length > 0) {
      const waiters = this.eventFenceWaiters;
      this.eventFenceWaiters = [];
      for (const waiter of waiters) {
        waiter.resolve();
      }
    }
  }

  /**
   * Manually starts running the event consumming loop. This shall be used if you do not
   * use the default "autorun" option on the constructor.
   */
  async run(): Promise<void> {
    if (!this.running) {
      this.cursorReadyPromise = new Promise<void>(resolve => {
        this.resolveCursorReadyFn = resolve;
      });
      try {
        this.running = true;

        // TODO: Planned for deprecation as it really has no use case
        await this.backend.setName(this.clientName(QUEUE_EVENT_SUFFIX));

        await this.consumeEvents();
      } catch (error) {
        this.running = false;
        this.resolveCursorReady();
        this.flushEventFenceWaiters();
        throw error;
      }
    } else {
      throw new Error('Queue Events is already running.');
    }
  }

  private async consumeEvents(): Promise<void> {
    const opts: QueueEventsOptions<ConnectionOptionsType> = this.opts;

    let id = opts.lastEventId || '$';

    if (id !== '$') {
      this.advanceProcessedEventId(id);
      this.resolveCursorReady();
    } else if (this.backend.getLastEventId) {
      // Resolve '$' once to a concrete cursor so events published before the
      // first XREAD (or between blocking reads) are never lost and
      // waitUntilFinished can reconcile missing keys deterministically.
      id = await this.checkConnectionError(() =>
        this.backend.getLastEventId!(),
      );
      this.advanceProcessedEventId(id);
      this.resolveCursorReady();
    } else {
      this.resolveCursorReady();
    }

    while (!this.closing) {
      this.blocking = true;
      // Cast to actual return type, see: https://github.com/DefinitelyTyped/DefinitelyTyped/issues/44301
      const data: StreamReadRaw = await this.checkConnectionError(() =>
        this.backend.readEvents(id, opts.blockingTimeout!),
      );
      this.blocking = false;
      if (data) {
        const stream = data[0];
        const events = stream[1];

        for (let i = 0; i < events.length; i++) {
          id = events[i][0];
          const args = array2obj(events[i][1]);

          //
          // TODO: we may need to have a separate stream for progress data
          // to avoid this hack.
          switch (args.event) {
            case 'progress':
              args.data = JSON.parse(args.data);
              break;
            case 'completed':
              args.returnvalue = JSON.parse(args.returnvalue);
              break;
            case 'delayed':
              (args as Record<string, any>).delay = Number(args.delay);
              break;
          }

          const { event, ...restArgs } = args;

          if (event === 'drained') {
            this.emit(event, id);
          } else {
            this.emit(event as any, restArgs, id);
            if (restArgs.jobId) {
              this.emit(`${event}:${restArgs.jobId}` as any, restArgs, id);
            }
          }
          // Advance only after listeners have run so waiters woken by a fence
          // are guaranteed that matching listeners already fired.
          this.advanceProcessedEventId(id);
        }
      }
    }
  }

  /**
   * Stops consuming events and close the underlying Redis connection if necessary.
   *
   * @returns
   */
  async close(): Promise<void> {
    if (!this.closing) {
      this.closing = (async () => {
        try {
          // Force a disconnect first to interrupt the blocking XREAD, then
          // close the underlying connection.
          await this.backend.disconnect();
          await this.backend.close();
        } finally {
          this.closed = true;
          this.resolveCursorReady();
          this.flushEventFenceWaiters();
        }
      })();
    }
    return this.closing;
  }
}
