/**
 * Redis-only tests for `Worker`.
 *
 * These exercise Redis-specific internals (raw event-stream length via `xlen`,
 * etc.) that have no backend-agnostic equivalent. They live in a dedicated
 * `*.redis.test.ts` suite excluded from the cross-backend runs.
 */
import {
  getRedisClient,
  getRedisVersion,
  getDatabaseType,
  getBlockingRedisClient,
} from './utils/get-redis-client';
import * as sinon from 'sinon';
import {
  describe,
  beforeEach,
  afterEach,
  beforeAll,
  afterAll,
  it,
  expect,
} from 'vitest';

import {
  Queue,
  QueueEvents,
  Job,
  RedisQueueBackend,
  Worker,
  WaitingChildrenError,
} from '../src/classes';
import { IRedisClient } from '../src/interfaces';
import { KeepJobs } from '../src/types';
import {
  delay,
  isRedisVersionLowerThan,
  randomUUID,
  removeAllQueueData,
} from '../src/utils';
import { createTestConnection } from './utils/connection-factory';

const NoopProc = () => Promise.resolve();

describe('workers (redis-only)', () => {
  const prefix = process.env.BULLMQ_TEST_PREFIX || 'bull';

  let queue: Queue;
  let queueEvents: QueueEvents;
  let queueName: string;

  let connection: IRedisClient;
  beforeAll(async () => {
    connection = createTestConnection();
  });

  beforeEach(async () => {
    queueName = `test-${randomUUID()}`;
    queue = new Queue(queueName, { connection, prefix });
    queueEvents = new QueueEvents(queueName, { connection, prefix });
    await queueEvents.waitUntilReady();
  });

  afterEach(async () => {
    await queue.close();
    await queueEvents.close();
    await removeAllQueueData(createTestConnection(), queueName);
  });

  afterAll(async function () {
    await connection.quit();
  });

  it('should cap progress events', async () => {
    let processor;

    const maxEvents = 10;
    const numUpdateProgress = 500;

    const trimmedEventsQueue = new Queue(queueName, {
      connection,
      prefix,
      streams: { events: { maxLen: maxEvents } },
    });

    const job = await trimmedEventsQueue.add('test', { foo: 'bar' });
    expect(job.id).toBeTruthy();
    expect(job.data.foo).toEqual('bar');

    const processing = new Promise<void>((resolve, reject) => {
      processor = async (job: Job) => {
        try {
          expect(job.data.foo).toBe('bar');

          for (let i = 0; i < numUpdateProgress; i++) {
            await job.updateProgress(42);
          }
          resolve();
        } catch (err) {
          reject(err);
        }
      };
    });

    const worker = new Worker(queueName, processor, { connection, prefix });
    await worker.waitUntilReady();

    await processing;

    const eventsLength = await (
      await getRedisClient(trimmedEventsQueue)
    ).xlen(trimmedEventsQueue.keys.events);

    expect(eventsLength).toBeLessThan(numUpdateProgress + 10);
    expect(eventsLength).toBeGreaterThanOrEqual(maxEvents);

    await worker.close();
    await trimmedEventsQueue.close();
  });

  it('do not call moveToActive more than concurrency factor + 1', async () => {
    const numJobs = 57;
    const concurrency = 13;
    let completedJobs = 0;
    const worker = new Worker(
      queueName,
      async job => {
        expect(job.data.foo).toBe('bar');
        await delay(250);
      },
      { connection, prefix, concurrency },
    );
    await worker.waitUntilReady();

    // Add spy to worker.moveToActive
    const spy = sinon.spy(worker as any, 'moveToActive');
    const bclientSpy = sinon.spy(
      await getBlockingRedisClient(worker),
      'bzpopmin',
    );

    const jobsData: { name: string; data: any }[] = [];
    for (let j = 0; j < numJobs; j++) {
      jobsData.push({
        name: 'test',
        data: { foo: 'bar' },
      });
    }

    await queue.addBulk(jobsData);

    expect(bclientSpy.callCount).toBeGreaterThanOrEqual(0);
    expect(bclientSpy.callCount).toBeLessThanOrEqual(1);

    await new Promise<void>(resolve => {
      worker.on('completed', () => {
        completedJobs++;
        if (completedJobs == numJobs) {
          resolve();
        }
      });
    });

    // Check moveToActive was called only concurrency times
    expect(spy.callCount).toBe(concurrency + 1);
    expect(bclientSpy.callCount).toBe(2);

    await worker.close();
  });

  it('do not call moveToActive more than number of jobs + 2', async () => {
    const numJobs = 50;
    let completedJobs = 0;

    const jobs: Promise<Job>[] = [];
    for (let i = 0; i < numJobs; i++) {
      jobs.push(queue.add('test', { foo: 'bar' }));
    }

    await Promise.all(jobs);

    const worker = new Worker(
      queueName,
      async job => {
        expect(job.data.foo).toBe('bar');
        await delay(250);
      },
      { connection, prefix, concurrency: 100, autorun: false },
    );

    // Add spy to worker.moveToActive
    const spy = sinon.spy(worker as any, 'moveToActive');
    const bclientSpy = sinon.spy(
      await getBlockingRedisClient(worker),
      'bzpopmin',
    );
    await worker.waitUntilReady();

    expect(bclientSpy.callCount).toBe(0);

    const processing = new Promise<void>(resolve => {
      worker.on('completed', () => {
        completedJobs++;
        if (completedJobs == numJobs) {
          resolve();
        }
      });
    });

    worker.run();

    await processing;

    expect(completedJobs).toBe(numJobs);
    expect(bclientSpy.callCount).toBe(2);

    // Check moveToActive was called numJobs + 2 times
    expect(spy.callCount).toBe(numJobs + 2);

    await worker.close();
  });

  describe('when 0.002 is used as blocktimeout', () => {
    it('should not block forever', async () => {
      const worker = new Worker(queueName, NoopProc, {
        connection,
        prefix,
      });
      await worker.waitUntilReady();
      const client = await getRedisClient(worker);
      if (isRedisVersionLowerThan(getRedisVersion(worker), '7.0.8', 'redis')) {
        await client.bzpopmin(`key`, 0.002);
      } else {
        await client.bzpopmin(`key`, 0.001);
      }

      expect(true).toBe(true);
      await worker.close();
    });
  });

  describe('when the server reports a version that should block for 1ms but does not (#3516)', () => {
    // AWS ElastiCache reports Redis 7.1.0, which is newer than the 7.0.8 fix
    // for redis/redis#11688, yet a BZPOPMIN with a 0.001s timeout still blocks
    // forever there. The worker must not trust the reported version for this.
    it('never sends a block timeout below 0.002 to bzpopmin', async () => {
      const worker = new Worker(queueName, NoopProc, {
        connection,
        prefix,
        autorun: false,
      });
      await worker.waitUntilReady();

      // Simulate the capabilities detected from ElastiCache's reported version.
      const backend = worker.getBackend() as RedisQueueBackend;
      for (const conn of [backend.connection, backend.blockingConnection]) {
        if (conn) {
          conn.capabilities = { canDoubleTimeout: true, canBlockFor1Ms: true };
        }
      }

      const bzpopmin = sinon.spy(
        await getBlockingRedisClient(worker),
        'bzpopmin',
      );
      // Freeze the clock so the next delayed job is due in exactly 1ms, the
      // case that used to produce a 0.001s block timeout.
      const now = Date.now();
      const clock = sinon.useFakeTimers({ now, toFake: ['Date'] });

      try {
        expect(worker.minimumBlockTimeout).toBe(0.002);
        expect(worker['getBlockTimeout'](now + 1)).toBe(0.002);

        await worker['waitForJob'](now + 1);

        expect(bzpopmin.calledOnce).toBe(true);
        expect(bzpopmin.firstCall.args[1]).toBe(0.002);
      } finally {
        clock.restore();
        bzpopmin.restore();
        await worker.close();
      }
    });
  });

  it('should trim a backlog over the kept count in batches of the oldest jobs', async () => {
    const backlog = 1500;
    const count = 100;
    const client = await getRedisClient(queue);
    const completedKey = `${prefix}:${queueName}:completed`;
    const jobKey = (i: number) => `${prefix}:${queueName}:old-${i}`;

    // Jobs that finished before a count was set, oldest first.
    for (let i = 0; i < backlog; i++) {
      await client.hset(jobKey(i), { name: 'test', data: '{}' });
      await client.zadd(completedKey, i + 1, `old-${i}`);
    }

    const worker = new Worker(queueName, async () => {}, {
      connection,
      prefix,
      autorun: false,
      removeOnComplete: { count },
    });
    await worker.waitUntilReady();

    const finishOneJob = async () => {
      const token = randomUUID();
      await queue.add('test', {});
      const job = (await worker.getNextJob(token)) as Job;
      await job.moveToCompleted(null, token, false);
    };

    // A single finished job removes at most 1000 jobs, starting by the oldest.
    await finishOneJob();
    expect(await queue.getCompletedCount()).toBe(backlog + 1 - 1000);
    expect(await client.exists(jobKey(0))).toBe(0);
    expect(await client.exists(jobKey(999))).toBe(0);
    expect(await client.exists(jobKey(1000))).toBe(1);

    // The next one removes the rest, and then the count is kept.
    await finishOneJob();
    expect(await queue.getCompletedCount()).toBe(count);

    await finishOneJob();
    expect(await queue.getCompletedCount()).toBe(count);

    await worker.close();
  });

  it('should apply a custom limit when trimming a backlog over the kept count', async () => {
    const backlog = 20;
    const count = 5;
    const limit = 3;
    const client = await getRedisClient(queue);
    const completedKey = `${prefix}:${queueName}:completed`;
    const jobKey = (i: number) => `${prefix}:${queueName}:old-${i}`;

    // Jobs that finished just now, oldest first, so none is removed by age.
    const firstFinishedOn = Date.now() - backlog;
    for (let i = 0; i < backlog; i++) {
      await client.hset(jobKey(i), { name: 'test', data: '{}' });
      await client.zadd(completedKey, firstFinishedOn + i, `old-${i}`);
    }

    const worker = new Worker(queueName, async () => {}, {
      connection,
      prefix,
      autorun: false,
      removeOnComplete: { age: 24 * 3600, count, limit },
    });
    await worker.waitUntilReady();

    const token = randomUUID();
    await queue.add('test', {});
    const job = (await worker.getNextJob(token)) as Job;
    await job.moveToCompleted(null, token, false);

    // Only the oldest `limit` jobs are removed, together with their data.
    expect(await queue.getCompletedCount()).toBe(backlog + 1 - limit);
    for (let i = 0; i < backlog; i++) {
      expect(await client.exists(jobKey(i))).toBe(i < limit ? 0 : 1);
    }

    await worker.close();
  });

  describe('when a limit is set on the jobs removed per finished job', () => {
    const backlog = 20;

    // Finishes one job on top of a backlog of jobs that finished `finishedAgo`
    // milliseconds ago, and returns which jobs of the backlog are left.
    const finishOneJob = async (
      removeOnComplete: KeepJobs,
      finishedAgo: (i: number) => number,
    ) => {
      const client = await getRedisClient(queue);
      const completedKey = `${prefix}:${queueName}:completed`;
      const jobKey = (i: number) => `${prefix}:${queueName}:old-${i}`;
      const now = Date.now();
      for (let i = 0; i < backlog; i++) {
        await client.hset(jobKey(i), { name: 'test', data: '{}' });
        await client.zadd(completedKey, now - finishedAgo(i), `old-${i}`);
      }

      const worker = new Worker(queueName, async () => {}, {
        connection,
        prefix,
        autorun: false,
        removeOnComplete,
      });
      await worker.waitUntilReady();

      const token = randomUUID();
      await queue.add('test', {});
      const job = (await worker.getNextJob(token)) as Job;
      await job.moveToCompleted(null, token, false);
      await worker.close();

      const left: number[] = [];
      for (let i = 0; i < backlog; i++) {
        if (await client.exists(jobKey(i))) {
          left.push(i);
        }
      }
      // The finished job itself is always kept.
      expect(await queue.getCompletedCount()).toBe(left.length + 1);
      return left;
    };

    const hoursAgo = (hours: number) => (i: number) =>
      hours * 3600 * 1000 + backlog - i;

    it('should share the limit between age and count', async () => {
      const left = await finishOneJob(
        { age: 60, count: 2, limit: 3 },
        hoursAgo(1),
      );
      expect(left).toHaveLength(backlog - 3);
    });

    it('should use what age leaves of the limit for count', async () => {
      // Only the 2 oldest jobs are past the age.
      const left = await finishOneJob({ age: 60, count: 5, limit: 6 }, i =>
        i < 2 ? hoursAgo(1)(i) : backlog - i,
      );
      expect(left).toEqual(Array.from({ length: 14 }, (_, i) => i + 6));
    });

    it('should apply the limit when only count is set', async () => {
      const left = await finishOneJob({ count: 5, limit: 3 }, hoursAgo(1));
      expect(left).toEqual(Array.from({ length: 17 }, (_, i) => i + 3));
    });

    it.each<KeepJobs>([
      { age: 60, limit: 0 },
      { count: 2, limit: 0 },
      { age: 60, count: 2, limit: 0 },
    ])('should not remove any job with %o', async removeOnComplete => {
      const left = await finishOneJob(removeOnComplete, hoursAgo(1));
      expect(left).toHaveLength(backlog);
    });
  });

  it('should not leave orphaned job data when limit is less than removable jobs', async () => {
    const limit = 2;
    const age = 1; // 1 second
    const totalJobs = 10;

    const worker = new Worker(queueName, async () => {}, {
      connection,
      prefix,
      removeOnComplete: { age, limit },
      concurrency: 1,
    });
    await worker.waitUntilReady();

    const initialJobIds: string[] = [];
    for (let i = 0; i < totalJobs; i++) {
      const job = await queue.add('test', { phase: 1, i });
      initialJobIds.push(job.id!);
    }

    await new Promise<void>(resolve => {
      const checkCompleted = async () => {
        const counts = await queue.getJobCounts('completed');
        if (counts.completed >= totalJobs) {
          resolve();
        } else {
          setTimeout(checkCompleted, 50);
        }
      };
      checkCompleted();
    });

    await delay(age * 1000 + 500);

    const triggerJob = await queue.add('test', { phase: 2, trigger: true });

    await new Promise<void>(resolve => {
      const checkCompleted = async () => {
        const job = await queue.getJob(triggerJob.id!);
        if (job?.finishedOn) {
          resolve();
        } else {
          setTimeout(checkCompleted, 50);
        }
      };
      checkCompleted();
    });

    await delay(200);

    const client = await getRedisClient(queue);

    const existingJobKeys = await Promise.all(
      initialJobIds.map(async jobId => {
        const exists = await client.exists(`${prefix}:${queue.name}:${jobId}`);
        return exists;
      }),
    );
    const orphanedCount = existingJobKeys.reduce(
      (sum, exists) => sum + exists,
      0,
    );

    const initialJobsInSet = await Promise.all(
      initialJobIds.map(async jobId => {
        const score = await client.zscore(
          `${prefix}:${queue.name}:completed`,
          jobId,
        );
        return score !== null ? 1 : 0;
      }),
    );
    const initialJobsInSetCount = initialJobsInSet.reduce(
      (sum, v) => sum + v,
      0,
    );

    expect(orphanedCount).toBe(initialJobsInSetCount);

    await worker.close();
  });

  describe('when prioritized jobs are added', () => {
    describe('when priority counter is having a high number', () => {
      it('should process jobs by priority', async () => {
        let processor;

        const numJobsPerPriority = 6;

        const jobs = Array.from(Array(18).keys()).map(index => ({
          name: 'test',
          data: { p: (index % 3) + 1 },
          opts: {
            priority: (index % 3) + 1,
          },
        }));
        await queue.addBulk(jobs);
        const client = await getRedisClient(queue);
        await client.incrby(`${prefix}:${queue.name}:pc`, 2147483648);
        await queue.addBulk(jobs);

        let currentPriority = 1;
        let counter = 0;
        let total = 0;
        const countersPerPriority = {};

        const processing = new Promise<void>((resolve, reject) => {
          processor = async (job: Job) => {
            await delay(10);
            try {
              if (countersPerPriority[job.data.p]) {
                expect(countersPerPriority[job.data.p]).toBeLessThan(+job.id!);
              }

              countersPerPriority[job.data.p] = +job.id!;
              expect(job.id).toBeTruthy();
              expect(job.data.p).toEqual(currentPriority);
            } catch (err) {
              reject(err);
            }

            total++;
            if (++counter === numJobsPerPriority * 2) {
              currentPriority++;
              counter = 0;

              if (currentPriority === 4 && total === numJobsPerPriority * 6) {
                resolve();
              }
            }
          };
        });

        const worker = new Worker(queueName, processor, { connection, prefix });
        await worker.waitUntilReady();

        await processing;

        await worker.close();
      });
    });
  });

  it('keeps locks for all the jobs that are processed concurrently', async () => {
    const concurrency = 57;

    const lockKey = (jobId: string) => `${prefix}:${queueName}:${jobId}:lock`;
    const client = await getRedisClient(queue);

    let worker: Worker;

    const processing = new Promise<void>((resolve, reject) => {
      let count = 0;
      worker = new Worker(
        queueName,
        async job => {
          try {
            const lock = await client.get(lockKey(job.id!));
            expect(lock).toBeTruthy();

            await delay(2000);

            const renewedLock = await client.get(lockKey(job.id!));
            expect(renewedLock).toEqual(lock);

            count++;

            if (count === concurrency) {
              resolve();
            }
          } catch (err) {
            reject(err);
          }
        },
        { connection, prefix, lockDuration: 250, concurrency },
      );
    });

    await worker!.waitUntilReady();

    await Promise.all(
      Array.from({ length: concurrency }).map(() =>
        queue.add('test', { bar: 'baz' }),
      ),
    );

    await processing;

    await worker!.close();
  });

  it('emits error if lock is lost', async () => {
    const worker = new Worker(
      queueName,
      async () => {
        return delay(1250);
      },
      {
        connection,
        prefix,
        lockDuration: 1000,
        lockRenewTime: 3000, // The lock will not be updated in time
      },
    );
    await worker.waitUntilReady();

    const job = await queue.add('test', { bar: 'baz' });

    const errorMessage = `Missing lock for job ${job.id}. moveToFinished`;
    const workerError = new Promise<void>((resolve, reject) => {
      worker.once('error', error => {
        try {
          expect(error.message).toBe(errorMessage);
          resolve();
        } catch (err) {
          reject(err);
        }
      });
    });

    await workerError;

    await worker.close();
  });

  it('emits error if lock is "stolen"', async function () {
    const connection = createTestConnection();

    const worker = new Worker(
      queueName,
      async job => {
        connection.set(`${prefix}:${queueName}:${job.id}:lock`, 'foo');
        return delay(2000);
      },
      { connection, prefix },
    );
    await worker.waitUntilReady();

    const job = await queue.add('test', { bar: 'baz' });

    const errorMessage = `Lock mismatch for job ${job.id}. Cmd moveToFinished from active`;
    const workerError = new Promise<void>((resolve, reject) => {
      worker.once('error', error => {
        try {
          expect(error.message).toBe(errorMessage);
          resolve();
        } catch (err) {
          reject(err);
        }
      });
    });

    await workerError;

    await worker.close();
    await connection.quit();
  });

  it('deletes token after moving jobs to delayed', async () => {
    const worker = new Worker(
      queueName,
      async job => {
        if (job.attemptsMade !== 2) {
          throw new Error('error');
        }
        return delay(100);
      },
      {
        connection,
        prefix,
        lockDuration: 10000,
        lockRenewTime: 3000, // The lock will not be updated
      },
    );
    await worker.waitUntilReady();

    const client = await getRedisClient(queue);

    const job = await queue.add(
      'test',
      { bar: 'baz' },
      { attempts: 3, backoff: 100 },
    );

    worker.on('failed', async () => {
      const token = await client.get(`${prefix}:${queueName}:${job.id}:lock`);
      expect(token).toBeNull();
    });

    const workerCompleted = new Promise<void>(resolve => {
      worker.once('completed', () => {
        resolve();
      });
    });

    await workerCompleted;

    const token = await client.get(`${prefix}:${queueName}:${job.id}:lock`);

    expect(token).toBeNull();

    await worker.close();
  });

  it('should clear job from stalled set when job completed', async () => {
    const client = await getRedisClient(queue);
    const worker = new Worker(
      queueName,
      async () => {
        return delay(100);
      },
      { connection, prefix, stalledInterval: 10 },
    );
    await worker.waitUntilReady();

    await queue.add('test', { foo: 'bar' });

    const allStalled = new Promise<void>(resolve => {
      worker.once('completed', async () => {
        const stalled = await client.scard(`${prefix}:${queueName}:stalled`);
        expect(stalled).toBe(0);
        resolve();
      });
    });

    await allStalled;

    await worker.close();
  });

  // These step-job tests are Redis-coupled: a child created at runtime sets its
  // parent queue to `${prefix}:${parentQueueName}`, which only matches the
  // qualified name on the Redis backend (PG's qualified name has no prefix).
  describe('when creating children at runtime', () => {
    it('should wait children as one step of the parent job', async () => {
      const parentQueueName = `parent-queue-${randomUUID()}`;
      const parentQueue = new Queue(parentQueueName, { connection, prefix });

      enum Step {
        Initial,
        Second,
        Third,
        Finish,
      }

      let waitingChildrenStepExecutions = 0;

      const worker = new Worker(
        parentQueueName,
        async (job, token) => {
          let step = job.data.step;
          while (step !== Step.Finish) {
            switch (step) {
              case Step.Initial: {
                await queue.add(
                  'child-1',
                  { foo: 'bar' },
                  { parent: { id: job.id!, queue: job.queueQualifiedName } },
                );
                await job.updateData({ step: Step.Second });
                step = Step.Second;
                break;
              }
              case Step.Second: {
                await queue.add(
                  'child-2',
                  { foo: 'bar' },
                  {
                    parent: {
                      id: job.id,
                      queue: `${prefix}:${parentQueueName}`,
                    },
                  },
                );
                await job.updateData({ step: Step.Third });
                step = Step.Third;
                break;
              }
              case Step.Third: {
                waitingChildrenStepExecutions++;
                const shouldWait = await job.moveToWaitingChildren(token);
                if (!shouldWait) {
                  await job.updateData({ step: Step.Finish });
                  step = Step.Finish;
                  return Step.Finish;
                } else {
                  throw new WaitingChildrenError();
                }
              }
              default: {
                throw new Error('invalid step');
              }
            }
          }
        },
        { connection, prefix },
      );
      const childrenWorker = new Worker(queueName, async () => delay(200), {
        connection,
        prefix,
      });
      await childrenWorker.waitUntilReady();
      await worker.waitUntilReady();

      await parentQueue.add(
        'test',
        { step: Step.Initial },
        { attempts: 3, backoff: 1000 },
      );

      await new Promise<void>((resolve, reject) => {
        worker.on('completed', job => {
          expect(job.returnvalue).toBe(Step.Finish);
          resolve();
        });
        worker.on('error', () => reject());
      });

      expect(waitingChildrenStepExecutions).toBe(2);
      await worker.close();
      await childrenWorker.close();
      await parentQueue.close();
      await removeAllQueueData(createTestConnection(), parentQueueName);
    });

    describe('when skip attempt option is provided as true', () => {
      it('should wait children as one step of the parent job whithout incrementing attemptMade', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const parentQueue = new Queue(parentQueueName, { connection, prefix });

        enum Step {
          Initial,
          Second,
          Third,
          Finish,
        }

        let waitingChildrenStepExecutions = 0;

        const worker = new Worker(
          parentQueueName,
          async (job, token) => {
            let step = job.data.step;
            while (step !== Step.Finish) {
              switch (step) {
                case Step.Initial: {
                  await queue.add(
                    'child-1',
                    { foo: 'bar' },
                    { parent: { id: job.id!, queue: job.queueQualifiedName } },
                  );
                  await job.updateData({ step: Step.Second });
                  step = Step.Second;
                  break;
                }
                case Step.Second: {
                  await queue.add(
                    'child-2',
                    { foo: 'bar' },
                    {
                      parent: {
                        id: job.id!,
                        queue: `${prefix}:${parentQueueName}`,
                      },
                    },
                  );
                  await job.updateData({ step: Step.Third });
                  step = Step.Third;
                  break;
                }
                case Step.Third: {
                  waitingChildrenStepExecutions++;
                  const shouldWait = await job.moveToWaitingChildren(token!);
                  if (!shouldWait) {
                    await job.updateData({ step: Step.Finish });
                    step = Step.Finish;
                    return Step.Finish;
                  } else {
                    throw new WaitingChildrenError();
                  }
                }
                default: {
                  throw new Error('invalid step');
                }
              }
            }
          },
          { connection, prefix },
        );
        const childrenWorker = new Worker(queueName, async () => delay(200), {
          connection,
          prefix,
        });
        await childrenWorker.waitUntilReady();
        await worker.waitUntilReady();

        await parentQueue.add(
          'test',
          { step: Step.Initial },
          { attempts: 3, backoff: 1000 },
        );

        await new Promise<void>((resolve, reject) => {
          worker.on('completed', job => {
            expect(job.returnvalue).toBe(Step.Finish);
            expect(job.attemptsMade).toEqual(1);
            expect(job.attemptsStarted).toEqual(2);
            resolve();
          });
          worker.on('error', () => reject());
        });

        expect(waitingChildrenStepExecutions).toBe(2);
        await worker.close();
        await childrenWorker.close();
        await parentQueue.close();
        await removeAllQueueData(createTestConnection(), parentQueueName);
      });
    });
  });

  describe('Manually process jobs', () => {
    describe('when move job to waiting-children', () => {
      it('allows to move parent job to waiting-children', async () => {
        const values = [
          { idx: 0, bar: 'something' },
          { idx: 1, baz: 'something' },
          { idx: 2, qux: 'something' },
        ];
        const client = await getRedisClient(queue);
        const parentToken = 'parent-token';
        const parentToken2 = 'parent-token2';
        const childToken = 'child-token';

        const parentQueueName = `parent-queue-${randomUUID()}`;

        const parentQueue = new Queue(parentQueueName, { connection, prefix });
        const parentWorker = new Worker(parentQueueName, null, {
          connection,
          prefix,
        });
        const childrenWorker = new Worker(queueName, null, {
          connection,
          prefix,
        });

        const data = { foo: 'bar' };
        await Job.create(parentQueue, 'testDepend', data);
        const parent = (await parentWorker.getNextJob(parentToken)) as Job;
        const currentState = await parent.getState();

        expect(currentState).toBe('active');

        await Job.create(queue, 'testJob1', values[0], {
          parent: {
            id: parent.id!,
            queue: `${prefix}:${parentQueueName}`,
          },
        });
        await Job.create(queue, 'testJob2', values[1], {
          parent: {
            id: parent.id!,
            queue: `${prefix}:${parentQueueName}`,
          },
        });
        await Job.create(queue, 'testJob3', values[2], {
          parent: {
            id: parent.id!,
            queue: `${prefix}:${parentQueueName}`,
          },
        });
        const { unprocessed: unprocessed1 } = await parent.getDependencies();

        expect(unprocessed1).toHaveLength(3);

        const child1 = (await childrenWorker.getNextJob(childToken)) as Job;
        const child2 = (await childrenWorker.getNextJob(childToken)) as Job;
        const child3 = (await childrenWorker.getNextJob(childToken)) as Job;
        const isActive1 = await child1.isActive();

        expect(isActive1).toBe(true);

        await child1.moveToCompleted('return value1', childToken);
        const { processed: processed2, unprocessed: unprocessed2 } =
          await parent.getDependencies();
        const movedToWaitingChildren = await parent.moveToWaitingChildren(
          parentToken,
          {
            child: {
              id: child3.id!,
              queue: `${prefix}:${queueName}`,
            },
          },
        );

        const token = await client.get(
          `${prefix}:${queueName}:${parent.id}:lock`,
        );
        expect(token).toBeNull();
        expect(processed2).toEqual({
          [`${prefix}:${queueName}:${child1.id}`]: 'return value1',
        });
        expect(unprocessed2).toHaveLength(2);
        expect(movedToWaitingChildren).toBe(true);

        const isActive2 = await child2.isActive();

        expect(isActive2).toBe(true);

        await child2.moveToCompleted('return value2', childToken);
        const { processed: processed3, unprocessed: unprocessed3 } =
          await parent.getDependencies();
        const isWaitingChildren1 = await parent.isWaitingChildren();
        const { processed: processedCount, unprocessed: unprocessedCount } =
          await parent.getDependenciesCount();

        expect(processed3).toEqual({
          [`${prefix}:${queueName}:${child1.id}`]: 'return value1',
          [`${prefix}:${queueName}:${child2.id}`]: 'return value2',
        });
        expect(processedCount).toBe(2);
        expect(unprocessed3).toHaveLength(1);
        expect(unprocessedCount).toBe(1);
        expect(isWaitingChildren1).toBe(true);

        const isActive3 = await child3.isActive();

        expect(isActive3).toBe(true);

        await child3.moveToCompleted('return value3', childToken);
        const { processed: processed4, unprocessed: unprocessed4 } =
          await parent.getDependencies();
        const isWaitingChildren2 = await parent.isWaitingChildren();

        expect(isWaitingChildren2).toBe(false);
        const updatedParent = (await parentWorker.getNextJob(
          parentToken2,
        )) as Job;
        const movedToWaitingChildren2 =
          await updatedParent.moveToWaitingChildren(parentToken2);

        expect(processed4).toEqual({
          [`${prefix}:${queueName}:${child1.id}`]: 'return value1',
          [`${prefix}:${queueName}:${child2.id}`]: 'return value2',
          [`${prefix}:${queueName}:${child3.id}`]: 'return value3',
        });
        expect(unprocessed4).toHaveLength(0);
        expect(movedToWaitingChildren2).toBe(false);

        await childrenWorker.close();
        await parentWorker.close();

        await parentQueue.close();
        await removeAllQueueData(createTestConnection(), parentQueueName);
      });
    });

    it('should get paginated unprocessed dependencies keys', async () => {
      const value = { bar: 'something' };
      const parentToken = 'parent-token';

      const parentQueueName = `parent-queue-${randomUUID()}`;

      const parentQueue = new Queue(parentQueueName, { connection, prefix });
      const parentWorker = new Worker(parentQueueName, null, {
        connection,
        prefix,
      });
      const childrenWorker = new Worker(queueName, null, {
        connection,
        prefix,
      });

      const data = { foo: 'bar' };
      await Job.create(parentQueue, 'parent', data);
      const parent = (await parentWorker.getNextJob(parentToken)) as Job;
      const currentState = await parent.getState();

      expect(currentState).toBe('active');

      await Promise.all(
        Array.from(Array(65).keys()).map((index: number) => {
          return Job.create(
            queue,
            `child${index}`,
            { idx: index, ...value },
            {
              parent: {
                id: parent.id!,
                queue: `${prefix}:${parentQueueName}`,
              },
            },
          );
        }),
      );

      const { nextUnprocessedCursor: nextCursor1, unprocessed: unprocessed1 } =
        await parent.getDependencies({
          unprocessed: {
            cursor: 0,
            count: 50,
          },
        });

      if (
        isRedisVersionLowerThan(
          getRedisVersion(childrenWorker),
          '7.2.0',
          getDatabaseType(childrenWorker),
        ) ||
        getDatabaseType(childrenWorker) === 'dragonfly'
      ) {
        expect(unprocessed1!.length).toBeGreaterThanOrEqual(50);
        expect(nextCursor1).not.toBe(0);
      } else {
        expect(unprocessed1!.length).toBe(65);
        expect(nextCursor1).toBe(0);
      }

      const { nextUnprocessedCursor: nextCursor2, unprocessed: unprocessed2 } =
        await parent.getDependencies({
          unprocessed: {
            cursor: nextCursor1,
            count: 50,
          },
        });

      if (
        isRedisVersionLowerThan(
          getRedisVersion(childrenWorker),
          '7.2.0',
          getDatabaseType(childrenWorker),
        ) ||
        getDatabaseType(childrenWorker) === 'dragonfly'
      ) {
        expect(unprocessed2!.length).toBeLessThanOrEqual(15);
        expect(nextCursor2).toBe(0);
      } else {
        expect(unprocessed2!.length).toBe(65);
        expect(nextCursor2).toBe(0);
      }

      expect(nextCursor2).toBe(0);

      await Promise.all(
        Array.from(Array(64).keys()).map((index: number) => {
          return Job.create(
            queue,
            `child${index}`,
            { idx: index, ...value },
            {
              parent: {
                id: parent.id!,
                queue: `${prefix}:${parentQueueName}`,
              },
            },
          );
        }),
      );

      const { nextUnprocessedCursor: nextCursor3, unprocessed: unprocessed3 } =
        await parent.getDependencies({
          unprocessed: {
            cursor: 0,
            count: 50,
          },
        });

      expect(unprocessed3!.length).toBeGreaterThanOrEqual(50);
      expect(nextCursor3).not.toBe(0);

      await childrenWorker.close();
      await parentWorker.close();

      await parentQueue.close();
      await removeAllQueueData(createTestConnection(), parentQueueName);
    });
  });
});
