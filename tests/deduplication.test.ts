import {
  describe,
  beforeEach,
  afterEach,
  beforeAll,
  afterAll,
  it,
  expect,
} from 'vitest';

import { FlowProducer, Job, Queue, QueueEvents, Worker } from '../src/classes';
import { IRedisClient } from '../src/interfaces';
import { createTestConnection } from './utils/connection-factory';
import { cleanupQueue } from './utils/cleanup-queue';
import { getRedisClient } from './utils/get-redis-client';
import { streamEntriesToEvents } from './utils/stream-events';
import { delay, randomUUID } from '../src/utils';

/**
 * Move a waiting job onto the active list at a chosen position, or leave it
 * waiting while other ids occupy active. Uses a Lua command so every Redis
 * adapter can run the same setup.
 */
async function placeOnActiveList(
  client: IRedisClient,
  waitKey: string,
  activeKey: string,
  jobId: string,
  position: 'head' | 'tail' | 'absent',
  others: string[],
): Promise<void> {
  const command = 'placeOnActiveList';
  client.defineCommand(command, {
    numberOfKeys: 2,
    lua: `
      local waitKey = KEYS[1]
      local activeKey = KEYS[2]
      local position = ARGV[1]
      local jobId = ARGV[2]
      redis.call('DEL', activeKey)
      if position ~= 'absent' then
        redis.call('LREM', waitKey, 1, jobId)
      end
      if position == 'head' then
        redis.call('LPUSH', activeKey, jobId)
      end
      for i = 3, #ARGV do
        redis.call('RPUSH', activeKey, ARGV[i])
      end
      if position == 'tail' then
        redis.call('RPUSH', activeKey, jobId)
      end
      return 1
    `,
  });
  await client.runCommand(command, [
    waitKey,
    activeKey,
    position,
    jobId,
    ...others,
  ]);
}

describe('deduplication', () => {
  const prefix = process.env.BULLMQ_TEST_PREFIX || 'bull';

  // TODO: Move timeout to test options: { timeout: 8000 }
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
    await queue.waitUntilReady();
    await queueEvents.waitUntilReady();
  });

  afterEach(async () => {
    await queue.close();
    await queueEvents.close();
    await cleanupQueue(queueName);
  });

  afterAll(async function () {
    await connection.quit();
  });

  describe('when job is deduplicated when added again with same deduplication id', () => {
    it('emits deduplicated event', async () => {
      const testName = 'test';
      const dedupId = 'dedupId';
      const client = await getRedisClient(queue);

      await queue.add(
        testName,
        { foo: 'bar' },
        { jobId: 'a1', deduplication: { id: dedupId } },
      );
      await queue.add(
        testName,
        { foo: 'bar' },
        { jobId: 'a2', deduplication: { id: dedupId } },
      );

      const events = await client.xread(
        [{ key: queue.toKey('events'), id: '0-0' }],
        {
          COUNT: 100,
        },
      );
      const entries = events?.[0]?.[1] ?? [];

      const deduplicatedEvent = streamEntriesToEvents(entries).find(
        event =>
          event.event === 'deduplicated' &&
          event.jobId === 'a1' &&
          event.deduplicationId === dedupId &&
          event.deduplicatedJobId === 'a2',
      );

      expect(deduplicatedEvent).toBeDefined();
      const originalJob = await queue.getJob('a1');
      const deduplicatedJob = await queue.getJob('a2');

      expect(originalJob).toBeDefined();
      expect(deduplicatedJob).toBeUndefined();
    });

    it('returns the add status of each job', async () => {
      const dedupId = 'dedupId';

      const added = await queue.add(
        'test',
        { foo: 'bar' },
        { jobId: 'a1', deduplication: { id: dedupId } },
      );
      expect(added.id).toBe('a1');
      expect(added.addStatus).toBe('added');

      const deduplicated = await queue.add(
        'test',
        { foo: 'baz' },
        { jobId: 'a2', deduplication: { id: dedupId } },
      );
      expect(deduplicated.id).toBe('a1');
      expect(deduplicated.addStatus).toBe('deduplicated');

      const duplicated = await queue.add(
        'test',
        { foo: 'bar' },
        { jobId: 'a1' },
      );
      expect(duplicated.id).toBe('a1');
      expect(duplicated.addStatus).toBe('duplicated');

      const [bulkAdded, bulkDeduplicated, bulkDuplicated] = await queue.addBulk(
        [
          { name: 'test', data: {}, opts: { jobId: 'b1' } },
          {
            name: 'test',
            data: {},
            opts: { jobId: 'b2', deduplication: { id: dedupId } },
          },
          { name: 'test', data: {}, opts: { jobId: 'a1' } },
        ],
      );
      expect(bulkAdded.id).toBe('b1');
      expect(bulkAdded.addStatus).toBe('added');
      expect(bulkDeduplicated.id).toBe('a1');
      expect(bulkDeduplicated.addStatus).toBe('deduplicated');
      expect(bulkDuplicated.id).toBe('a1');
      expect(bulkDuplicated.addStatus).toBe('duplicated');
    });

    it('gives precedence to an existing custom id over deduplication', async () => {
      const opts = { jobId: 'a1', deduplication: { id: 'd' } };
      const added = await queue.add('test', {}, opts);
      expect(added.addStatus).toBe('added');

      const duplicated = await queue.add('test', {}, opts);
      expect(duplicated.id).toBe('a1');
      expect(duplicated.addStatus).toBe('duplicated');

      const [bulkDuplicated] = await queue.addBulk([
        { name: 'test', data: {}, opts },
      ]);
      expect(bulkDuplicated.id).toBe('a1');
      expect(bulkDuplicated.addStatus).toBe('duplicated');

      const flowProducer = new FlowProducer({ connection, prefix });
      try {
        const tree = await flowProducer.add({
          name: 'parent',
          queueName,
          data: {},
          children: [{ name: 'test', queueName, data: {}, opts }],
        });
        expect(tree.children![0].job.id).toBe('a1');
        expect(tree.children![0].job.addStatus).toBe('duplicated');
      } finally {
        await flowProducer.close();
      }
    });

    it('returns the add status for delayed and prioritized jobs', async () => {
      for (const [kind, opts] of [
        ['delayed', { delay: 10000 }],
        ['prioritized', { priority: 1 }],
      ] as const) {
        const dedupId = `dedup-${kind}`;
        const added = await queue.add(
          'test',
          {},
          { ...opts, deduplication: { id: dedupId } },
        );
        expect(added.addStatus).toBe('added');

        const deduplicated = await queue.add(
          'test',
          {},
          { ...opts, deduplication: { id: dedupId } },
        );
        expect(deduplicated.id).toBe(added.id);
        expect(deduplicated.addStatus).toBe('deduplicated');

        const duplicated = await queue.add(
          'test',
          {},
          { ...opts, jobId: `custom-${dedupId}` },
        );
        expect(duplicated.addStatus).toBe('added');
        const again = await queue.add(
          'test',
          {},
          { ...opts, jobId: `custom-${dedupId}` },
        );
        expect(again.addStatus).toBe('duplicated');
      }
    });

    it('returns the add status of every node of a flow', async () => {
      const deduplication = { id: 'flow-dedup' };
      const winner = await queue.add('winner', {}, { deduplication });
      await queue.add('existing', {}, { jobId: 'existing-child' });
      await queue.add('existing', {}, { jobId: 'other-existing-child' });

      const flowProducer = new FlowProducer({ connection, prefix });
      try {
        const tree = await flowProducer.add({
          name: 'parent',
          queueName,
          data: {},
          children: [
            {
              name: 'child',
              queueName,
              data: {},
              children: [{ name: 'grandchild', queueName, data: {} }],
            },
            {
              name: 'existing',
              queueName,
              data: {},
              opts: { jobId: 'existing-child' },
            },
          ],
        });

        expect(tree.job.addStatus).toBe('added');
        const [child, existing] = tree.children!;
        expect(child.job.addStatus).toBe('added');
        expect(child.children![0].job.addStatus).toBe('added');
        expect(existing.job.id).toBe('existing-child');
        expect(existing.job.addStatus).toBe('duplicated');

        const [deduplicated, otherTree] = await flowProducer.addBulk([
          {
            name: 'deduplicated',
            queueName,
            data: {},
            opts: { deduplication },
          },
          {
            name: 'otherParent',
            queueName,
            data: {},
            children: [
              { name: 'otherChild', queueName, data: {} },
              {
                name: 'existing',
                queueName,
                data: {},
                opts: { jobId: 'other-existing-child' },
              },
            ],
          },
        ]);

        expect(deduplicated.job.id).toBe(winner.id);
        expect(deduplicated.job.addStatus).toBe('deduplicated');
        expect(otherTree.job.addStatus).toBe('added');
        expect(otherTree.children![0].job.addStatus).toBe('added');
        expect(otherTree.children![1].job.addStatus).toBe('duplicated');
      } finally {
        await flowProducer.close();
      }
    });

    describe('when reschedule is provided as true', () => {
      it.each([
        { ttl: undefined, extend: false, keepLastIfActive: false },
        { ttl: 30000, extend: false, keepLastIfActive: false },
        { ttl: 30000, extend: true, keepLastIfActive: false },
        { ttl: 30000, extend: true, keepLastIfActive: true },
      ])('preserves the job and TTL semantics with %j', async options => {
        const client = await getRedisClient(queue);
        const timestamp = Date.now() + 60000;
        const original = await queue.add(
          'original',
          { foo: 'bar' },
          {
            jobId: 'original',
            timestamp,
            delay: 10000,
            priority: 2,
            deduplication: { id: 'reschedule', ...options },
          },
        );
        client.defineCommand('deduplicationTtl', {
          numberOfKeys: 1,
          lua: "return redis.call('PTTL', KEYS[1])",
        });

        for (const newDelay of [2000, 20000]) {
          const incomingTimestamp = timestamp + 1000;
          const result = await queue.add(
            'incoming',
            { foo: 'baz' },
            {
              jobId: `incoming-${newDelay}`,
              timestamp: incomingTimestamp,
              delay: newDelay,
              priority: 1,
              deduplication: {
                id: 'reschedule',
                ...options,
                ttl: options.ttl ? 60000 : undefined,
                reschedule: true,
              },
            },
          );
          expect(result.id).toBe(original.id);
          const stored = await queue.getJob('original');
          expect(stored?.name).toBe('original');
          expect(stored?.data).toEqual({ foo: 'bar' });
          expect(stored?.priority).toBe(2);
          expect(stored?.timestamp).toBe(timestamp);
          expect(stored?.delay).toBe(newDelay);
          expect(await stored?.getState()).toBe('delayed');
          expect(await queue.getJob(`incoming-${newDelay}`)).toBeUndefined();
          const score = await client.zscore(queue.toKey('delayed'), 'original');
          expect(Math.floor(Number(score) / 4096)).toBe(
            incomingTimestamp + newDelay,
          );
          expect(Number(await client.zscore(queue.toKey('marker'), '1'))).toBe(
            incomingTimestamp + newDelay,
          );
        }

        const ttl = Number(
          await client.runCommand('deduplicationTtl', [
            queue.toKey('de:reschedule'),
          ]),
        );
        if (!options.ttl || options.keepLastIfActive) {
          expect(ttl).toBe(-1);
        } else if (options.extend) {
          expect(ttl).toBeGreaterThan(59000);
        } else {
          expect(ttl).toBeGreaterThan(0);
          expect(ttl).toBeLessThanOrEqual(30000);
        }
        expect(await queue.getDelayedCount()).toBe(1);
        const events = await client.xread([
          { key: queue.toKey('events'), id: '0-0' },
        ]);
        const entries = streamEntriesToEvents(events?.[0]?.[1] ?? []);
        expect(entries.filter(event => event.event === 'delayed')).toHaveLength(
          3,
        );
        expect(
          entries.filter(event => event.event === 'deduplicated'),
        ).toHaveLength(2);
        expect(entries.some(event => event.event === 'removed')).toBe(false);
      });

      it.each([undefined, 0])(
        'makes the existing job due when the incoming delay is %s',
        async newDelay => {
          await queue.add(
            'original',
            { foo: 'bar' },
            { jobId: 'original', delay: 60000, deduplication: { id: 'due' } },
          );
          const timestamp = Date.now();
          await queue.add(
            'incoming',
            { foo: 'baz' },
            {
              timestamp,
              delay: newDelay,
              priority: newDelay === undefined ? undefined : 1,
              deduplication: { id: 'due', reschedule: true },
            },
          );
          const client = await getRedisClient(queue);
          expect(
            Math.floor(
              Number(await client.zscore(queue.toKey('delayed'), 'original')) /
                4096,
            ),
          ).toBe(timestamp);
          const worker = new Worker(queueName, async () => {}, {
            autorun: false,
            connection,
            prefix,
          });
          try {
            const job = await worker.getNextJob('token', { block: false });
            expect(job?.id).toBe('original');
            expect(job?.data).toEqual({ foo: 'bar' });
          } finally {
            await worker.close();
          }
        },
      );

      it.each(['waiting', 'active'] as const)(
        'does not reschedule a %s job',
        async state => {
          await queue.add(
            'original',
            { foo: 'bar' },
            {
              jobId: 'original',
              deduplication: { id: 'not-delayed' },
            },
          );
          const worker = new Worker(queueName, async () => {}, {
            autorun: false,
            connection,
            prefix,
          });
          try {
            if (state === 'active') {
              await worker.getNextJob('token', { block: false });
            }
            await queue.add(
              'incoming',
              { foo: 'baz' },
              {
                delay: 60000,
                deduplication: { id: 'not-delayed', reschedule: true },
              },
            );
            const stored = await queue.getJob('original');
            expect(await stored?.getState()).toBe(state);
            expect(stored?.delay).toBe(0);
            expect(stored?.data).toEqual({ foo: 'bar' });
            expect(await queue.getDelayedCount()).toBe(0);
          } finally {
            await worker.close();
          }
        },
      );

      it('keeps replacement precedence', async () => {
        await queue.add(
          'original',
          { foo: 'bar' },
          {
            jobId: 'original',
            delay: 60000,
            deduplication: { id: 'replace' },
          },
        );
        const replacement = await queue.add(
          'incoming',
          { foo: 'baz' },
          {
            jobId: 'replacement',
            delay: 30000,
            deduplication: { id: 'replace', replace: true, reschedule: true },
          },
        );
        expect(replacement.id).toBe('replacement');
        expect(replacement.data).toEqual({ foo: 'baz' });
        expect(await queue.getJob('original')).toBeUndefined();
      });
    });

    describe('when job key no longer exists', () => {
      it('removes stale deduplication key and adds the new job', async () => {
        const testName = 'test';
        const dedupId = 'dedupId';
        const client = await getRedisClient(queue);

        await queue.add(
          testName,
          { foo: 'bar' },
          { jobId: 'a1', deduplication: { id: dedupId } },
        );

        // Simulate a stale deduplication key, the job key is gone but the
        // deduplication key still points to it.
        await client.del(queue.toKey('a1'));

        await queue.add(
          testName,
          { foo: 'baz' },
          { jobId: 'a2', deduplication: { id: dedupId } },
        );

        const newJob = await queue.getJob('a2');
        expect(newJob).toBeDefined();
        expect(newJob!.data).toEqual({ foo: 'baz' });

        const deduplicationJobId = await queue.getDeduplicationJobId(dedupId);
        expect(deduplicationJobId).toBe('a2');
      });

      describe('when the existing deduplication key points to a missing job', () => {
        it('recovers a stale keepLastIfActive key even when the next add uses ttl and extend', async () => {
          const testName = 'test';
          const dedupId = 'dedupId';
          const client = await getRedisClient(queue);

          await queue.add(
            testName,
            { foo: 'bar' },
            {
              jobId: 'a1',
              deduplication: { id: dedupId, ttl: 5000, keepLastIfActive: true },
            },
          );

          // ttl is ignored when keepLastIfActive is set, so the deduplication
          // key is persistent and becomes stale once the job key is gone.
          await client.del(queue.toKey('a1'));

          await queue.add(
            testName,
            { foo: 'baz' },
            {
              jobId: 'a2',
              deduplication: { id: dedupId, ttl: 100, extend: true },
            },
          );

          const newJob = await queue.getJob('a2');
          expect(newJob).toBeDefined();
          expect(newJob!.data).toEqual({ foo: 'baz' });

          const deduplicationJobId = await queue.getDeduplicationJobId(dedupId);
          expect(deduplicationJobId).toBe('a2');

          // The recovered key is set with the incoming ttl, so the
          // deduplication window expires instead of being persistent.
          await delay(150);
          expect(await queue.getDeduplicationJobId(dedupId)).toBeNull();
        });

        it('discards the pending next job payload of the stale winner', async () => {
          const testName = 'test';
          const dedupId = 'dedupId';
          const client = await getRedisClient(queue);
          const deduplicationNextKey = queue.toKey(`dn:${dedupId}`);

          let resolveFirstProcessing: () => void;
          const firstProcessingStarted = new Promise<void>(resolve => {
            resolveFirstProcessing = resolve;
          });
          let releaseFirstJob: () => void;
          const firstJobGate = new Promise<void>(resolve => {
            releaseFirstJob = resolve;
          });

          const crashingWorker = new Worker(
            queueName,
            async () => {
              resolveFirstProcessing();
              await firstJobGate;
            },
            { autorun: false, connection, prefix },
          );
          await crashingWorker.waitUntilReady();
          crashingWorker.run();

          await queue.add(
            testName,
            { seq: 1 },
            {
              jobId: 'a1',
              deduplication: { id: dedupId, keepLastIfActive: true },
            },
          );

          await firstProcessingStarted;

          // a1 is active, so this add only stores a pending next job payload
          // instead of creating a job.
          await queue.add(
            testName,
            { seq: 2 },
            {
              jobId: 'a2',
              deduplication: { id: dedupId, keepLastIfActive: true },
            },
          );

          const pendingNextJob = await client.hgetall(deduplicationNextKey);
          expect(pendingNextJob.jid).toBe('a2');
          expect(JSON.parse(pendingNextJob.data)).toEqual({ seq: 2 });

          // Simulate an outage: the worker dies and a1's job key is lost while
          // the persistent deduplication key still points at it.
          await crashingWorker.close(true);
          await client.del(queue.toKey('a1'));

          await queue.add(
            testName,
            { seq: 3 },
            {
              jobId: 'a3',
              deduplication: { id: dedupId, keepLastIfActive: true },
            },
          );

          // Recovering the stale key must also discard a1's pending payload.
          expect(
            (await client.hgetall(deduplicationNextKey))?.jid,
          ).toBeUndefined();
          expect(await queue.getDeduplicationJobId(dedupId)).toBe('a3');

          const worker = new Worker(queueName, async job => job.data, {
            autorun: false,
            connection,
            prefix,
          });
          await worker.waitUntilReady();
          const replacementCompleted = new Promise<void>(resolve => {
            worker.on('completed', job => {
              if (job.id === 'a3') {
                resolve();
              }
            });
          });
          worker.run();
          await replacementCompleted;
          await delay(100);

          // a2 must not be resurrected when the replacement finishes.
          expect(await queue.getJob('a2')).toBeUndefined();
          expect(
            (await client.hgetall(deduplicationNextKey))?.jid,
          ).toBeUndefined();

          releaseFirstJob!();
          await worker.close();
        });

        it('does not clear an existing ttl window when the next add omits ttl', async () => {
          const testName = 'test';
          const dedupId = 'dedupId';
          const client = await getRedisClient(queue);

          await queue.add(
            testName,
            { foo: 'bar' },
            {
              jobId: 'a1',
              deduplication: { id: dedupId, ttl: 5000 },
            },
          );

          // The throttle window is still active even if the job key is gone.
          await client.del(queue.toKey('a1'));

          await queue.add(
            testName,
            { foo: 'baz' },
            {
              jobId: 'a2',
              deduplication: { id: dedupId },
            },
          );

          const newJob = await queue.getJob('a2');
          expect(newJob).toBeUndefined();

          const deduplicationJobId = await queue.getDeduplicationJobId(dedupId);
          expect(deduplicationJobId).toBe('a1');
        });
      });

      describe('when replace is provided as true without ttl', () => {
        it('removes stale deduplication key and adds the new job', async () => {
          const testName = 'test';
          const dedupId = 'dedupId';
          const client = await getRedisClient(queue);

          await queue.add(
            testName,
            { foo: 'bar' },
            { jobId: 'a1', deduplication: { id: dedupId, replace: true } },
          );

          // The job is not in delayed state, so it cannot be replaced. Once its
          // key is gone the persistent deduplication key is stale.
          await client.del(queue.toKey('a1'));

          await queue.add(
            testName,
            { foo: 'baz' },
            { jobId: 'a2', deduplication: { id: dedupId, replace: true } },
          );

          const newJob = await queue.getJob('a2');
          expect(newJob).toBeDefined();
          expect(newJob!.data).toEqual({ foo: 'baz' });

          const deduplicationJobId = await queue.getDeduplicationJobId(dedupId);
          expect(deduplicationJobId).toBe('a2');
        });
      });
    });

    describe('when removing deduplication key', () => {
      it('should stop deduplication', async () => {
        const testName = 'test';
        const deduplicationId = 'dedupId';
        const worker = new Worker(
          queueName,
          async job => {
            await queue.removeDeduplicationKey(job.deduplicationId!);
            await delay(100);
          },
          { autorun: false, connection, prefix },
        );
        await worker.waitUntilReady();

        const completing = new Promise<void>((resolve, reject) => {
          worker.on('completed', job => {
            try {
              expect(job.deduplicationId).toBe(deduplicationId);
              if (job.id === 'a2') {
                resolve();
              }
            } catch (error) {
              reject(error);
            }
          });
        });
        worker.run();

        await queue.add(
          testName,
          { foo: 'bar' },
          { jobId: 'a1', deduplication: { id: deduplicationId } },
        );
        await delay(25);
        await queue.add(
          testName,
          { foo: 'bar' },
          { jobId: 'a2', deduplication: { id: deduplicationId } },
        );

        await completing;
        await worker.close();
      });

      describe('when using removeDeduplicationKey from job instance', () => {
        describe('when job id is still present inside deduplication key', () => {
          it('should stop deduplication', async () => {
            const testName = 'test';
            const deduplicationId = 'dedupId';
            const worker = new Worker(
              queueName,
              async job => {
                const isDeduplicationKeyRemoved =
                  await job.removeDeduplicationKey();
                expect(isDeduplicationKeyRemoved).toBe(true);
                await delay(100);
              },
              { autorun: false, connection, prefix },
            );
            await worker.waitUntilReady();

            let completedCounter = 0;
            const completing = new Promise<void>((resolve, reject) => {
              worker.on('completed', job => {
                try {
                  completedCounter++;
                  expect(job.deduplicationId).toBe(deduplicationId);
                  if (job.id === 'a2') {
                    resolve();
                  }
                } catch (error) {
                  reject(error);
                }
              });
            });
            worker.run();

            await queue.add(
              testName,
              { foo: 'bar' },
              { jobId: 'a1', deduplication: { id: deduplicationId } },
            );
            await delay(25);
            await queue.add(
              testName,
              { foo: 'bar' },
              { jobId: 'a2', deduplication: { id: deduplicationId } },
            );

            await completing;
            expect(completedCounter).toBe(2);

            await worker.close();
          });
        });

        describe('when job id is not present inside deduplication key', () => {
          it('should not stop deduplication', async () => {
            const testName = 'test';
            const deduplicationId = 'dedupId';
            const worker = new Worker(
              queueName,
              async job => {
                await delay(200);
                const isDeduplicationKeyRemoved =
                  await job.removeDeduplicationKey();
                expect(isDeduplicationKeyRemoved).toBe(false);
              },
              { autorun: false, connection, prefix },
            );
            await worker.waitUntilReady();

            let completedCounter = 0;
            const completing = new Promise<void>((resolve, reject) => {
              worker.on('completed', job => {
                try {
                  completedCounter++;
                  expect(job.deduplicationId).toBe(deduplicationId);
                  if (job.id === 'a2') {
                    resolve();
                  }
                } catch (error) {
                  reject(error);
                }
              });
            });
            worker.run();

            await queue.add(
              testName,
              { foo: 'bar' },
              { jobId: 'a1', deduplication: { id: deduplicationId, ttl: 100 } },
            );
            await delay(105);
            await queue.add(
              testName,
              { foo: 'bar' },
              { jobId: 'a2', deduplication: { id: deduplicationId, ttl: 100 } },
            );

            await completing;
            expect(completedCounter).toBe(2);

            await worker.close();
          });
        });
      });
    });

    describe('when ttl is provided', () => {
      it('uses a fixed time period and emits deduplicated event', async () => {
        const testName = 'test';

        const job = await queue.add(
          testName,
          { foo: 'bar' },
          { deduplication: { id: 'a1', ttl: 2000 } },
        );

        let deduplicatedCounter = 0;
        // eslint-disable-next-line prefer-const
        let secondJob: Job;
        queueEvents.on('deduplicated', ({ jobId, deduplicationId }) => {
          if (deduplicatedCounter > 1) {
            expect(jobId).toBe(secondJob.id);
            expect(deduplicationId).toBe('a1');
          } else {
            expect(jobId).toBe(job.id);
            expect(deduplicationId).toBe('a1');
          }
          deduplicatedCounter++;
        });

        await delay(1000);
        await queue.add(
          testName,
          { foo: 'bar' },
          { deduplication: { id: 'a1', ttl: 2000 } },
        );
        await queue.add(
          testName,
          { foo: 'bar' },
          { deduplication: { id: 'a1', ttl: 2000 } },
        );
        await delay(1100);
        secondJob = await queue.add(
          testName,
          { foo: 'bar' },
          { deduplication: { id: 'a1', ttl: 2000 } },
        );
        await queue.add(
          testName,
          { foo: 'bar' },
          { deduplication: { id: 'a1', ttl: 2000 } },
        );
        await queue.add(
          testName,
          { foo: 'bar' },
          { deduplication: { id: 'a1', ttl: 2000 } },
        );
        await delay(100);

        expect(deduplicatedCounter).toBe(4);
      });

      describe('when removing deduplicated job', () => {
        it('removes deduplication key', async () => {
          const testName = 'test';

          const job = await queue.add(
            testName,
            { foo: 'bar' },
            { deduplication: { id: 'a1', ttl: 2000 } },
          );

          let deduplicatedCounter = 0;
          queueEvents.on('deduplicated', ({ jobId }) => {
            deduplicatedCounter++;
          });
          await job.remove();

          await queue.add(
            testName,
            { foo: 'bar' },
            { deduplication: { id: 'a1', ttl: 2000 } },
          );
          await delay(1000);
          await queue.add(
            testName,
            { foo: 'bar' },
            { deduplication: { id: 'a1', ttl: 2000 } },
          );
          await delay(1100);
          const secondJob = await queue.add(
            testName,
            { foo: 'bar' },
            { deduplication: { id: 'a1', ttl: 2000 } },
          );
          await secondJob.remove();

          await queue.add(
            testName,
            { foo: 'bar' },
            { deduplication: { id: 'a1', ttl: 2000 } },
          );
          await queue.add(
            testName,
            { foo: 'bar' },
            { deduplication: { id: 'a1', ttl: 2000 } },
          );
          await delay(100);

          expect(deduplicatedCounter).toBe(2);
        });
      });

      describe('when extend is provided as true', () => {
        it('resets ttl', async () => {
          const testName = 'test';

          const worker = new Worker(
            queueName,
            async () => {
              await delay(100);
            },
            {
              autorun: false,
              connection,
              prefix,
            },
          );
          await worker.waitUntilReady();

          let deduplicatedCounter = 0;

          const completing = new Promise<void>(resolve => {
            worker.once('completed', job => {
              expect(job.id).toBe('1');
              expect(job.data.foo).toBe('bar');
              resolve();
            });

            queueEvents.on('deduplicated', ({ jobId }) => {
              deduplicatedCounter++;
            });
          });

          worker.run();

          await queue.add(
            testName,
            { foo: 'bar' },
            {
              deduplication: { id: 'a1', ttl: 500, extend: true },
              delay: 500,
            },
          );

          await delay(250);

          await queue.add(
            testName,
            { foo: 'baz' },
            {
              deduplication: { id: 'a1', ttl: 500, extend: true },
              delay: 500,
            },
          );

          await delay(250);

          await queue.add(
            testName,
            { foo: 'bax' },
            {
              deduplication: { id: 'a1', ttl: 500, extend: true },
              delay: 500,
            },
          );

          await completing;

          const count = await queue.getJobCountByTypes();

          expect(count).toEqual(1);

          expect(deduplicatedCounter).toBe(2);
          await worker.close();
        });
      });

      describe('when replace is provided as true', () => {
        it('removes last job if it is in delayed state', async () => {
          const testName = 'test';
          const deduplicationId = 'a1';

          const worker = new Worker(
            queueName,
            async () => {
              await delay(100);
            },
            {
              autorun: false,
              connection,
              prefix,
            },
          );
          await worker.waitUntilReady();

          let deduplicatedCounter = 0;

          const completing = new Promise<void>(resolve => {
            worker.once('completed', job => {
              expect(job.id).toBe('2');
              expect(job.data.foo).toBe('baz');
              resolve();
            });

            queueEvents.on('deduplicated', ({ jobId }) => {
              deduplicatedCounter++;
            });
          });

          worker.run();

          await queue.add(
            testName,
            { foo: 'bar' },
            {
              deduplication: { id: deduplicationId, ttl: 500, replace: true },
              delay: 500,
            },
          );

          await delay(250);

          const job2 = await queue.add(
            testName,
            { foo: 'baz' },
            {
              deduplication: { id: deduplicationId, ttl: 500, replace: true },
              delay: 500,
            },
          );

          const deduplicationJobId =
            await queue.getDeduplicationJobId(deduplicationId);
          expect(deduplicationJobId).toBe(job2.id);

          await delay(300);

          const job3 = await queue.add(
            testName,
            { foo: 'bax' },
            {
              deduplication: { id: deduplicationId, ttl: 500, replace: true },
              delay: 500,
            },
          );

          const deduplicationJobId2 =
            await queue.getDeduplicationJobId(deduplicationId);
          expect(deduplicationJobId2).toBe(job3.id);

          await completing;

          const count = await queue.getJobCountByTypes();

          expect(count).toEqual(2);

          expect(deduplicatedCounter).toBe(1);
          await worker.close();
        });
      });

      describe('when extend is provided as true', () => {
        it('resets ttl', async () => {
          const testName = 'test';
          const deduplicationId = 'a1';

          const worker = new Worker(
            queueName,
            async () => {
              await delay(100);
            },
            {
              autorun: false,
              connection,
              prefix,
            },
          );
          await worker.waitUntilReady();

          let deduplicatedCounter = 0;

          const completing = new Promise<void>(resolve => {
            worker.once('completed', job => {
              expect(job.id).toBe('1');
              expect(job.data.foo).toBe('bar');
              resolve();
            });

            queueEvents.on('deduplicated', ({ jobId }) => {
              deduplicatedCounter++;
            });
          });

          worker.run();

          const job1 = await queue.add(
            testName,
            { foo: 'bar' },
            {
              deduplication: {
                id: deduplicationId,
                extend: true,
                ttl: 500,
              },
            },
          );

          await delay(250);

          await queue.add(
            testName,
            { foo: 'baz' },
            {
              deduplication: {
                id: deduplicationId,
                extend: true,
                ttl: 500,
              },
            },
          );

          const deduplicationJobId =
            await queue.getDeduplicationJobId(deduplicationId);
          expect(deduplicationJobId).toBe(job1.id);

          await delay(250);

          const job3 = await queue.add(
            testName,
            { foo: 'bax' },
            {
              deduplication: {
                id: deduplicationId,
                extend: true,
                ttl: 500,
              },
            },
          );

          const deduplicationJobId2 =
            await queue.getDeduplicationJobId(deduplicationId);
          expect(deduplicationJobId2).toBe(job3.id);

          await completing;

          const count = await queue.getJobCountByTypes();

          expect(count).toEqual(1);

          await expect.poll(() => deduplicatedCounter).toBe(2);
          await worker.close();
        });
      });

      describe('when extend and replace options are provided as true', () => {
        it('resets ttl and removes last job if it is in delayed state', async () => {
          const testName = 'test';
          const deduplicationId = 'a1';

          const worker = new Worker(
            queueName,
            async () => {
              await delay(100);
            },
            {
              autorun: false,
              connection,
              prefix,
            },
          );
          await worker.waitUntilReady();

          let deduplicatedCounter = 0;

          const completing = new Promise<void>(resolve => {
            worker.once('completed', job => {
              expect(job.id).toBe('10');
              expect(job.data.foo).toBe(9);
              resolve();
            });

            queueEvents.on('deduplicated', ({ jobId }) => {
              deduplicatedCounter++;
            });
          });

          worker.run();

          const jobs: Job[] = [];
          for (let i = 0; i < 10; i++) {
            const job = await queue.add(
              testName,
              { foo: i },
              {
                deduplication: {
                  id: deduplicationId,
                  ttl: 500,
                  extend: true,
                  replace: true,
                },
                delay: 500,
              },
            );
            jobs.push(job);
            await delay(25);
          }

          const deduplicationJobId =
            await queue.getDeduplicationJobId(deduplicationId);
          expect(deduplicationJobId).toBe(jobs[jobs.length - 1].id);

          await completing;

          const count = await queue.getJobCountByTypes();

          expect(count).toEqual(1);

          expect(deduplicatedCounter).toBe(9);
          await worker.close();
        });
      });
    });

    describe('when ttl is not provided', () => {
      it('waits until job is finished before removing deduplication key', async () => {
        const testName = 'test';

        const worker = new Worker(
          queueName,
          async () => {
            await delay(100);
            await queue.add(
              testName,
              { foo: 'bar' },
              { deduplication: { id: 'a1' } },
            );
            await delay(100);
            await queue.add(
              testName,
              { foo: 'bar' },
              { deduplication: { id: 'a1' } },
            );
            await delay(100);
          },
          {
            autorun: false,
            connection,
            prefix,
          },
        );
        await worker.waitUntilReady();

        let deduplicatedCounter = 0;

        const completing = new Promise<void>(resolve => {
          queueEvents.once('completed', ({ jobId }) => {
            expect(jobId).toBe('1');
            resolve();
          });

          queueEvents.on('deduplicated', ({ jobId }) => {
            deduplicatedCounter++;
          });
        });

        worker.run();

        await queue.add(
          testName,
          { foo: 'bar' },
          { deduplication: { id: 'a1' } },
        );

        await completing;

        const secondJob = await queue.add(
          testName,
          { foo: 'bar' },
          { deduplication: { id: 'a1' } },
        );

        const count = await queue.getJobCountByTypes();

        expect(count).toEqual(2);

        expect(deduplicatedCounter).toBe(2);
        expect(secondJob.id).toBe('4');
        await worker.close();
      });

      describe('when replace is provided as true', () => {
        it('removes last job if it is in delayed state', async () => {
          const testName = 'test';
          const deduplicationId = 'a1';

          const worker = new Worker(
            queueName,
            async () => {
              await delay(250);
            },
            {
              autorun: false,
              connection,
              prefix,
            },
          );
          await worker.waitUntilReady();

          let deduplicatedCounter = 0;

          const completing = new Promise<void>(resolve => {
            worker.once('completed', job => {
              expect(job.id).toBe('2');
              expect(job.data.foo).toBe('baz');
              resolve();
            });

            queueEvents.on('deduplicated', ({ jobId }) => {
              deduplicatedCounter++;
            });
          });

          worker.run();

          await queue.add(
            testName,
            { foo: 'bar' },
            {
              deduplication: { id: deduplicationId, replace: true },
              delay: 500,
            },
          );

          await delay(150);

          const job2 = await queue.add(
            testName,
            { foo: 'baz' },
            {
              deduplication: { id: deduplicationId, replace: true },
              delay: 250,
            },
          );

          const deduplicationJobId =
            await queue.getDeduplicationJobId(deduplicationId);
          expect(deduplicationJobId).toBe(job2.id);

          await delay(400);

          const job3 = await queue.add(
            testName,
            { foo: 'bax' },
            {
              deduplication: { id: deduplicationId, replace: true },
              delay: 500,
            },
          );

          const deduplicationJobId2 =
            await queue.getDeduplicationJobId(deduplicationId);
          expect(deduplicationJobId2).toBe(job3.id);

          await completing;

          const count = await queue.getJobCountByTypes();

          expect(count).toEqual(1);

          expect(deduplicatedCounter).toBe(1);
          await worker.close();
        });
      });

      describe('when removing deduplicated job', () => {
        it('removes deduplication key', async () => {
          const testName = 'test';

          const job = await queue.add(
            testName,
            { foo: 'bar' },
            { deduplication: { id: 'a1' } },
          );

          let deduplicatedCounter = 0;
          const deduplication = new Promise<void>(resolve => {
            queueEvents.on('deduplicated', () => {
              deduplicatedCounter++;
              if (deduplicatedCounter == 2) {
                resolve();
              }
            });
          });

          await job.remove();

          await queue.add(
            testName,
            { foo: 'bar' },
            { deduplication: { id: 'a1' } },
          );

          await queue.add(
            testName,
            { foo: 'bar' },
            { deduplication: { id: 'a1' } },
          );
          await delay(100);
          const secondJob = await queue.add(
            testName,
            { foo: 'bar' },
            { deduplication: { id: 'a1' } },
          );
          await secondJob.remove();
          await deduplication;

          expect(deduplicatedCounter).toBe(2);
        });

        describe('when manual removal on a deduplicated job in finished state', () => {
          it('does not remove deduplication key', async () => {
            const testName = 'test';

            const job = await queue.add(
              testName,
              { foo: 'bar' },
              { deduplication: { id: 'a1' } },
            );

            const worker = new Worker(
              queueName,
              async () => {
                await delay(100);
              },
              {
                autorun: false,
                connection,
                prefix,
              },
            );

            await worker.waitUntilReady();

            const completion = new Promise<void>(resolve => {
              worker.once('completed', () => {
                resolve();
              });
            });

            worker.run();

            await completion;

            let deduplicatedCounter = 0;
            const deduplication = new Promise<void>(resolve => {
              queueEvents.on('deduplicated', () => {
                deduplicatedCounter++;
                if (deduplicatedCounter == 1) {
                  resolve();
                }
              });
            });

            await queue.add(
              testName,
              { foo: 'bar' },
              { deduplication: { id: 'a1' } },
            );

            await job.remove();

            await queue.add(
              testName,
              { foo: 'bar' },
              { deduplication: { id: 'a1' } },
            );

            await deduplication;

            expect(deduplicatedCounter).toBe(1);
            await worker.close();
          });
        });
      });
    });
  });

  describe('when keepLastIfActive is true', () => {
    it('should store next job data and create new job when active job completes', async () => {
      const testName = 'test';
      const deduplicationId = 'dedup-active-1';
      const processedData: any[] = [];

      let resolveFirstProcessing: () => void;
      const firstProcessingStarted = new Promise<void>(resolve => {
        resolveFirstProcessing = resolve;
      });

      const worker = new Worker(
        queueName,
        async job => {
          if (processedData.length === 0) {
            resolveFirstProcessing();
            // Hold the first job active for a while
            await delay(500);
          }
          processedData.push(job.data);
        },
        { autorun: false, connection, prefix },
      );
      await worker.waitUntilReady();

      const allCompleted = new Promise<void>(resolve => {
        let count = 0;
        worker.on('completed', () => {
          count++;
          if (count === 2) {
            resolve();
          }
        });
      });

      worker.run();

      // Add first job
      const job1 = await queue.add(
        testName,
        { seq: 1 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      // Wait for first job to start processing
      await firstProcessingStarted;

      // Add second job while first is active — should be deduplicated
      // but next job data is stored for when the active job completes
      const job2 = await queue.add(
        testName,
        { seq: 2 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      // Returns the existing active job's ID (deduplicated)
      expect(job2.id).toBe(job1.id);

      await allCompleted;

      // Both jobs processed: first has original data, second has latest data
      expect(processedData).toHaveLength(2);
      expect(processedData[0]).toEqual({ seq: 1 });
      expect(processedData[1]).toEqual({ seq: 2 });

      await worker.close();
    });

    it('should still deduplicate when dedup job is waiting (not active)', async () => {
      const testName = 'test';
      const deduplicationId = 'dedup-waiting-1';
      // This assertion only needs the small set of events produced in this
      // test.
      const maxEventsToRead = 10;
      const client = await getRedisClient(queue);

      // Add first job (goes to waiting, not active since no worker)
      const job1 = await queue.add(
        testName,
        { seq: 1 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      // Add second job - should be deduplicated since first is waiting
      const job2 = await queue.add(
        testName,
        { seq: 2 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      const events = await client.xread(
        [{ key: queue.toKey('events'), id: '0-0' }],
        {
          COUNT: maxEventsToRead,
        },
      );
      const entries = events?.[0]?.[1] ?? [];
      const deduplicatedEvents = streamEntriesToEvents(entries).filter(
        event =>
          event.event === 'deduplicated' &&
          event.jobId === job1.id &&
          event.deduplicationId === deduplicationId,
      );

      // job2 should have the same ID as job1 (was deduplicated)
      expect(job2.id).toBe(job1.id);
      expect(deduplicatedEvents).toHaveLength(1);
      // Waiting is not active, so no proto-job is stored for later.
      expect(
        (await client.hgetall(queue.toKey(`dn:${deduplicationId}`)))?.jid,
      ).toBeUndefined();
    });

    it('stores the next job when the deduplicated job is at index 0 of the active list', async () => {
      const client = await getRedisClient(queue);
      const deduplicationId = 'dedup-active-index-0';
      const deduplicationNextKey = queue.toKey(`dn:${deduplicationId}`);
      const activeKey = queue.toKey('active');

      const job1 = await queue.add(
        'test',
        { seq: 1 },
        {
          jobId: 'dedup-head',
          deduplication: { id: deduplicationId, keepLastIfActive: true },
        },
      );

      // Place the job at index 0 with other ids behind it. LPOS returns 0
      // for that slot, which must still count as a membership hit.
      await placeOnActiveList(
        client,
        queue.toKey('wait'),
        activeKey,
        job1.id!,
        'head',
        ['other-a', 'other-b', 'other-c'],
      );

      const activeItems = await client.lrange(activeKey, 0, -1);
      expect(activeItems).toEqual([job1.id, 'other-a', 'other-b', 'other-c']);
      expect(await client.lpos(activeKey, job1.id!)).toBe(0);

      const job2 = await queue.add(
        'test',
        { seq: 2 },
        {
          jobId: 'dedup-head-next',
          deduplication: { id: deduplicationId, keepLastIfActive: true },
        },
      );

      expect(job2.id).toBe(job1.id);
      const pendingNextJob = await client.hgetall(deduplicationNextKey);
      expect(pendingNextJob.jid).toBe('dedup-head-next');
      expect(JSON.parse(pendingNextJob.data)).toEqual({ seq: 2 });
    });

    it('stores the next job when the deduplicated job is active past index 0', async () => {
      const client = await getRedisClient(queue);
      const deduplicationId = 'dedup-active-later-index';
      const deduplicationNextKey = queue.toKey(`dn:${deduplicationId}`);
      const activeKey = queue.toKey('active');

      const job1 = await queue.add(
        'test',
        { seq: 1 },
        {
          jobId: 'dedup-tail',
          deduplication: { id: deduplicationId, keepLastIfActive: true },
        },
      );

      await placeOnActiveList(
        client,
        queue.toKey('wait'),
        activeKey,
        job1.id!,
        'tail',
        ['other-a', 'other-b'],
      );

      expect(await client.lpos(activeKey, job1.id!)).toBe(2);

      const job2 = await queue.add(
        'test',
        { seq: 2 },
        {
          jobId: 'dedup-tail-next',
          deduplication: { id: deduplicationId, keepLastIfActive: true },
        },
      );

      expect(job2.id).toBe(job1.id);
      expect((await client.hgetall(deduplicationNextKey)).jid).toBe(
        'dedup-tail-next',
      );
    });

    it('does not store a next job when other jobs are active but this one is not', async () => {
      const client = await getRedisClient(queue);
      const deduplicationId = 'dedup-not-in-active';
      const deduplicationNextKey = queue.toKey(`dn:${deduplicationId}`);
      const activeKey = queue.toKey('active');

      const job1 = await queue.add(
        'test',
        { seq: 1 },
        {
          jobId: 'dedup-waiting',
          deduplication: { id: deduplicationId, keepLastIfActive: true },
        },
      );

      await placeOnActiveList(
        client,
        queue.toKey('wait'),
        activeKey,
        job1.id!,
        'absent',
        ['other-a', 'other-b'],
      );
      expect(await client.lpos(activeKey, job1.id!)).toBeNull();
      expect(await job1.getState()).toBe('waiting');

      const job2 = await queue.add(
        'test',
        { seq: 2 },
        {
          jobId: 'dedup-waiting-next',
          deduplication: { id: deduplicationId, keepLastIfActive: true },
        },
      );

      expect(job2.id).toBe(job1.id);
      expect((await client.hgetall(deduplicationNextKey))?.jid).toBeUndefined();
      expect(await queue.getJob('dedup-waiting-next')).toBeUndefined();
    });

    it('should replace stored data with latest when multiple jobs added while active', async () => {
      const testName = 'test';
      const deduplicationId = 'dedup-latest-1';
      const processedData: any[] = [];

      let resolveFirstProcessing: () => void;
      const firstProcessingStarted = new Promise<void>(resolve => {
        resolveFirstProcessing = resolve;
      });

      const worker = new Worker(
        queueName,
        async job => {
          if (processedData.length === 0) {
            resolveFirstProcessing();
            await delay(500);
          }
          processedData.push(job.data);
        },
        { autorun: false, connection, prefix },
      );
      await worker.waitUntilReady();

      const allCompleted = new Promise<void>(resolve => {
        let count = 0;
        worker.on('completed', () => {
          count++;
          if (count === 2) {
            resolve();
          }
        });
      });

      worker.run();

      // Add first job
      await queue.add(
        testName,
        { seq: 1 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      await firstProcessingStarted;

      // Add second job while first is active
      await queue.add(
        testName,
        { seq: 2 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      // Add third job while first is still active — replaces stored data
      await queue.add(
        testName,
        { seq: 3 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      await allCompleted;

      // Only 2 jobs processed: first with seq:1, second with latest data seq:3
      expect(processedData).toHaveLength(2);
      expect(processedData[0]).toEqual({ seq: 1 });
      expect(processedData[1]).toEqual({ seq: 3 });

      await worker.close();
    });

    it('should not allow parallel execution of jobs with same dedup id', async () => {
      const testName = 'test';
      const deduplicationId = 'dedup-no-parallel-1';
      let activeCount = 0;
      let maxActiveCount = 0;

      let resolveFirstProcessing: () => void;
      const firstProcessingStarted = new Promise<void>(resolve => {
        resolveFirstProcessing = resolve;
      });

      const worker = new Worker(
        queueName,
        async () => {
          activeCount++;
          maxActiveCount = Math.max(maxActiveCount, activeCount);
          if (activeCount === 1 && maxActiveCount === 1) {
            resolveFirstProcessing();
          }
          await delay(200);
          activeCount--;
        },
        { autorun: false, connection, prefix, concurrency: 5 },
      );
      await worker.waitUntilReady();

      const allCompleted = new Promise<void>(resolve => {
        let count = 0;
        worker.on('completed', () => {
          count++;
          if (count === 2) {
            resolve();
          }
        });
      });

      worker.run();

      // Add first job
      await queue.add(
        testName,
        { seq: 1 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      await firstProcessingStarted;

      // Add second job while first is active
      await queue.add(
        testName,
        { seq: 2 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      await allCompleted;

      // Never more than 1 job active at a time for this dedup id
      expect(maxActiveCount).toBe(1);

      await worker.close();
    });

    it('should properly clean up after both jobs complete', async () => {
      const testName = 'test';
      const deduplicationId = 'dedup-cleanup-1';

      let resolveFirstProcessing: () => void;
      const firstProcessingStarted = new Promise<void>(resolve => {
        resolveFirstProcessing = resolve;
      });

      let processCount = 0;
      const worker = new Worker(
        queueName,
        async () => {
          processCount++;
          if (processCount === 1) {
            resolveFirstProcessing();
            await delay(300);
          }
        },
        { autorun: false, connection, prefix },
      );
      await worker.waitUntilReady();

      const allCompleted = new Promise<void>(resolve => {
        let completed = 0;
        worker.on('completed', () => {
          completed++;
          if (completed === 2) {
            resolve();
          }
        });
      });

      worker.run();

      // First job
      await queue.add(
        testName,
        { seq: 1 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      await firstProcessingStarted;

      // Second job while first is active
      await queue.add(
        testName,
        { seq: 2 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      await allCompleted;

      // Register listener before adding job3 to avoid race condition
      const thirdCompleted = new Promise<void>(resolve => {
        worker.on('completed', job => {
          if (job.data.seq === 3) {
            resolve();
          }
        });
      });

      // After both jobs complete, a new add should work normally
      const job3 = await queue.add(
        testName,
        { seq: 3 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      await thirdCompleted;
      expect(processCount).toBe(3);

      await worker.close();
    });

    it('should work with ttl option', async () => {
      const testName = 'test';
      const deduplicationId = 'dedup-ttl-active-1';
      const processedData: any[] = [];

      let resolveFirstProcessing: () => void;
      const firstProcessingStarted = new Promise<void>(resolve => {
        resolveFirstProcessing = resolve;
      });

      const worker = new Worker(
        queueName,
        async job => {
          if (processedData.length === 0) {
            resolveFirstProcessing();
            await delay(300);
          }
          processedData.push(job.data);
        },
        { autorun: false, connection, prefix },
      );
      await worker.waitUntilReady();

      const allCompleted = new Promise<void>(resolve => {
        let completed = 0;
        worker.on('completed', () => {
          completed++;
          if (completed === 2) {
            resolve();
          }
        });
      });

      worker.run();

      // First job with ttl
      await queue.add(
        testName,
        { seq: 1 },
        {
          deduplication: {
            id: deduplicationId,
            ttl: 10000,
            keepLastIfActive: true,
          },
        },
      );

      await firstProcessingStarted;

      // Second job while first is active — next job data stored
      await queue.add(
        testName,
        { seq: 2 },
        {
          deduplication: {
            id: deduplicationId,
            ttl: 10000,
            keepLastIfActive: true,
          },
        },
      );

      await allCompleted;

      expect(processedData).toHaveLength(2);
      expect(processedData[0]).toEqual({ seq: 1 });
      expect(processedData[1]).toEqual({ seq: 2 });

      await worker.close();
    });

    it('should add next job to paused list when queue is paused and process after resume', async () => {
      const testName = 'test';
      const deduplicationId = 'dedupPause';
      const processedData: any[] = [];

      let firstJobResolve: () => void;
      const firstProcessingStarted = new Promise<void>(
        resolve => (firstJobResolve = resolve),
      );

      let allowFirstToComplete: () => void;
      const firstJobGate = new Promise<void>(
        resolve => (allowFirstToComplete = resolve),
      );

      const worker = new Worker(
        queueName,
        async job => {
          if (processedData.length === 0) {
            firstJobResolve();
            await firstJobGate;
          }
          processedData.push(job.data);
        },
        { autorun: false, connection, prefix },
      );
      await worker.waitUntilReady();

      const allCompleted = new Promise<void>(resolve => {
        let completed = 0;
        worker.on('completed', () => {
          completed++;
          if (completed === 2) {
            resolve();
          }
        });
      });

      worker.run();

      // Add first job
      await queue.add(
        testName,
        { seq: 1 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      await firstProcessingStarted;

      // Pause the queue while first job is active
      await queue.pause();

      // Add second job while paused and first is active
      await queue.add(
        testName,
        { seq: 2 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      // Let first job complete — moveToFinished should put next job in paused list
      allowFirstToComplete();

      // Wait a bit for the first job to finish
      await delay(500);

      // Verify the next job is in paused state (not processed yet)
      expect(processedData).toHaveLength(1);
      expect(processedData[0]).toEqual({ seq: 1 });

      // Resume the queue — paused jobs move to wait
      await queue.resume();

      await allCompleted;

      expect(processedData).toHaveLength(2);
      expect(processedData[0]).toEqual({ seq: 1 });
      expect(processedData[1]).toEqual({ seq: 2 });

      await worker.close();
    });

    it('should allow delay with keepLastIfActive', async () => {
      const deduplicationId = 'dedupDelay';

      const job = await queue.add(
        'test',
        { seq: 1 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
          delay: 5000,
        },
      );

      expect(job.id).toBeDefined();

      const state = await job.getState();
      expect(state).toBe('delayed');
    });

    it('should allow queue default delay with keepLastIfActive', async () => {
      const queueWithDelay = new Queue(queueName, {
        connection,
        prefix,
        defaultJobOptions: { delay: 5000 },
      });

      const deduplicationId = 'dedupDefaultDelay';

      try {
        const job = await queueWithDelay.add(
          'test',
          { seq: 1 },
          {
            deduplication: {
              id: deduplicationId,
              keepLastIfActive: true,
            },
          },
        );

        expect(job.id).toBeDefined();

        const state = await job.getState();
        expect(state).toBe('delayed');
      } finally {
        await queueWithDelay.close();
      }
    });

    it('should requeue with delay when active job completes and next job was stored', async () => {
      const deduplicationId = 'dedupDelayRequeue';
      const processedData: any[] = [];
      const delay = 1000;

      let resolveFirstProcessing: () => void;
      const firstProcessingStarted = new Promise<void>(resolve => {
        resolveFirstProcessing = resolve;
      });

      let resolveSecondCompleted: () => void;
      const secondCompleted = new Promise<void>(resolve => {
        resolveSecondCompleted = resolve;
      });

      const worker = new Worker(
        queueName,
        async job => {
          processedData.push(job.data);
          if (processedData.length === 1) {
            resolveFirstProcessing!();
            // Hold active long enough for a second add to arrive
            await new Promise(r => setTimeout(r, 500));
          }
        },
        { connection, prefix, autorun: false },
      );

      worker.on('completed', () => {
        if (processedData.length === 2) {
          resolveSecondCompleted!();
        }
      });

      // First job – added with delay
      await queue.add(
        'test',
        { seq: 1 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
          delay,
        },
      );

      worker.run();

      // Wait until first job is active
      await firstProcessingStarted;

      // Add a second job while first is active — should be stored
      await queue.add(
        'test',
        { seq: 2 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
          delay,
        },
      );

      await secondCompleted;

      expect(processedData).toHaveLength(2);
      expect(processedData[0]).toEqual({ seq: 1 });
      expect(processedData[1]).toEqual({ seq: 2 });

      await worker.close();
    });

    it('should requeue next job when active job fails permanently', async () => {
      const testName = 'test';
      const deduplicationId = 'dedup-fail-1';
      const processedData: any[] = [];

      let resolveFirstProcessing: () => void;
      const firstProcessingStarted = new Promise<void>(resolve => {
        resolveFirstProcessing = resolve;
      });

      const worker = new Worker(
        queueName,
        async job => {
          processedData.push(job.data);
          if (processedData.length === 1) {
            resolveFirstProcessing();
            // Hold the first job active for a while then fail it
            await delay(500);
            throw new Error('intentional failure');
          }
        },
        { autorun: false, connection, prefix },
      );
      await worker.waitUntilReady();

      const firstFailed = new Promise<void>(resolve => {
        worker.on('failed', () => {
          resolve();
        });
      });

      const secondCompleted = new Promise<void>(resolve => {
        worker.on('completed', () => {
          resolve();
        });
      });

      worker.run();

      // Add first job
      const job1 = await queue.add(
        testName,
        { seq: 1 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
          attempts: 1,
        },
      );

      await firstProcessingStarted;

      // Add second job while first is active
      const job2 = await queue.add(
        testName,
        { seq: 2 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      expect(job2.id).toBe(job1.id);

      await firstFailed;
      await secondCompleted;

      // Both jobs processed: first failed, second completed with latest data
      expect(processedData).toHaveLength(2);
      expect(processedData[0]).toEqual({ seq: 1 });
      expect(processedData[1]).toEqual({ seq: 2 });

      await worker.close();
    });

    it('should requeue next job only after retries are exhausted', async () => {
      const testName = 'test';
      const deduplicationId = 'dedup-retry-1';
      const processedData: any[] = [];
      let attemptCount = 0;

      let resolveFirstProcessing: () => void;
      const firstProcessingStarted = new Promise<void>(resolve => {
        resolveFirstProcessing = resolve;
      });

      const worker = new Worker(
        queueName,
        async job => {
          if (job.data.seq === 1) {
            attemptCount++;
            if (attemptCount === 1) {
              resolveFirstProcessing();
              await delay(300);
            }
            // Fail on all attempts for the first job
            throw new Error('retry failure');
          }
          processedData.push(job.data);
        },
        { autorun: false, connection, prefix },
      );
      await worker.waitUntilReady();

      const allDone = new Promise<void>(resolve => {
        let completedCount = 0;
        worker.on('completed', () => {
          completedCount++;
          if (completedCount === 1) {
            resolve();
          }
        });
      });

      // Wait for the retries-exhausted event to confirm all retries happened
      const retriesExhausted = new Promise<void>(resolve => {
        queueEvents.on('retries-exhausted', () => {
          resolve();
        });
      });

      worker.run();

      // Add first job with 3 attempts
      await queue.add(
        testName,
        { seq: 1 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
          attempts: 3,
          backoff: { type: 'fixed', delay: 50 },
        },
      );

      await firstProcessingStarted;

      // Add second job while first is active
      await queue.add(
        testName,
        { seq: 2 },
        {
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      await retriesExhausted;
      await allDone;

      // First job retried 3 times (all failed), then next job was created and completed
      expect(attemptCount).toBe(3);
      expect(processedData).toHaveLength(1);
      expect(processedData[0]).toEqual({ seq: 2 });

      await worker.close();
    });

    it('should prevent parallel execution even when ttl expires while job is active', async () => {
      const testName = 'test';
      const deduplicationId = 'dedup-ttl-expire-1';
      const processedData: any[] = [];

      let resolveFirstProcessing: () => void;
      const firstProcessingStarted = new Promise<void>(resolve => {
        resolveFirstProcessing = resolve;
      });

      const worker = new Worker(
        queueName,
        async job => {
          if (processedData.length === 0) {
            resolveFirstProcessing();
            // Hold first job active longer than the TTL (200ms)
            await delay(500);
          }
          processedData.push(job.data);
        },
        { autorun: false, connection, prefix },
      );
      await worker.waitUntilReady();

      const allCompleted = new Promise<void>(resolve => {
        let count = 0;
        worker.on('completed', () => {
          count++;
          if (count === 2) {
            resolve();
          }
        });
      });

      worker.run();

      // Add first job with a short TTL
      const job1 = await queue.add(
        testName,
        { seq: 1 },
        {
          deduplication: {
            id: deduplicationId,
            ttl: 200,
            keepLastIfActive: true,
          },
        },
      );

      await firstProcessingStarted;

      // Wait for TTL to expire while job is still active
      await delay(300);

      // Add second job after TTL expired — should still be deduplicated
      // because keepLastIfActive prevents the dedup key from expiring
      const job2 = await queue.add(
        testName,
        { seq: 2 },
        {
          deduplication: {
            id: deduplicationId,
            ttl: 200,
            keepLastIfActive: true,
          },
        },
      );

      // Should still be deduplicated (returns first job's ID)
      expect(job2.id).toBe(job1.id);

      await allCompleted;

      expect(processedData).toHaveLength(2);
      expect(processedData[0]).toEqual({ seq: 1 });
      expect(processedData[1]).toEqual({ seq: 2 });

      await worker.close();
    });

    it('should preserve custom jobId when requeuing proto-job', async () => {
      const testName = 'test';
      const deduplicationId = 'dedup-custom-id-1';
      const processedJobs: { id: string | undefined; data: any }[] = [];

      let resolveFirstProcessing: () => void;
      const firstProcessingStarted = new Promise<void>(resolve => {
        resolveFirstProcessing = resolve;
      });

      const worker = new Worker(
        queueName,
        async job => {
          if (processedJobs.length === 0) {
            resolveFirstProcessing();
            await delay(500);
          }
          processedJobs.push({ id: job.id, data: job.data });
        },
        { autorun: false, connection, prefix },
      );
      await worker.waitUntilReady();

      const allCompleted = new Promise<void>(resolve => {
        let count = 0;
        worker.on('completed', () => {
          count++;
          if (count === 2) {
            resolve();
          }
        });
      });

      worker.run();

      // Add first job with a custom jobId
      await queue.add(
        testName,
        { seq: 1 },
        {
          jobId: 'my-custom-uuid-1',
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      await firstProcessingStarted;

      // Add second job with a different custom jobId while first is active
      await queue.add(
        testName,
        { seq: 2 },
        {
          jobId: 'my-custom-uuid-2',
          deduplication: {
            id: deduplicationId,
            keepLastIfActive: true,
          },
        },
      );

      await allCompleted;

      expect(processedJobs).toHaveLength(2);
      expect(processedJobs[0].id).toBe('my-custom-uuid-1');
      expect(processedJobs[0].data).toEqual({ seq: 1 });
      expect(processedJobs[1].id).toBe('my-custom-uuid-2');
      expect(processedJobs[1].data).toEqual({ seq: 2 });

      await worker.close();
    });
  });
});
