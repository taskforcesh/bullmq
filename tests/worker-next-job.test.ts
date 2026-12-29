import { EventEmitter } from 'node:events';
import { describe, expect, it, vi } from 'vitest';
import { ConnectionClosedError, Worker } from '../src/classes';
import type { IQueueBackend, JobJson, WorkerOptions } from '../src/interfaces';
import type { Processor } from '../src/types/processor';

function createMockBackend(
  overrides: Partial<IQueueBackend> = {},
): IQueueBackend {
  const emitter = new EventEmitter();
  let closingPromise: Promise<void> | undefined;
  let unblockWaiter: (() => void) | null = null;

  const backend = {
    waitUntilReady: vi.fn(async () => {}),
    close: vi.fn(async () => {
      if (!closingPromise) {
        closingPromise = Promise.resolve();
      }
      unblockWaiter?.();
      await closingPromise;
    }),
    get closing() {
      return closingPromise;
    },
    disconnect: vi.fn(async () => {
      unblockWaiter?.();
    }),
    setName: vi.fn(async () => {}),
    minimumBlockTimeout: 0.001,
    on: (
      event: 'ready' | 'error' | 'close',
      listener: (...args: any[]) => void,
    ) => {
      emitter.on(event, listener);
      return backend;
    },
    once: (
      event: 'ready' | 'error' | 'close',
      listener: (...args: any[]) => void,
    ) => {
      emitter.once(event, listener);
      return backend;
    },
    removeListener: (event: string, listener: (...args: any[]) => void) => {
      emitter.removeListener(event, listener);
      return backend;
    },
    qualifiedName: 'bull:test-queue',
    keys: {},
    toKey: (type: string) => `bull:test-queue:${type}`,
    moveToActive: vi.fn(async () => [undefined, undefined, 0, 0]),
    waitForJob: vi.fn(
      () =>
        new Promise<null>(resolve => {
          if (closingPromise) {
            resolve(null);
            return;
          }
          unblockWaiter = () => {
            unblockWaiter = null;
            resolve(null);
          };
        }),
    ),
    disconnectBlocking: vi.fn(async () => {
      unblockWaiter?.();
    }),
    reconnectBlocking: vi.fn(async () => {}),
    extendLocks: vi.fn(async () => []),
    moveStalledJobsToWait: vi.fn(async () => []),
    moveToCompleted: vi.fn(async () => ({
      result: undefined,
      finishedOn: Date.now(),
    })),
    isJobScheduler: vi.fn(async () => true),
    updateJobSchedulerNextMillis: vi.fn(async () => 'repeat:next:1'),
    ...overrides,
  } as unknown as IQueueBackend;

  return backend;
}

function createRepeatableJobJson(overrides: Partial<JobJson> = {}): JobJson {
  return {
    id: 'repeat:broken-scheduler:1798306422505',
    name: 'scheduled-task',
    data: JSON.stringify({ payload: 'ok' }),
    opts: {
      repeat: {
        pattern: '*/5 * * * *',
      },
      repeatJobKey: 'broken-scheduler',
    } as any,
    progress: 0,
    delay: 0,
    timestamp: Date.now(),
    attemptsMade: 0,
    attemptsStarted: 1,
    stalledCounter: 0,
    stacktrace: '[]',
    returnvalue: null as any,
    failedReason: '',
    repeatJobKey: 'broken-scheduler',
    ...overrides,
  };
}

function createTestWorker(
  backend: IQueueBackend,
  processor: Processor = async () => 'done',
  opts: Partial<WorkerOptions> = {},
): Worker<any, any, string, IQueueBackend> {
  return new Worker(
    'test-queue',
    processor,
    {
      autorun: false,
      connection: {},
      skipStalledCheck: true,
      skipLockRenewal: true,
      runRetryDelay: 1,
      ...opts,
    },
    () => backend,
  );
}

describe('Worker.nextJobFromJobData repeat scheduling failures', () => {
  it('returns the active job and emits active and one error when upsertJobScheduler throws', async () => {
    const backend = createMockBackend();
    const worker = createTestWorker(backend);
    const errors: Error[] = [];
    const activeJobs: Array<{ id?: string; prev: string }> = [];
    worker.on('error', err => errors.push(err));
    worker.on('active', (job, prev) => activeJobs.push({ id: job.id, prev }));

    const scheduler = await worker.jobScheduler;
    const upsertError = new Error('Invalid repeat metadata');
    vi.spyOn(scheduler, 'upsertJobScheduler').mockRejectedValue(upsertError);

    try {
      const jobData = createRepeatableJobJson();
      const job = await (worker as any).nextJobFromJobData(
        jobData,
        jobData.id,
        'lock-token-1',
      );

      expect(job).toBeDefined();
      expect(job.id).toBe(jobData.id);
      expect(job.token).toBe('lock-token-1');
      expect(activeJobs).toEqual([{ id: jobData.id, prev: 'waiting' }]);
      expect(errors).toHaveLength(1);
      expect(errors[0].message).toBe(
        'Failed to add repeatable job for next iteration: Invalid repeat metadata',
      );
    } finally {
      await worker.close();
    }
  });

  it('tracks lock, processes once, and completes an active repeatable job when repeatStrategy throws', async () => {
    const jobData = createRepeatableJobJson();
    let fetchCount = 0;
    const moveToCompleted = vi.fn(async () => ({
      result: undefined,
      finishedOn: Date.now(),
    }));
    const backend = createMockBackend({
      moveToActive: vi.fn(async () => {
        if (fetchCount++ === 0) {
          return [jobData, jobData.id, 0, 0] as any;
        }
        return [undefined, undefined, 0, 0] as any;
      }),
      moveToCompleted,
    });

    const processedIds: string[] = [];
    const errors: Error[] = [];
    const activeIds: string[] = [];
    const completedIds: string[] = [];

    let resolveCompleted!: () => void;
    const completedPromise = new Promise<void>(resolve => {
      resolveCompleted = resolve;
    });

    const worker = createTestWorker(
      backend,
      async job => {
        processedIds.push(job.id!);
        return 'processed-ok';
      },
      {
        settings: {
          repeatStrategy: () => {
            throw new Error('Custom repeatStrategy failure');
          },
        },
      },
    );

    const trackJobSpy = vi.spyOn((worker as any).lockManager, 'trackJob');
    const untrackJobSpy = vi.spyOn((worker as any).lockManager, 'untrackJob');

    worker.on('error', err => errors.push(err));
    worker.on('active', job => activeIds.push(job.id!));
    worker.on('completed', job => {
      completedIds.push(job.id!);
      resolveCompleted();
    });

    const runPromise = worker.run();
    try {
      await Promise.race([
        completedPromise,
        new Promise<never>((_, reject) =>
          setTimeout(
            () =>
              reject(
                new Error(
                  `Expected active repeatable job to complete once, but processedIds=${JSON.stringify(processedIds)}`,
                ),
              ),
            300,
          ),
        ),
      ]);
      await worker.close();
      await runPromise;

      expect(processedIds).toEqual([jobData.id]);
      expect(activeIds).toEqual([jobData.id]);
      expect(completedIds).toEqual([jobData.id]);
      expect(trackJobSpy).toHaveBeenCalledTimes(1);
      expect(trackJobSpy.mock.calls[0][0]).toBe(jobData.id);
      expect(untrackJobSpy).toHaveBeenCalled();
      expect(moveToCompleted).toHaveBeenCalledTimes(1);
      expect(errors).toHaveLength(1);
      expect(errors[0].message).toBe(
        'Failed to add repeatable job for next iteration: Custom repeatStrategy failure',
      );
    } finally {
      await worker.close();
    }
  });

  it('returns the active job and emits a single error when isJobScheduler throws a non-connection error', async () => {
    const legacyShapedKey = 'my-job:id-1:::*/5 * * * * *';
    const backend = createMockBackend({
      isJobScheduler: vi.fn(async () => {
        throw new Error('Scheduler probe failed');
      }),
    });
    const worker = createTestWorker(backend);
    const errors: Error[] = [];
    const activeIds: string[] = [];
    worker.on('error', err => errors.push(err));
    worker.on('active', job => activeIds.push(job.id!));

    try {
      const jobData = createRepeatableJobJson({
        repeatJobKey: legacyShapedKey,
        opts: {
          repeat: { pattern: '*/5 * * * * *' },
          repeatJobKey: legacyShapedKey,
        } as any,
      });
      const job = await (worker as any).nextJobFromJobData(
        jobData,
        jobData.id,
        'lock-token-2',
      );

      expect(job).toBeDefined();
      expect(job.id).toBe(jobData.id);
      expect(activeIds).toEqual([jobData.id]);
      expect(errors).toHaveLength(1);
      expect(errors[0].message).toBe(
        'Failed to add repeatable job for next iteration: Scheduler probe failed',
      );
    } finally {
      await worker.close();
    }
  });

  it('handles non-Error values thrown by repeatStrategy without dropping the active job', async () => {
    const backend = createMockBackend();
    const worker = createTestWorker(backend, async () => 'done', {
      settings: {
        repeatStrategy: () => {
          throw 'non-error strategy rejection';
        },
      },
    });
    const errors: Error[] = [];
    const activeIds: string[] = [];
    worker.on('error', err => errors.push(err));
    worker.on('active', job => activeIds.push(job.id!));

    try {
      const jobData = createRepeatableJobJson();
      const job = await (worker as any).nextJobFromJobData(
        jobData,
        jobData.id,
        'lock-token-3',
      );

      expect(job).toBeDefined();
      expect(job.id).toBe(jobData.id);
      expect(activeIds).toEqual([jobData.id]);
      expect(errors).toHaveLength(1);
      expect(errors[0].message).toBe(
        'Failed to add repeatable job for next iteration: non-error strategy rejection',
      );
    } finally {
      await worker.close();
    }
  });

  it('returns the next fetched repeatable job from handleCompleted when upsertJobScheduler throws', async () => {
    const nextJobData = createRepeatableJobJson({
      id: 'repeat:broken-scheduler:next',
    });
    const backend = createMockBackend({
      moveToCompleted: vi.fn(async () => ({
        result: [nextJobData, nextJobData.id, 0, 0],
        finishedOn: Date.now(),
      })),
    });
    const worker = createTestWorker(backend);
    const errors: Error[] = [];
    const activeIds: string[] = [];
    worker.on('error', err => errors.push(err));
    worker.on('active', job => activeIds.push(job.id!));

    const scheduler = await worker.jobScheduler;
    vi.spyOn(scheduler, 'upsertJobScheduler').mockRejectedValue(
      new Error('Next schedule failed'),
    );

    try {
      const currentJobData = createRepeatableJobJson({
        id: 'regular-job-1',
        repeatJobKey: undefined,
        opts: {} as any,
      });
      const currentJob = (worker as any).createJob(
        currentJobData,
        currentJobData.id,
      );

      const nextJob = await (worker as any).handleCompleted(
        'ok',
        currentJob,
        'lock-token-4',
        () => true,
      );

      expect(nextJob).toBeDefined();
      expect(nextJob.id).toBe(nextJobData.id);
      expect(nextJob.token).toBe('lock-token-4');
      expect(activeIds).toEqual([nextJobData.id]);
      expect(errors).toHaveLength(1);
      expect(errors[0].message).toBe(
        'Failed to add repeatable job for next iteration: Next schedule failed',
      );
    } finally {
      await worker.close();
    }
  });

  it('retries transient connection errors in upsertJobScheduler and returns the active job', async () => {
    const backend = createMockBackend();
    const worker = createTestWorker(backend, async () => 'done', {
      runRetryDelay: 1,
    });
    const errors: Error[] = [];
    const activeIds: string[] = [];
    worker.on('error', err => errors.push(err));
    worker.on('active', job => activeIds.push(job.id!));

    const scheduler = await worker.jobScheduler;
    const upsertSpy = vi
      .spyOn(scheduler, 'upsertJobScheduler')
      .mockRejectedValueOnce(new ConnectionClosedError())
      .mockResolvedValueOnce(undefined);

    try {
      const jobData = createRepeatableJobJson();
      const job = await (worker as any).nextJobFromJobData(
        jobData,
        jobData.id,
        'lock-token-5',
      );

      expect(upsertSpy).toHaveBeenCalledTimes(2);
      expect(job).toBeDefined();
      expect(job.id).toBe(jobData.id);
      expect(activeIds).toEqual([jobData.id]);
      expect(errors).toHaveLength(0);
    } finally {
      await worker.close();
    }
  });

  it('returns undefined without emitting an error when a connection error occurs while closing', async () => {
    const backend = createMockBackend();
    const worker = createTestWorker(backend, async () => 'done', {
      runRetryDelay: 1,
    });
    const errors: Error[] = [];
    const activeIds: string[] = [];
    worker.on('error', err => errors.push(err));
    worker.on('active', job => activeIds.push(job.id!));

    const scheduler = await worker.jobScheduler;
    vi.spyOn(scheduler, 'upsertJobScheduler').mockRejectedValue(
      new ConnectionClosedError(),
    );

    const closePromise = worker.close();
    const jobData = createRepeatableJobJson();
    const job = await (worker as any).nextJobFromJobData(
      jobData,
      jobData.id,
      'lock-token-6',
    );
    await closePromise;

    expect(job).toBeUndefined();
    expect(activeIds).toEqual([]);
    expect(errors).toHaveLength(0);
  });

  it('matches legacy repeatable key parity: emits one error, emits active, and returns the job', async () => {
    const legacyKey = 'legacy-name:legacy-id:::*/5 * * * * *';
    const backend = createMockBackend({
      isJobScheduler: vi.fn(async () => false),
    });
    const worker = createTestWorker(backend);
    const errors: Error[] = [];
    const activeIds: string[] = [];
    worker.on('error', err => errors.push(err));
    worker.on('active', job => activeIds.push(job.id!));

    try {
      const jobData = createRepeatableJobJson({
        repeatJobKey: legacyKey,
        opts: {
          repeat: { pattern: '*/5 * * * * *' },
          repeatJobKey: legacyKey,
        } as any,
      });
      const job = await (worker as any).nextJobFromJobData(
        jobData,
        jobData.id,
        'lock-token-7',
      );

      expect(job).toBeDefined();
      expect(job.id).toBe(jobData.id);
      expect(activeIds).toEqual([jobData.id]);
      expect(errors).toHaveLength(1);
      expect(errors[0].message).toContain(
        'Failed to add repeatable job for next iteration:',
      );
      expect(errors[0].message).toContain(
        'Legacy repeatable job metadata is not supported in BullMQ v6',
      );
    } finally {
      await worker.close();
    }
  });
});
