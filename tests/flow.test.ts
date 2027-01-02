import { getRedisClient } from './utils/get-redis-client';
import {
  describe,
  beforeEach,
  afterEach,
  beforeAll,
  afterAll,
  it,
  expect,
  vi,
} from 'vitest';

import { randomUUID } from '../src/utils';
import {
  Job,
  Queue,
  QueueEvents,
  Worker,
  FlowProducer,
  JobNode,
  WaitingChildrenError,
  DelayedError,
  RateLimitError,
} from '../src/classes';
import { delay } from '../src/utils';
import { createTestConnection } from './utils/connection-factory';
import { cleanupQueue } from './utils/cleanup-queue';
import { IRedisClient } from '../src/interfaces';

/**
 * Backend-agnostic qualified queue name. Derives the qualifier (the `bull:`
 * prefix on Redis, or nothing on PostgreSQL) from a reference queue whose
 * `qualifiedName` is known, so job/parent key assertions hold on any backend.
 */
const qualify = (
  ref: { qualifiedName: string; name: string },
  queueName: string,
): string =>
  `${ref.qualifiedName.slice(
    0,
    ref.qualifiedName.length - ref.name.length,
  )}${queueName}`;

describe('flows', () => {
  const prefix = process.env.BULLMQ_TEST_PREFIX || 'bull';

  let queue: Queue;
  let queueName: string;

  let connection: IRedisClient;
  beforeAll(async () => {
    connection = createTestConnection();
  });

  beforeEach(async () => {
    queueName = `test-${randomUUID()}`;
    queue = new Queue(queueName, { connection, prefix });
  });

  afterEach(async () => {
    await queue.close();
    await cleanupQueue(queueName);
  });

  afterAll(async function () {
    await connection.quit();
  });

  it('keeps a parent waiting when a child attachment fails', async () => {
    const completedChildId = `completed-${randomUUID()}`;
    const worker = new Worker(queueName, async () => {}, {
      connection,
      prefix,
    });
    try {
      await worker.waitUntilReady();

      const completed = new Promise<void>(resolve =>
        worker.once('completed', () => resolve()),
      );
      await queue.add('completed-child', {}, { jobId: completedChildId });
      await completed;
    } finally {
      await worker.close();
    }

    const flow = new FlowProducer({ connection, prefix });
    try {
      await flow.add({
        name: 'source-parent',
        queueName,
        opts: { jobId: 'source-parent' },
        children: [
          {
            name: 'conflicting-child',
            queueName,
            opts: { jobId: 'conflicting-child' },
          },
        ],
      });

      const target = await flow.add({
        name: 'target-parent',
        queueName,
        opts: { jobId: 'target-parent' },
        children: [
          {
            name: 'completed-child',
            queueName,
            opts: { jobId: completedChildId },
          },
          {
            name: 'conflicting-child',
            queueName,
            opts: { jobId: 'conflicting-child' },
          },
        ],
      });

      expect(await target.job.getState()).toBe('waiting-children');
      await expect(target.job.getDependenciesCount()).resolves.toMatchObject({
        processed: 1,
        unprocessed: 0,
      });
    } finally {
      await flow.close();
    }
  });

  describe('when removeOnFail is true in last pending child', () => {
    it('moves parent to wait without getting stuck', async () => {
      const worker = new Worker(
        queueName,
        async job => {
          if (job.name === 'child0') {
            throw new Error('fail');
          }
        },
        { connection, prefix },
      );
      await worker.waitUntilReady();

      const flow = new FlowProducer({ connection, prefix });
      await flow.add({
        name: 'parent',
        data: {},
        queueName,
        children: [
          {
            queueName,
            name: 'child0',
            data: {},
            opts: {
              removeOnFail: true,
            },
          },
          {
            queueName,
            name: 'child1',
            data: {},
          },
        ],
      });

      const completed = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job) => {
          try {
            if (job.name === 'parent') {
              const { processed } = await job.getDependenciesCount();
              expect(processed).toBe(1);
              resolve();
            }
          } catch (err) {
            reject(err);
          }
        });
      });

      await completed;
      await flow.close();
      await worker.close();
    });
  });

  describe('when the last unfinished child of a deduplicated parent is cleaned', () => {
    it('removes the parent and its deduplication key', async () => {
      const dedupId = 'dedup-parent-removed-with-child';
      const token = 'dedup-parent-token';
      const parent = await queue.add(
        'parent',
        {},
        { deduplication: { id: dedupId } },
      );
      expect(await queue.getDeduplicationJobId(dedupId)).toBe(parent.id);

      const worker = new Worker(queueName, async () => {}, {
        connection,
        prefix,
        autorun: false,
      });
      try {
        await worker.waitUntilReady();
        const activeParent = (await worker.getNextJob(token)) as Job;
        expect(activeParent.id).toBe(parent.id);

        await queue.add(
          'child',
          {},
          {
            delay: 60000,
            parent: { id: parent.id!, queue: queue.qualifiedName },
          },
        );
        const shouldWait = await activeParent.moveToWaitingChildren(token);
        expect(shouldWait).toBe(true);
        expect(await activeParent.getState()).toBe('waiting-children');

        await queue.clean(0, 10, 'delayed');

        expect(await queue.getJob(parent.id!)).toBeUndefined();
        expect(await queue.getDeduplicationJobId(dedupId)).toBeNull();
      } finally {
        await worker.close();
      }
    });
  });

  describe('when removeOnComplete is true in children', () => {
    it('keeps children results in parent', async () => {
      const worker = new Worker(
        queueName,
        async job => {
          return job.name;
        },
        { connection, prefix },
      );
      await worker.waitUntilReady();

      const flow = new FlowProducer({ connection, prefix });
      const { children } = await flow.add({
        name: 'parent',
        data: {},
        queueName,
        children: [
          {
            queueName,
            name: 'child0',
            data: {},
            opts: {
              removeOnComplete: true,
            },
          },
          {
            queueName,
            name: 'child1',
            data: {},
            opts: {
              removeOnComplete: true,
            },
          },
        ],
      });

      const completed = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job) => {
          try {
            if (job.name === 'parent') {
              const { processed } = await job.getDependencies();
              expect(Object.keys(processed!).length).toBe(2);
              const { queueQualifiedName, id, name } = children![0].job;
              expect(processed![`${queueQualifiedName}:${id}`]).toBe(name);
              const {
                queueQualifiedName: queueQualifiedName2,
                id: id2,
                name: name2,
              } = children![1].job;
              expect(processed![`${queueQualifiedName2}:${id2}`]).toBe(name2);
              resolve();
            }
          } catch (err) {
            reject(err);
          }
        });
      });

      await completed;
      await flow.close();
      await worker.close();
    });
  });

  describe('when removeOnComplete contains age in children and time is reached', () => {
    it('keeps children results in parent', async () => {
      const worker = new Worker(
        queueName,
        async job => {
          await delay(1000);
          return job.name;
        },
        { connection, prefix, removeOnComplete: { age: 1 } },
      );
      await worker.waitUntilReady();

      const flow = new FlowProducer({ connection, prefix });
      const { children } = await flow.add(
        {
          name: 'parent',
          data: {},
          queueName,
          children: [
            {
              queueName,
              name: 'child0',
              data: {},
              opts: {
                removeOnComplete: {
                  age: 1,
                },
              },
            },
            {
              queueName,
              name: 'child1',
              data: {},
              opts: {
                removeOnComplete: {
                  age: 1,
                },
              },
            },
          ],
          opts: {
            removeOnComplete: {
              age: 1,
            },
          },
        },
        {
          queuesOptions: {
            [queueName]: {
              defaultJobOptions: {
                removeOnComplete: {
                  age: 1,
                },
              },
            },
          },
        },
      );

      const completed = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job) => {
          try {
            if (job.name === 'parent') {
              const { processed } = await job.getDependencies();
              expect(Object.keys(processed!).length).toBe(2);
              const { queueQualifiedName, id, name } = children![0].job;
              expect(processed![`${queueQualifiedName}:${id}`]).toBe(name);
              const {
                queueQualifiedName: queueQualifiedName2,
                id: id2,
                name: name2,
              } = children![1].job;
              expect(processed![`${queueQualifiedName2}:${id2}`]).toBe(name2);
              resolve();
            }
          } catch (err) {
            reject(err);
          }
        });
      });

      await completed;
      const remainingJobCount = await queue.getCompletedCount();

      expect(remainingJobCount).toBe(1);
      await worker.close();
      await flow.close();
    }); // TODO: Add { timeout: 8000 } to the it() options
  });

  it('should process children before the parent', async () => {
    const name = 'child-job';
    const values = [
      { bar: 'something' },
      { baz: 'something' },
      { qux: 'something' },
    ];

    const parentQueueName = `parent-queue-${randomUUID()}`;

    let childrenProcessor,
      parentProcessor,
      processedChildren = 0;
    const processingChildren = new Promise<void>(
      resolve =>
        (childrenProcessor = async (job: Job) => {
          processedChildren++;

          if (processedChildren == values.length) {
            resolve();
          }
          return values[job.data.idx];
        }),
    );

    const processingParent = new Promise<void>((resolve, reject) => [
      (parentProcessor = async (job: Job) => {
        try {
          const { processed, nextProcessedCursor } = await job.getDependencies({
            processed: {},
          });
          expect(nextProcessedCursor).toBe(0);
          expect(Object.keys(processed!)).toHaveLength(3);

          const childrenValues = await job.getChildrenValues();

          for (let i = 0; i < values.length; i++) {
            const jobKey = queue.toKey(tree.children![i].job.id!);
            expect(childrenValues[jobKey]).toEqual(values[i]);
          }
          resolve();
        } catch (err) {
          console.error(err);
          reject(err);
        }
      }),
    ]);

    const parentWorker = new Worker(parentQueueName, parentProcessor, {
      connection,
      prefix,
    });
    const childrenWorker = new Worker(queueName, childrenProcessor, {
      connection,
      prefix,
    });
    await parentWorker.waitUntilReady();
    await childrenWorker.waitUntilReady();

    const flow = new FlowProducer({ connection, prefix });
    const tree = await flow.add({
      name: 'parent-job',
      queueName: parentQueueName,
      data: {},
      children: [
        { name, data: { idx: 0, foo: 'bar' }, queueName },
        { name, data: { idx: 1, foo: 'baz' }, queueName },
        { name, data: { idx: 2, foo: 'qux' }, queueName },
      ],
    });

    expect(tree).toHaveProperty('job');
    expect(tree).toHaveProperty('children');

    const { children, job } = tree;
    const parentState = await job.getState();

    expect(parentState).toEqual('waiting-children');
    expect(children).toHaveLength(3);

    expect(children![0].job.id).toBeTruthy();
    expect(children![0].job.data.foo).toEqual('bar');
    expect(children![0].job.parent).toEqual({
      id: job.id,
      queueKey: `${qualify(queue, parentQueueName)}`,
    });
    expect(children![1].job.id).toBeTruthy();
    expect(children![1].job.data.foo).toEqual('baz');
    expect(children![2].job.id).toBeTruthy();
    expect(children![2].job.data.foo).toEqual('qux');

    await processingChildren;
    await childrenWorker.close();

    await processingParent;
    await parentWorker.close();

    await flow.close();

    await cleanupQueue(parentQueueName);
  });

  it('should allow parent opts on the root job', async () => {
    const name = 'child-job';
    const values = [{ bar: 'something' }, { baz: 'something' }];

    const parentQueueName = `parent-queue-${randomUUID()}`;
    const grandparentQueueName = `grandparent-queue-${randomUUID()}`;
    const grandparentQueue = new Queue(grandparentQueueName, {
      connection,
      prefix,
    });
    const grandparentJob = await grandparentQueue.add('grandparent', {
      foo: 'bar',
    });

    let childrenProcessor,
      parentProcessor,
      processedChildren = 0;
    const processingChildren = new Promise<void>(
      resolve =>
        (childrenProcessor = async (job: Job) => {
          processedChildren++;

          if (processedChildren == values.length) {
            resolve();
          }
          return values[job.data.idx];
        }),
    );

    const processingParent = new Promise<void>((resolve, reject) => [
      (parentProcessor = async (job: Job) => {
        try {
          const { processed, nextProcessedCursor } = await job.getDependencies({
            processed: {},
          });
          expect(nextProcessedCursor).toBe(0);
          expect(Object.keys(processed!)).toHaveLength(2);

          const childrenValues = await job.getChildrenValues();

          for (let i = 0; i < values.length; i++) {
            const jobKey = queue.toKey(tree.children![i].job.id!);
            expect(childrenValues[jobKey]).toEqual(values[i]);
          }
          resolve();
        } catch (err) {
          console.error(err);
          reject(err);
        }
      }),
    ]);

    const parentWorker = new Worker(parentQueueName, parentProcessor, {
      connection,
      prefix,
    });
    const childrenWorker = new Worker(queueName, childrenProcessor, {
      connection,
      prefix,
    });
    await parentWorker.waitUntilReady();
    await childrenWorker.waitUntilReady();

    const flow = new FlowProducer({ connection, prefix });
    const tree = await flow.add({
      name: 'parent-job',
      queueName: parentQueueName,
      data: {},
      children: [
        { name, data: { idx: 0, foo: 'bar' }, queueName },
        { name, data: { idx: 1, foo: 'baz' }, queueName },
      ],
      opts: {
        parent: {
          id: grandparentJob.id!,
          queue: `${qualify(queue, grandparentQueueName)}`,
        },
      },
    });

    expect(tree).toHaveProperty('job');
    expect(tree).toHaveProperty('children');

    const { children, job } = tree;

    expect(job.parentKey).toBe(
      `${qualify(queue, grandparentQueueName)}:${grandparentJob.id}`,
    );
    const parentState = await job.getState();

    expect(parentState).toEqual('waiting-children');
    expect(children).toHaveLength(2);

    await processingChildren;
    await childrenWorker.close();

    await processingParent;
    await parentWorker.close();

    await flow.close();

    await grandparentQueue.close();
    await cleanupQueue(grandparentQueueName);
    await cleanupQueue(parentQueueName);
  });

  describe('when removeChildDependency is called', () => {
    describe('when last child call this method', () => {
      it('moves parent to wait', async () => {
        const flow = new FlowProducer({ connection, prefix });
        const { job, children } = await flow.add({
          name: 'parent',
          data: {},
          queueName,
          children: [
            {
              queueName,
              name: 'child0',
              data: {},
              opts: {},
            },
          ],
        });

        const relationshipIsBroken =
          await children![0].job.removeChildDependency();

        expect(relationshipIsBroken).toBe(true);
        expect(children![0].job.parent).toBeUndefined();
        expect(children![0].job.parentKey).toBeUndefined();

        const parentState = await job.getState();

        expect(parentState).toBe('waiting');

        const worker = new Worker(
          queueName,
          async () => {
            await delay(100);
          },
          { connection, prefix },
        );
        await worker.waitUntilReady();

        const completed = new Promise<void>((resolve, reject) => {
          worker.on('completed', async (job: Job) => {
            try {
              if (job.name === 'parent') {
                const { unprocessed, processed, ignored, failed } =
                  await job.getDependenciesCount();
                expect(ignored).toBe(0);
                expect(failed).toBe(0);
                expect(unprocessed).toBe(0);
                expect(processed).toBe(0);
                resolve();
              }
            } catch (err) {
              reject(err);
            }
          });
        });

        await completed;

        await flow.close();
        await worker.close();
      });
    });

    describe('when child is retrieved from getJob', () => {
      it('does not restore the parent reference', async () => {
        const flow = new FlowProducer({ connection, prefix });
        const { job, children } = await flow.add({
          name: 'parent',
          data: {},
          queueName,
          children: [
            {
              queueName,
              name: 'child0',
              data: {},
              opts: {},
            },
          ],
        });

        const relationshipIsBroken =
          await children![0].job.removeChildDependency();

        expect(relationshipIsBroken).toBe(true);
        expect(children![0].job.parent).toBeUndefined();
        expect(children![0].job.parentKey).toBeUndefined();

        const childJob = await queue.getJob(children![0].job.id!);

        expect(childJob?.parent).toBeUndefined();
        expect(childJob?.parentKey).toBeUndefined();

        await flow.close();
      });
    });

    describe('when there are pending children when calling this method', () => {
      it('keeps parent in waiting-children state', async () => {
        const flow = new FlowProducer({ connection, prefix });
        const { job, children } = await flow.add({
          name: 'parent',
          data: {},
          queueName,
          children: [
            {
              queueName,
              name: 'child0',
              data: {},
              opts: {},
            },
            {
              queueName,
              name: 'child1',
              data: {},
              opts: {},
            },
          ],
        });

        const relationshipIsBroken =
          await children![0].job.removeChildDependency();

        expect(relationshipIsBroken).toBe(true);
        expect(children![0].job.parent).toBeUndefined();
        expect(children![0].job.parentKey).toBeUndefined();

        const parentState = await job.getState();

        expect(parentState).toBe('waiting-children');

        const worker = new Worker(
          queueName,
          async () => {
            await delay(100);
          },
          { connection, prefix },
        );
        await worker.waitUntilReady();

        const completed = new Promise<void>((resolve, reject) => {
          worker.on('completed', async (job: Job) => {
            try {
              if (job.name === 'parent') {
                const { unprocessed, processed } =
                  await job.getDependenciesCount();
                expect(unprocessed).toBe(0);
                expect(processed).toBe(1);
                resolve();
              }
            } catch (err) {
              reject(err);
            }
          });
        });

        await completed;

        await flow.close();
        await worker.close();
      });
    });

    describe('when parent does not exist', () => {
      it('throws an error', async () => {
        const flow = new FlowProducer({ connection, prefix });
        const { job, children } = await flow.add({
          name: 'parent',
          data: {},
          queueName,
          children: [
            {
              queueName,
              name: 'child0',
              data: {},
              opts: {},
            },
            {
              queueName,
              name: 'child1',
              data: {},
              opts: {},
            },
          ],
        });

        await job.remove({ removeChildren: false });

        await expect(children![0].job.removeChildDependency()).rejects.toThrow(
          `Missing key for parent job ${
            children![0].job.parentKey
          }. removeChildDependency`,
        );

        await flow.close();
      });
    });

    describe('when child does not exist', () => {
      it('throws an error', async () => {
        const flow = new FlowProducer({ connection, prefix });
        const { children } = await flow.add({
          name: 'parent',
          data: {},
          queueName,
          children: [
            {
              queueName,
              name: 'child0',
              data: {},
              opts: {},
            },
            {
              queueName,
              name: 'child1',
              data: {},
              opts: {},
            },
          ],
        });

        await children![0].job.remove();

        await expect(children![0].job.removeChildDependency()).rejects.toThrow(
          `Missing key for job ${children![0].job.id}. removeChildDependency`,
        );

        await flow.close();
      });
    });
  });

  describe('when ignoreDependencyOnFailure is provided', async () => {
    it('moves parent to wait after children fail', async () => {
      const parentQueueName = `parent-queue-${randomUUID()}`;
      const parentQueue = new Queue(parentQueueName, { connection, prefix });
      const name = 'child-job';

      const parentProcessor = async (job: Job) => {
        const values = await job.getDependencies({
          processed: {},
          ignored: {},
        });
        expect(values).toMatchObject({
          processed: {},
          nextProcessedCursor: 0,
        });
        expect(Object.keys(values.ignored!).length).toBe(3);
        expect(values.nextIgnoredCursor).toBe(0);
      };

      const parentWorker = new Worker(parentQueueName, parentProcessor, {
        connection,
        prefix,
      });
      const childrenWorker = new Worker(
        queueName,
        async () => {
          await delay(10);
          throw new Error('error');
        },
        {
          connection,
          prefix,
        },
      );
      await parentWorker.waitUntilReady();
      await childrenWorker.waitUntilReady();

      const completed = new Promise<void>(resolve => {
        parentWorker.on('completed', async (job: Job) => {
          expect(job.finishedOn).toBeTypeOf('number');
          const counts = await parentQueue.getJobCounts('completed');
          expect(counts.completed).toBe(1);
          resolve();
        });
      });

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [
          {
            name,
            data: { idx: 0, foo: 'bar' },
            queueName,
            opts: { ignoreDependencyOnFailure: true },
          },
          {
            name,
            data: { idx: 1, foo: 'baz' },
            queueName,
            opts: { ignoreDependencyOnFailure: true },
          },
          {
            name,
            data: { idx: 2, foo: 'qux' },
            queueName,
            opts: { ignoreDependencyOnFailure: true },
          },
        ],
      });

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;
      const parentState = await job.getState();

      expect(parentState).toEqual('waiting-children');
      expect(children).toHaveLength(3);

      expect(children![0].job.id).toBeTruthy();
      expect(children![0].job.data.foo).toEqual('bar');
      expect(children![1].job.id).toBeTruthy();
      expect(children![1].job.data.foo).toEqual('baz');
      expect(children![2].job.id).toBeTruthy();
      expect(children![2].job.data.foo).toEqual('qux');

      await completed;

      const { ignored } = await job.getDependenciesCount({ ignored: true });

      expect(ignored).toBe(3);

      const ignoredChildrenValues = await job.getIgnoredChildrenFailures();

      expect(ignoredChildrenValues).toEqual({
        [`${queue.qualifiedName}:${children![0].job.id}`]: 'error',
        [`${queue.qualifiedName}:${children![1].job.id}`]: 'error',
        [`${queue.qualifiedName}:${children![2].job.id}`]: 'error',
      });

      const flowTree = await flow.getFlow({
        id: job.id!,
        queueName: parentQueueName,
      });
      expect(flowTree.children?.length).toBe(3);

      await childrenWorker.close();
      await parentWorker.close();
      await flow.close();
      await parentQueue.close();

      await cleanupQueue(parentQueueName);
    }); // TODO: Add { timeout: 8000 } to the it() options
  });

  describe('when removeDependencyOnFailure is provided', async () => {
    it('moves parent to wait after children fail', async () => {
      const parentQueueName = `parent-queue-${randomUUID()}`;
      const parentQueue = new Queue(parentQueueName, { connection, prefix });
      const name = 'child-job';

      const parentProcessor = async (job: Job) => {
        const values = await job.getDependencies({
          processed: {},
        });
        expect(values).toEqual({
          processed: {},
          nextProcessedCursor: 0,
        });
      };

      const parentWorker = new Worker(parentQueueName, parentProcessor, {
        connection,
        prefix,
      });
      const childrenWorker = new Worker(
        queueName,
        async () => {
          await delay(10);
          throw new Error('error');
        },
        {
          connection,
          prefix,
        },
      );
      await parentWorker.waitUntilReady();
      await childrenWorker.waitUntilReady();

      const completed = new Promise<void>((resolve, reject) => {
        parentWorker.on('completed', async (job: Job) => {
          try {
            expect(job.finishedOn).toBeTypeOf('number');
            const counts = await parentQueue.getJobCounts('completed');
            expect(counts.completed).toBe(1);
            resolve();
          } catch (error) {
            reject(error);
          }
        });
      });

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [
          {
            name,
            data: { idx: 0, foo: 'bar' },
            queueName,
            opts: { removeDependencyOnFailure: true },
          },
          {
            name,
            data: { idx: 1, foo: 'baz' },
            queueName,
            opts: { removeDependencyOnFailure: true },
          },
          {
            name,
            data: { idx: 2, foo: 'qux' },
            queueName,
            opts: { removeDependencyOnFailure: true },
          },
        ],
      });

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;
      const parentState = await job.getState();

      expect(parentState).toEqual('waiting-children');
      expect(children).toHaveLength(3);

      expect(children![0].job.id).toBeTruthy();
      expect(children![0].job.data.foo).toEqual('bar');
      expect(children![1].job.id).toBeTruthy();
      expect(children![1].job.data.foo).toEqual('baz');
      expect(children![2].job.id).toBeTruthy();
      expect(children![2].job.data.foo).toEqual('qux');

      await completed;
      await childrenWorker.close();
      await parentWorker.close();
      await flow.close();
      await parentQueue.close();

      await cleanupQueue(parentQueueName);
    }); // TODO: Add { timeout: 8000 } to the it() options
  });

  describe('when chaining flows at runtime using step jobs', () => {
    it('should wait children as one step of the parent job', async () => {
      // TODO: Move timeout to test options: { timeout: 8000 }
      const childrenQueueName = `children-queue-${randomUUID()}`;
      const grandchildrenQueueName = `grandchildren-queue-${randomUUID()}`;

      enum Step {
        Initial,
        Second,
        Third,
        Finish,
      }

      const flow = new FlowProducer({ connection, prefix });

      const childrenWorker = new Worker(
        childrenQueueName,
        async () => {
          await delay(10);
        },
        { connection, prefix },
      );
      const grandchildrenWorker = new Worker(
        grandchildrenQueueName,
        async () => {
          await delay(10);
        },
        { connection, prefix },
      );

      const worker = new Worker(
        queueName,
        async (job: Job, token?: string) => {
          let step = job.data.step;
          while (step !== Step.Finish) {
            switch (step) {
              case Step.Initial: {
                await flow.add({
                  name: 'child-job',
                  queueName: childrenQueueName,
                  data: {},
                  children: [
                    {
                      name: 'grandchild-job',
                      data: { idx: 0, foo: 'bar' },
                      queueName: grandchildrenQueueName,
                    },
                    {
                      name: 'grandchild-job',
                      data: { idx: 1, foo: 'baz' },
                      queueName: grandchildrenQueueName,
                    },
                  ],
                  opts: {
                    parent: {
                      id: job.id!,
                      queue: job.queueQualifiedName,
                    },
                  },
                });
                await job.updateData({
                  step: Step.Second,
                });
                step = Step.Second;
                break;
              }
              case Step.Second: {
                await job.updateData({
                  step: Step.Third,
                });
                step = Step.Third;
                break;
              }
              case Step.Third: {
                const shouldWait = await job.moveToWaitingChildren(token!);
                if (!shouldWait) {
                  await job.updateData({
                    step: Step.Finish,
                  });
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
      await childrenWorker.waitUntilReady();
      await grandchildrenWorker.waitUntilReady();
      await worker.waitUntilReady();

      await queue.add(
        'test',
        { step: Step.Initial },
        {
          attempts: 3,
          backoff: 1000,
        },
      );

      await new Promise<void>(resolve => {
        worker.on('completed', job => {
          expect(job.returnvalue).toBe(Step.Finish);
          resolve();
        });
      });

      await flow.close();
      await worker.close();
      await childrenWorker.close();
      await grandchildrenWorker.close();
      await cleanupQueue(childrenQueueName);
      await cleanupQueue(grandchildrenQueueName);
    });

    describe('when parent has pending children to be processed when trying to move it to completed', () => {
      it('should fail parent with pending dependencies error', async () => {
        const childrenQueueName = `children-queue-${randomUUID()}`;

        enum Step {
          Initial,
          Second,
          Third,
          Finish,
        }

        const flow = new FlowProducer({ connection, prefix });

        const worker = new Worker(
          queueName,
          async (job: Job, token?: string) => {
            let step = job.data.step;
            while (step !== Step.Finish) {
              switch (step) {
                case Step.Initial: {
                  await flow.add({
                    name: 'child-job',
                    queueName: childrenQueueName,
                    data: {},
                    opts: {
                      parent: {
                        id: job.id!,
                        queue: job.queueQualifiedName,
                      },
                    },
                  });
                  await job.updateData({
                    step: Step.Second,
                  });
                  step = Step.Second;
                  break;
                }
                case Step.Second: {
                  await job.updateData({
                    step: Step.Finish,
                  });
                  step = Step.Finish;
                  break;
                }
                default: {
                  throw new Error('invalid step');
                }
              }
            }
          },
          { autorun: false, connection, prefix },
        );
        const queueEvents = new QueueEvents(queueName, {
          connection,
          prefix,
        });
        await queueEvents.waitUntilReady();
        await worker.waitUntilReady();

        const job = await queue.add('test', { step: Step.Initial });

        const failed = new Promise<void>((resolve, rejects) => {
          queueEvents.on('failed', async ({ jobId, failedReason, prev }) => {
            try {
              if (jobId === job.id) {
                expect(prev).toBe('active');
                expect(failedReason).toBe(
                  `Job ${jobId} has pending dependencies. moveToFinished`,
                );
                resolve();
              }
            } catch (error) {
              rejects(error);
            }
          });
        });

        worker.run();
        await failed;

        await flow.close();
        await worker.close();
        await queueEvents.close();
        await cleanupQueue(childrenQueueName);
      });

      describe('when parent has pending children to be processed when trying to move it to completed', () => {
        it('should fail parent with pending dependencies error', async () => {
          const childrenQueueName = `children-queue-${randomUUID()}`;

          enum Step {
            Initial,
            Second,
            Third,
            Finish,
          }

          const flow = new FlowProducer({ connection, prefix });

          const worker = new Worker(
            queueName,
            async (job: Job, token?: string) => {
              let step = job.data.step;
              while (step !== Step.Finish) {
                switch (step) {
                  case Step.Initial: {
                    await flow.add({
                      name: 'child-job',
                      queueName: childrenQueueName,
                      data: {},
                      opts: {
                        parent: {
                          id: job.id!,
                          queue: job.queueQualifiedName,
                        },
                        failParentOnFailure: true,
                      },
                    });
                    await job.updateData({
                      step: Step.Second,
                    });
                    step = Step.Second;
                    break;
                  }
                  case Step.Second: {
                    await delay(100);
                    await job.updateData({
                      step: Step.Finish,
                    });
                    step = Step.Finish;
                    break;
                  }
                  default: {
                    throw new Error('invalid step');
                  }
                }
              }
            },
            { autorun: false, connection, prefix },
          );
          const queueEvents = new QueueEvents(queueName, {
            connection,
            prefix,
          });
          await queueEvents.waitUntilReady();
          await worker.waitUntilReady();

          const job = await queue.add('test', { step: Step.Initial });

          const failed = new Promise<void>((resolve, rejects) => {
            queueEvents.on('failed', async ({ jobId, failedReason, prev }) => {
              try {
                if (jobId === job.id) {
                  expect(prev).toBe('active');
                  expect(failedReason).toBe(
                    `Job ${jobId} has pending dependencies. moveToFinished`,
                  );
                  resolve();
                }
              } catch (error) {
                rejects(error);
              }
            });
          });

          worker.run();
          await failed;

          await flow.close();
          await worker.close();
          await queueEvents.close();
          await cleanupQueue(childrenQueueName);
        });
      });
    });

    describe('when parent is not in waiting-children state when one child with failParentOnFailure failed', () => {
      it('should fail parent when trying to move it to waiting children', async () => {
        const childrenQueueName = `children-queue-${randomUUID()}`;
        const grandchildrenQueueName = `grandchildren-queue-${randomUUID()}`;

        enum Step {
          Initial,
          Second,
          Third,
          Finish,
        }

        const flow = new FlowProducer({ connection, prefix });

        const grandchildrenWorker = new Worker(
          grandchildrenQueueName,
          async () => {
            throw new Error('fail');
          },
          { connection, prefix },
        );

        const childrenWorker = new Worker(childrenQueueName, async () => {}, {
          connection,
          prefix,
        });

        const worker = new Worker(
          queueName,
          async (job: Job, token?: string) => {
            let step = job.data.step;
            while (step !== Step.Finish) {
              switch (step) {
                case Step.Initial: {
                  await flow.add({
                    name: 'child-job',
                    queueName: childrenQueueName,
                    data: {},
                    children: [
                      {
                        name: 'grandchild-job',
                        data: { idx: 0, foo: 'bar' },
                        queueName: grandchildrenQueueName,
                        opts: {
                          failParentOnFailure: true,
                        },
                      },
                    ],
                    opts: {
                      parent: {
                        id: job.id!,
                        queue: job.queueQualifiedName,
                      },
                      failParentOnFailure: true,
                    },
                  });
                  await job.updateData({
                    step: Step.Second,
                  });
                  step = Step.Second;
                  break;
                }
                case Step.Second: {
                  await job.updateData({
                    step: Step.Third,
                  });
                  step = Step.Third;
                  break;
                }
                case Step.Third: {
                  await delay(1000);
                  const shouldWait = await job.moveToWaitingChildren(token!);
                  if (!shouldWait) {
                    await job.updateData({
                      step: Step.Finish,
                    });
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
        const queueEvents = new QueueEvents(queueName, {
          connection,
          prefix,
        });
        await queueEvents.waitUntilReady();
        await grandchildrenWorker.waitUntilReady();
        await childrenWorker.waitUntilReady();
        await worker.waitUntilReady();

        const job = await queue.add(
          'test',
          { step: Step.Initial },
          {
            attempts: 3,
            backoff: 1000,
          },
        );

        const failed = new Promise<void>((resolve, rejects) => {
          queueEvents.on('failed', async ({ jobId, failedReason, prev }) => {
            try {
              if (jobId === job.id) {
                expect(prev).toBe('active');
                expect(failedReason).toBe(
                  `Cannot complete job ${jobId} because it has at least one failed child. moveToWaitingChildren`,
                );
                const activeCount = await queue.getActiveCount();
                expect(activeCount).toBe(0);
                const childrenCounts = await job.getDependenciesCount();
                expect(childrenCounts).toEqual({
                  processed: 0,
                  unprocessed: 0,
                  ignored: 0,
                  failed: 1,
                });
                resolve();
              }
            } catch (error) {
              rejects(error);
            }
          });
        });

        const workerFailedEvent = new Promise<void>((resolve, rejects) => {
          worker.once('failed', async job => {
            try {
              expect(job!.failedReason).toBe(
                `Cannot complete job ${job!.id} because it has at least one failed child. moveToWaitingChildren`,
              );
              resolve();
            } catch (error) {
              rejects(error);
            }
          });
        });

        await workerFailedEvent;
        await failed;

        await flow.close();
        await worker.close();
        await grandchildrenWorker.close();
        await childrenWorker.close();
        await queueEvents.close();
      });

      describe('when parent has another parent', () => {
        it('should fail parent and grandparent when trying to move it to waiting children', async () => {
          const childrenQueueName = `children-queue-${randomUUID()}`;
          const grandchildrenQueueName = `grandchildren-queue-${randomUUID()}`;

          enum Step {
            Initial,
            Second,
            Finish,
          }

          const flow = new FlowProducer({ connection, prefix });

          const grandchildrenWorker = new Worker(
            grandchildrenQueueName,
            async () => {
              throw new Error('fail');
            },
            { connection, prefix },
          );

          const childrenWorker = new Worker(
            childrenQueueName,
            async (job: Job, token?: string) => {
              let step = job.data.step;
              while (step !== Step.Finish) {
                switch (step) {
                  case Step.Initial: {
                    await flow.add({
                      name: 'grandchild-job',
                      data: { idx: 0, foo: 'bar' },
                      queueName: grandchildrenQueueName,
                      opts: {
                        parent: {
                          id: job.id!,
                          queue: job.queueQualifiedName,
                        },
                        failParentOnFailure: true,
                      },
                    });
                    await job.updateData({
                      step: Step.Second,
                    });
                    step = Step.Second;
                    break;
                  }
                  case Step.Second: {
                    await delay(1000);
                    const shouldWait = await job.moveToWaitingChildren(token!);
                    if (!shouldWait) {
                      await job.updateData({
                        step: Step.Finish,
                      });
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
            {
              connection,
              prefix,
            },
          );

          const worker = new Worker(
            queueName,
            async (job: Job, token?: string) => {
              let step = job.data.step;
              while (step !== Step.Finish) {
                switch (step) {
                  case Step.Initial: {
                    await flow.add({
                      name: 'child-job',
                      queueName: childrenQueueName,
                      data: {},
                      opts: {
                        parent: {
                          id: job.id!,
                          queue: job.queueQualifiedName,
                        },
                        failParentOnFailure: true,
                      },
                    });
                    await job.updateData({
                      step: Step.Second,
                    });
                    step = Step.Second;
                    break;
                  }
                  case Step.Second: {
                    await delay(1000);
                    const shouldWait = await job.moveToWaitingChildren(token!);
                    if (!shouldWait) {
                      await job.updateData({
                        step: Step.Finish,
                      });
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
          const queueEvents = new QueueEvents(queueName, {
            connection,
            prefix,
          });
          await queueEvents.waitUntilReady();
          await grandchildrenWorker.waitUntilReady();
          await childrenWorker.waitUntilReady();
          await worker.waitUntilReady();

          const job = await queue.add(
            'test',
            { step: Step.Initial },
            {
              attempts: 3,
              backoff: 1000,
            },
          );

          const failed = new Promise<void>(resolve => {
            queueEvents.on('failed', async ({ jobId, failedReason, prev }) => {
              if (jobId === job.id) {
                expect(prev).toBe('active');
                expect(failedReason).toBe(
                  `Cannot complete job ${jobId} because it has at least one failed child. moveToWaitingChildren`,
                );
                const childrenCounts = await job.getDependenciesCount();
                expect(childrenCounts).toEqual({
                  processed: 0,
                  unprocessed: 0,
                  ignored: 0,
                  failed: 1,
                });
                resolve();
              }
            });
          });

          const workerFailedEvent = new Promise<void>(resolve => {
            worker.once('failed', async job => {
              expect(job!.failedReason).toBe(
                `Cannot complete job ${job.id} because it has at least one failed child. moveToWaitingChildren`,
              );
              resolve();
            });
          });

          await workerFailedEvent;
          await failed;

          await flow.close();
          await worker.close();
          await grandchildrenWorker.close();
          await childrenWorker.close();
          await queueEvents.close();
        });
      });
    });

    describe('when parent failed before moving to waiting-children', () => {
      it('should fail parent with last error', async () => {
        const childrenQueueName = `children-queue-${randomUUID()}`;
        const grandchildrenQueueName = `grandchildren-queue-${randomUUID()}`;

        enum Step {
          Initial,
          Second,
          Third,
          Finish,
        }

        const flow = new FlowProducer({ connection, prefix });

        const grandchildrenWorker = new Worker(
          grandchildrenQueueName,
          async () => {
            throw new Error('fail');
          },
          { connection, prefix },
        );

        const worker = new Worker(
          queueName,
          async (job: Job, token?: string) => {
            let step = job.data.step;
            while (step !== Step.Finish) {
              switch (step) {
                case Step.Initial: {
                  await flow.add({
                    name: 'child-job',
                    queueName: childrenQueueName,
                    data: {},
                    children: [
                      {
                        name: 'grandchild-job',
                        data: { idx: 0, foo: 'bar' },
                        queueName: grandchildrenQueueName,
                        opts: {
                          failParentOnFailure: true,
                        },
                      },
                    ],
                    opts: {
                      parent: {
                        id: job.id!,
                        queue: job.queueQualifiedName,
                      },
                      failParentOnFailure: true,
                    },
                  });
                  await job.updateData({
                    step: Step.Second,
                  });
                  step = Step.Second;
                  break;
                }
                case Step.Second: {
                  await job.updateData({
                    step: Step.Third,
                  });
                  step = Step.Third;

                  throw new Error('fail');
                }
                case Step.Third: {
                  const shouldWait = await job.moveToWaitingChildren(token!);
                  if (!shouldWait) {
                    await job.updateData({
                      step: Step.Finish,
                    });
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
        const queueEvents = new QueueEvents(queueName, {
          connection,
          prefix,
        });
        await queueEvents.waitUntilReady();
        await grandchildrenWorker.waitUntilReady();
        await worker.waitUntilReady();

        const job = await queue.add('test', { step: Step.Initial });

        const failed = new Promise<void>(resolve => {
          queueEvents.on('failed', async ({ jobId, failedReason, prev }) => {
            if (jobId === job.id) {
              expect(prev).toBe('active');
              expect(failedReason).toBe('fail');
              resolve();
            }
          });
        });

        await failed;

        await flow.close();
        await worker.close();
        await grandchildrenWorker.close();
        await queueEvents.close();
        await cleanupQueue(childrenQueueName);
        await cleanupQueue(grandchildrenQueueName);
      });
    });
  });

  describe('when queue is rate limited and parents fail with deferred failures', () => {
    it('should not affect rate limit configuration', async () => {
      const childrenQueueName = `children-queue-${randomUUID()}`;

      const flow = new FlowProducer({ connection, prefix });

      const childrenQueue = new Queue(childrenQueueName, {
        connection,
        prefix,
      });

      const childrenWorker = new Worker(
        childrenQueueName,
        async () => {
          throw new Error('fail');
        },
        {
          connection,
          prefix,
        },
      );

      const worker = new Worker(
        queueName,
        async () => {
          throw new Error('fail');
        },
        { connection, limiter: { max: 1, duration: 10000 }, prefix },
      );

      const queueEvents = new QueueEvents(queueName, {
        connection,
        prefix,
      });
      await queueEvents.waitUntilReady();
      await childrenWorker.waitUntilReady();
      await worker.waitUntilReady();

      const startTime = Date.now();
      await flow.addBulk([
        {
          name: 'parent-job',
          data: { idx: 0, foo: 'bar' },
          queueName,
          children: [
            {
              name: 'child-job',
              data: { idx: 0, foo: 'bar' },
              queueName: childrenQueueName,
              opts: {
                failParentOnFailure: true,
              },
            },
          ],
          opts: { jobId: 'first' },
        },
        {
          name: 'parent-job',
          data: { idx: 1, foo: 'baz' },
          queueName,
          children: [
            {
              name: 'child-job',
              data: { idx: 1, foo: 'baz' },
              queueName: childrenQueueName,
              opts: {
                failParentOnFailure: true,
              },
            },
          ],
          opts: { jobId: 'second' },
        },
      ]);

      const failed = new Promise<void>((resolve, reject) => {
        queueEvents.on('failed', async ({ jobId, failedReason, prev }) => {
          if (jobId === 'second') {
            try {
              expect(prev).toBe('active');
              const ttl = await queue.getRateLimitTtl();
              expect(ttl).toBe(-2);
              expect(Date.now() - startTime).toBeLessThanOrEqual(5000);
              resolve();
            } catch (error) {
              reject(error);
            }
          }
        });
      });

      await failed;

      await flow.close();
      await worker.close();
      await childrenWorker.close();
      await childrenQueue.close();
      await queueEvents.close();
      await cleanupQueue(childrenQueueName);
    });
  });

  describe('when moving jobs from wait to active continuing', async () => {
    it('begins with attemptsMade as 1', async () => {
      let parentProcessor,
        counter = 0;

      const processingParent = new Promise<void>(resolve => [
        (parentProcessor = async (job: Job) => {
          switch (job.name) {
            case 'task3': {
              if (job.attemptsMade + 1 != job.opts.attempts) {
                throw {};
              }
              counter++;
              if (counter === 3) {
                resolve();
              }
              break;
            }
            case 'task2': {
              if (job.attemptsMade + 1 != job.opts.attempts) {
                throw {};
              }
              counter++;
              break;
            }
          }
        }),
      ]);

      const parentWorker = new Worker(queueName, parentProcessor, {
        connection,
        prefix,
      });
      const delayTime = 1000;
      await parentWorker.waitUntilReady();

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'task3',
        data: { status: 'plan' },
        opts: { attempts: 1, backoff: { type: 'fixed', delay: delayTime } },
        queueName,
        children: [
          {
            name: 'task2',
            data: {},
            queueName,
            opts: { attempts: 1, backoff: { type: 'fixed', delay: delayTime } },
            children: [
              {
                name: 'task3',
                data: { status: 'proposal' },
                opts: {
                  attempts: 1,
                  backoff: { type: 'fixed', delay: delayTime },
                },
                queueName,
              },
            ],
          },
        ],
      });

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;
      const parentState = await job.getState();

      expect(parentState).toEqual('waiting-children');
      expect(children).toHaveLength(1);

      await processingParent;

      await parentWorker.close();

      await flow.close();

      const count = await queue.getJobCountByTypes('completed');

      expect(count).toEqual(3);
    });
  });

  describe('when defaultJobOptions is provided', async () => {
    it('processes children before the parent', async () => {
      const parentQueueName = `parent-queue-${randomUUID()}`;
      const parentQueue = new Queue(parentQueueName, { connection, prefix });
      const name = 'child-job';
      const values = [
        { bar: 'something' },
        { baz: 'something' },
        { qux: 'something' },
      ];

      let childrenProcessor,
        processedChildren = 0;
      const processingChildren = new Promise<void>(
        resolve =>
          (childrenProcessor = async (job: Job) => {
            processedChildren++;

            if (processedChildren == values.length) {
              resolve();
            }
            return values[job.data.idx];
          }),
      );

      const parentProcessor = async (job: Job) => {
        const { processed, nextProcessedCursor } = await job.getDependencies({
          processed: {},
        });
        expect(nextProcessedCursor).toBe(0);
        expect(Object.keys(processed!)).toHaveLength(3);

        const childrenValues = await job.getChildrenValues();

        for (let i = 0; i < values.length; i++) {
          const jobKey = queue.toKey(tree.children[i].job.id);
          expect(childrenValues[jobKey]).toEqual(values[i]);
        }
      };

      const parentWorker = new Worker(parentQueueName, parentProcessor, {
        connection,
        prefix,
      });
      const childrenWorker = new Worker(queueName, childrenProcessor, {
        connection,
        prefix,
      });
      await parentWorker.waitUntilReady();
      await childrenWorker.waitUntilReady();

      const completed = new Promise<void>((resolve, reject) => {
        parentWorker.on('completed', async (job: Job) => {
          try {
            expect(job.finishedOn).toBeTypeOf('number');
            const gotJob = await parentQueue.getJob(job.id);
            expect(gotJob).toBeUndefined();
            const counts = await parentQueue.getJobCounts('completed');
            expect(counts.completed).toBe(0);
            resolve();
          } catch (error) {
            reject(error);
          }
        });
      });

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add(
        {
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            { name, data: { idx: 0, foo: 'bar' }, queueName },
            { name, data: { idx: 1, foo: 'baz' }, queueName },
            { name, data: { idx: 2, foo: 'qux' }, queueName },
          ],
        },
        {
          queuesOptions: {
            [parentQueueName]: {
              defaultJobOptions: {
                removeOnComplete: true,
              },
            },
          },
        },
      );

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;
      const parentState = await job.getState();

      expect(parentState).toEqual('waiting-children');
      expect(children).toHaveLength(3);

      expect(children[0].job.id).toBeTruthy();
      expect(children[0].job.data.foo).toEqual('bar');
      expect(children[0].job.parent).toEqual({
        id: job.id,
        queueKey: `${qualify(queue, parentQueueName)}`,
      });
      expect(children[1].job.id).toBeTruthy();
      expect(children[1].job.data.foo).toEqual('baz');
      expect(children[2].job.id).toBeTruthy();
      expect(children[2].job.data.foo).toEqual('qux');

      await processingChildren;
      await childrenWorker.close();

      await completed;
      await parentWorker.close();
      await parentQueue.close();

      await flow.close();

      await cleanupQueue(parentQueueName);
    });
  });

  describe('when priority is provided', async () => {
    it('processes children before the parent respecting priority option', async () => {
      const parentQueueName = `parent-queue-${randomUUID()}`;
      const grandchildrenQueueName = `grandchildren-queue-${randomUUID()}`;
      const parentQueue = new Queue(parentQueueName, { connection, prefix });
      const parentName = 'parent-job';
      const grandchildrenName = 'grandchildren-job';
      const name = 'child-job';
      const values = [
        { bar: 'something' },
        { baz: 'something' },
        { qux: 'something' },
      ];

      let childrenProcessor,
        grandChildrenProcessor,
        processedChildren = 0,
        processedGrandChildren = 0;
      const processingChildren = new Promise<void>(
        resolve =>
          (childrenProcessor = async (job: Job) => {
            if (job.data.idx !== undefined) {
              expect(job.data.idx).toBe(processedChildren);
              processedChildren++;

              if (processedChildren == values.length) {
                resolve();
              }
              return values[job.data.idx];
            }

            if (job.name === 'test') {
              await delay(500);
            }
          }),
      );

      const processingGrandChildren = new Promise<void>(
        resolve =>
          (grandChildrenProcessor = async () => {
            processedGrandChildren++;
            await delay(50);

            if (processedGrandChildren == 3) {
              resolve();
            }
          }),
      );

      const parentProcessor = async (job: Job) => {
        const { processed, nextProcessedCursor } = await job.getDependencies({
          processed: {},
        });
        expect(nextProcessedCursor).toBe(0);
        expect(Object.keys(processed)).toHaveLength(3);

        const childrenValues = await job.getChildrenValues();
        expect(Object.keys(childrenValues).length).toBe(3);
      };

      const parentWorker = new Worker(parentQueueName, parentProcessor, {
        connection,
        prefix,
      });
      const childrenWorker = new Worker(queueName, childrenProcessor, {
        connection,
        prefix,
        autorun: false,
      });
      const grandchildrenWorker = new Worker(
        grandchildrenQueueName,
        grandChildrenProcessor,
        {
          connection,
          prefix,
        },
      );
      await parentWorker.waitUntilReady();
      await childrenWorker.waitUntilReady();
      await grandchildrenWorker.waitUntilReady();

      const completed = new Promise<void>((resolve, reject) => {
        parentWorker.on('completed', async (job: Job) => {
          try {
            expect(job.finishedOn).toBeTypeOf('number');
            const gotJob = await parentQueue.getJob(job.id!);
            expect(gotJob).toBeUndefined();
            const counts = await parentQueue.getJobCounts('completed');
            expect(counts.completed).toBe(0);
            resolve();
          } catch (error) {
            reject(error);
          }
        });
      });

      await queue.add('test', {});
      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add(
        {
          name: parentName,
          queueName: parentQueueName,
          data: {},
          children: [
            {
              name,
              data: { idx: 1, foo: 'baz' },
              queueName,
              children: [
                {
                  name: grandchildrenName,
                  data: {},
                  queueName: grandchildrenQueueName,
                },
              ],
              opts: { priority: 2 },
            },
            {
              name,
              data: { idx: 2, foo: 'qux' },
              queueName,
              children: [
                {
                  name: grandchildrenName,
                  data: {},
                  queueName: grandchildrenQueueName,
                },
              ],
              opts: { priority: 3 },
            },
            {
              name,
              data: { idx: 0, foo: 'bar' },
              queueName,
              children: [
                {
                  name: grandchildrenName,
                  data: {},
                  queueName: grandchildrenQueueName,
                },
              ],
              opts: { priority: 1 },
            },
          ],
        },
        {
          queuesOptions: {
            [parentQueueName]: {
              defaultJobOptions: {
                removeOnComplete: true,
              },
            },
          },
        },
      );

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;
      const parentState = await job.getState();

      expect(parentState).toEqual('waiting-children');
      expect(children).toHaveLength(3);

      expect(children[0].job.id).toBeTruthy();
      expect(children[0].job.data.foo).toEqual('baz');
      expect(children[0].job.parent).toEqual({
        id: job.id,
        queueKey: `${qualify(queue, parentQueueName)}`,
      });
      expect(children[1].job.id).toBeTruthy();
      expect(children[1].job.data.foo).toEqual('qux');
      expect(children[2].job.id).toBeTruthy();
      expect(children[2].job.data.foo).toEqual('bar');

      await processingGrandChildren;

      childrenWorker.run();

      await processingChildren;
      await childrenWorker.close();

      await completed;
      await parentWorker.close();
      await grandchildrenWorker.close();
      await parentQueue.close();

      await flow.close();

      await cleanupQueue(parentQueueName);
      await cleanupQueue(grandchildrenQueueName);
    }); // TODO: Add { timeout: 8000 } to the it() options
  });

  describe('when backoff strategy is provided', async () => {
    it('retries a job after a delay if a fixed backoff is given', async () => {
      const name = 'child-job';
      const values = [{ bar: 'something' }];

      const parentQueueName = `parent-queue-${randomUUID()}`;

      let childrenProcessor,
        parentProcessor,
        processedChildren = 0;
      const processingChildren = new Promise<void>(
        resolve =>
          (childrenProcessor = async (job: Job) => {
            if (job.attemptsMade < 1) {
              throw new Error('Not yet!');
            }
            processedChildren++;

            if (processedChildren == values.length) {
              resolve();
            }
            return values[job.data.idx];
          }),
      );

      const processingParent = new Promise<void>((resolve, reject) => [
        (parentProcessor = async () => {
          try {
            resolve();
          } catch (err) {
            console.error(err);
            reject(err);
          }
        }),
      ]);

      const parentWorker = new Worker(parentQueueName, parentProcessor, {
        connection,
        prefix,
      });
      const childrenWorker = new Worker(queueName, childrenProcessor, {
        connection,
        prefix,
        settings: {
          backoffStrategy: (attemptsMade: number) => {
            return attemptsMade * 500;
          },
        },
      });
      await parentWorker.waitUntilReady();
      await childrenWorker.waitUntilReady();

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [
          {
            name,
            data: { idx: 0, foo: 'bar' },
            queueName,
            opts: {
              attempts: 3,
              backoff: {
                type: 'custom',
              },
            },
          },
        ],
      });

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;
      const parentState = await job.getState();

      expect(parentState).toEqual('waiting-children');
      expect(children).toHaveLength(1);

      expect(children[0].job.id).toBeTruthy();
      expect(children[0].job.data.foo).toEqual('bar');

      await processingChildren;
      await childrenWorker.close();

      await processingParent;
      await parentWorker.close();

      await flow.close();

      await cleanupQueue(parentQueueName);
    });
  });

  describe('when continually adding jobs', async () => {
    it('adds jobs that do not exists', async () => {
      const worker = new Worker(queueName, async () => {}, {
        autorun: false,
        connection,
        prefix,
      });

      const completing1 = new Promise<void>(resolve => {
        worker.on('completed', (job: Job) => {
          if (job.id === 'wed') {
            resolve();
          }
        });
      });

      const flow = new FlowProducer({ connection, prefix });
      await flow.add({
        queueName,
        name: 'tue',
        opts: {
          jobId: 'tue',
        },
        children: [
          {
            name: 'mon',
            queueName,
            opts: {
              jobId: 'mon',
            },
          },
        ],
      });

      await flow.add({
        queueName,
        name: 'wed',
        opts: {
          jobId: 'wed',
        },
        children: [
          {
            name: 'tue',
            queueName,
            opts: {
              jobId: 'tue',
            },
          },
        ],
      });

      worker.run();

      await completing1;

      const completing2 = new Promise<void>(resolve => {
        worker.on('completed', (job: Job) => {
          if (job.id === 'thu') {
            resolve();
          }
        });
      });

      const tree = await flow.add({
        queueName,
        name: 'thu',
        opts: {
          jobId: 'thu',
        },
        children: [
          {
            name: 'wed',
            queueName,
            opts: {
              jobId: 'wed',
            },
          },
        ],
      });

      await completing2;

      const state = await tree.job.getState();

      expect(state).toBe('completed');

      await worker.close();
      await flow.close();
    });

    it('processes parent jobs added while a child job is active', async () => {
      // TODO: Move timeout to test options: { timeout: 10_000 }

      const worker = new Worker(
        queueName,
        async () => {
          await new Promise(s => {
            setTimeout(s, 1_000);
          });
        },
        {
          connection,
          prefix,
        },
      );

      const completing = new Promise<void>(resolve => {
        worker.on('completed', (job: Job) => {
          if (job.id === 'tue') {
            resolve();
          }
        });
      });

      const flow = new FlowProducer({ connection, prefix });
      await flow.add({
        queueName,
        name: 'mon',
        opts: {
          jobId: 'mon',
        },
        children: [],
      });

      await new Promise(s => {
        setTimeout(s, 500);
      });

      const tree = await flow.add({
        queueName,
        name: 'tue',
        opts: {
          jobId: 'tue',
        },
        children: [
          {
            name: 'mon',
            queueName,
            opts: {
              jobId: 'mon',
            },
          },
        ],
      });

      await completing;

      const state = await tree.job.getState();

      expect(state).toBe('completed');

      await worker.close();
      await flow.close();
    });

    describe('when job already have a parent', async () => {
      it('throws an error', async () => {
        const flow = new FlowProducer({ connection, prefix });
        await flow.add({
          queueName,
          name: 'tue',
          opts: {
            jobId: 'tue',
          },
          children: [
            {
              name: 'mon',
              queueName,
              opts: {
                jobId: 'mon',
              },
            },
          ],
        });

        await queue.add(
          'wed',
          {},
          {
            jobId: 'wed',
          },
        );

        await expect(
          queue.add(
            'mon',
            {},
            {
              jobId: 'mon',
              parent: {
                id: 'wed',
                queue: `${qualify(queue, queueName)}`,
              },
            },
          ),
        ).rejects.toThrow(
          `The parent job ${qualify(queue, queueName)}:wed cannot be replaced. addJob`,
        );

        await flow.close();
      });
    });

    describe('when child already existed and it is re-added with same parentId', async () => {
      it('moves parent to wait if child is already completed', async () => {
        const worker = new Worker(
          queueName,
          async () => {
            await new Promise(s => {
              setTimeout(s, 250);
            });
          },
          {
            connection,
            prefix,
          },
        );

        const completing = new Promise<void>(resolve => {
          worker.on('completed', (job: Job) => {
            if (job.id === 'tue') {
              resolve();
            }
          });
        });

        const flow = new FlowProducer({ connection, prefix });

        await flow.add({
          queueName,
          name: 'tue',
          opts: {
            jobId: 'tue',
            removeOnComplete: true,
          },
          children: [
            {
              name: 'mon',
              queueName,
              opts: {
                jobId: 'mon',
              },
            },
          ],
        });

        await completing;

        const tree = await flow.add({
          queueName,
          name: 'tue',
          opts: {
            jobId: 'tue',
          },
          children: [
            {
              name: 'mon',
              queueName,
              opts: {
                jobId: 'mon',
              },
            },
          ],
        });

        await delay(1000);
        const state = await tree.job.getState();

        expect(state).toBe('completed');

        await worker.close();
        await flow.close();
      });

      describe('when there are other children pending to be added', async () => {
        it('keeps parent in waiting-children until the new children complete', async () => {
          const worker = new Worker(queueName, async () => {}, {
            connection,
            prefix,
          });
          const completing = new Promise<void>(resolve => {
            worker.on('completed', (job: Job) => {
              if (job.id === 'mon') {
                resolve();
              }
            });
          });

          await queue.add('mon', {}, { jobId: 'mon' });
          await completing;
          await worker.close();

          const flow = new FlowProducer({ connection, prefix });
          const tree = await flow.add({
            queueName,
            name: 'tue',
            opts: { jobId: 'tue' },
            children: [
              // Already exists and is completed: it must not release the
              // parent, as the sibling below has not been added yet.
              { name: 'mon', queueName, opts: { jobId: 'mon' } },
              { name: 'wed', queueName, opts: { jobId: 'wed' } },
            ],
          });

          expect(await tree.job.getState()).toBe('waiting-children');
          expect(await queue.getJob('wed').then(job => job.getState())).toBe(
            'waiting',
          );

          const worker2 = new Worker(queueName, async () => {}, {
            connection,
            prefix,
          });
          const completingParent = new Promise<void>(resolve => {
            worker2.on('completed', (job: Job) => {
              if (job.id === 'tue') {
                resolve();
              }
            });
          });

          await completingParent;

          await worker2.close();
          await flow.close();
        });
      });
    });
  });

  describe('when custom prefix is set in flow producer', async () => {
    it('uses default prefix to add jobs', async () => {
      const customPrefix = '{bull}:custom';
      const childrenQueue = new Queue(queueName, {
        prefix: customPrefix,
        connection,
      });

      const name = 'child-job';
      const values = [{ bar: 'something' }];

      const parentQueueName = `parent-queue-${randomUUID()}`;

      let childrenProcessor,
        parentProcessor,
        processedChildren = 0;
      const processingChildren = new Promise<void>(
        resolve =>
          (childrenProcessor = async (job: Job) => {
            processedChildren++;
            await delay(10);

            if (processedChildren == values.length) {
              resolve();
            }
            return values[job.data.idx];
          }),
      );

      const processingParent = new Promise<void>((resolve, reject) => [
        (parentProcessor = async (job: Job) => {
          try {
            const { processed, nextProcessedCursor } =
              await job.getDependencies({
                processed: {},
              });
            expect(nextProcessedCursor).toBe(0);
            expect(Object.keys(processed!)).toHaveLength(1);

            const childrenValues = await job.getChildrenValues();

            for (let i = 0; i < values.length; i++) {
              const jobKey = childrenQueue.toKey(tree.children[i].job.id);
              expect(childrenValues[jobKey]).toEqual(values[i]);
            }
            resolve();
          } catch (err) {
            console.error(err);
            reject(err);
          }
        }),
      ]);

      const parentWorker = new Worker(parentQueueName, parentProcessor, {
        connection,
        prefix: customPrefix,
      });
      const childrenWorker = new Worker(queueName, childrenProcessor, {
        connection,
        prefix: customPrefix,
      });
      await parentWorker.waitUntilReady();
      await childrenWorker.waitUntilReady();

      const flow = new FlowProducer({ prefix: customPrefix, connection });
      const tree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [{ name, data: { idx: 0, foo: 'bar' }, queueName }],
      });

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;
      const parentState = await job.getState();

      expect(parentState).toEqual('waiting-children');
      expect(children).toHaveLength(1);

      expect(children[0].job.id).toBeTruthy();
      expect(children[0].job.data.foo).toEqual('bar');

      await processingChildren;
      await childrenWorker.close();

      await processingParent;
      await parentWorker.close();

      await flow.close();
      await childrenQueue.close();
      await cleanupQueue(parentQueueName, customPrefix);
      await cleanupQueue(queueName, customPrefix);
    });
  });

  describe('when priority option is provided', async () => {
    it('should process children before the parent prioritizing jobs per queueName', async () => {
      const name = 'child-job';
      const values = [
        { bar: 'something' },
        { baz: 'something' },
        { qux: 'something' },
      ];

      const parentQueueName = `parent-queue-${randomUUID()}`;
      const grandChildrenQueueName = `grand-children-queue-${randomUUID()}`;

      let grandChildrenProcessor,
        childrenProcessor,
        parentProcessor,
        processedGrandChildren = 0,
        processedChildren = 0;
      const processingChildren = new Promise<void>(resolve => {
        childrenProcessor = async (job: Job) => {
          processedChildren++;
          await delay(25);
          expect(processedChildren).toBe(job.data.order);

          if (processedChildren === 3) {
            resolve();
          }
          return values[job.data.order - 1];
        };
      });

      const processingGrandchildren = new Promise<void>(resolve => {
        grandChildrenProcessor = async (job: Job) => {
          processedGrandChildren++;
          await delay(25);
          expect(processedGrandChildren).toBe(job.data.order);

          if (processedGrandChildren === 3) {
            resolve();
          }
          return values[job.data.order - 1];
        };
      });

      const processingParent = new Promise<void>((resolve, reject) => [
        (parentProcessor = async (job: Job) => {
          try {
            const { processed, nextProcessedCursor } =
              await job.getDependencies({
                processed: {},
              });
            expect(nextProcessedCursor).toBe(0);
            expect(Object.keys(processed!)).toHaveLength(3);

            const childrenValues = await job.getChildrenValues();

            for (let i = 0; i < values.length; i++) {
              const jobKey = queue.toKey(tree.children[i].job.id);
              expect(childrenValues[jobKey]).toEqual(values[i]);
            }
            resolve();
          } catch (err) {
            console.error(err);
            reject(err);
          }
        }),
      ]);

      const parentWorker = new Worker(parentQueueName, parentProcessor, {
        connection,
        prefix,
      });
      const childrenWorker = new Worker(queueName, childrenProcessor, {
        autorun: false,
        connection,
        prefix,
      });
      const grandChildrenWorker = new Worker(
        grandChildrenQueueName,
        grandChildrenProcessor,
        { autorun: false, connection, prefix },
      );

      await parentWorker.waitUntilReady();
      await childrenWorker.waitUntilReady();
      await grandChildrenWorker.waitUntilReady();

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [
          {
            name,
            data: { order: 1, foo: 'bar' },
            queueName,
            opts: { priority: 1 },
          },
          {
            name,
            data: { order: 2, foo: 'baz' },
            queueName,
            opts: { priority: 2 },
          },
          {
            name,
            data: { order: 3, foo: 'qux' },
            queueName,
            opts: { priority: 3 },
            children: [
              {
                name,
                data: { order: 1, foo: 'bar' },
                queueName: grandChildrenQueueName,
                opts: { priority: 1 },
              },
              {
                name,
                data: { order: 2, foo: 'baz' },
                queueName: grandChildrenQueueName,
                opts: { priority: 2 },
              },
              {
                name,
                data: { order: 3, foo: 'qux' },
                queueName: grandChildrenQueueName,
                opts: { priority: 3 },
              },
            ],
          },
        ],
      });

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;
      const parentState = await job.getState();

      expect(parentState).toEqual('waiting-children');
      expect(children).toHaveLength(3);

      grandChildrenWorker.run();

      await processingGrandchildren;

      childrenWorker.run();

      await processingChildren;
      await processingParent;

      await grandChildrenWorker.close();
      await childrenWorker.close();
      await parentWorker.close();

      await flow.close();

      await cleanupQueue(parentQueueName);
      await cleanupQueue(grandChildrenQueueName);
    }); // TODO: Add { timeout: 8000 } to the it() options
  });

  describe('when failParentOnFailure option is provided', async () => {
    describe('when parent is in waiting-children state', async () => {
      it('should move parent to failed when child is moved to failed', async () => {
        const name = 'child-job';

        const parentQueueName = `parent-queue-${randomUUID()}`;
        const grandChildrenQueueName = `grand-children-queue-${randomUUID()}`;

        const parentQueue = new Queue(parentQueueName, {
          connection,
          prefix,
        });
        const grandChildrenQueue = new Queue(grandChildrenQueueName, {
          connection,
          prefix,
        });
        const queueEvents = new QueueEvents(parentQueueName, {
          connection,
          prefix,
        });
        await queueEvents.waitUntilReady();

        let grandChildrenProcessor,
          processedGrandChildren = 0;
        const processingChildren = new Promise<void>(resolve => {
          grandChildrenProcessor = async () => {
            processedGrandChildren++;

            if (processedGrandChildren === 2) {
              return resolve();
            }

            await delay(200);

            throw new Error('failed');
          };
        });

        const grandChildrenWorker = new Worker(
          grandChildrenQueueName,
          grandChildrenProcessor,
          { connection, prefix },
        );
        const childrenWorker = new Worker(queueName, async () => {}, {
          connection,
          prefix,
        });
        const parentWorker = new Worker(parentQueueName, async () => {}, {
          connection,
          prefix,
        });

        await grandChildrenWorker.waitUntilReady();
        await childrenWorker.waitUntilReady();
        await parentWorker.waitUntilReady();

        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            {
              name,
              data: { foo: 'bar' },
              queueName,
            },
            {
              name,
              data: { foo: 'qux' },
              queueName,
              opts: { failParentOnFailure: true },
              children: [
                {
                  name,
                  data: { foo: 'bar' },
                  queueName: grandChildrenQueueName,
                  opts: { failParentOnFailure: true },
                },
                {
                  name,
                  data: { foo: 'baz' },
                  queueName: grandChildrenQueueName,
                },
              ],
            },
          ],
        });

        const failed = new Promise<void>(resolve => {
          queueEvents.on('failed', async ({ jobId, failedReason, prev }) => {
            if (jobId === tree.job.id) {
              expect(prev).toBe('active');
              expect(failedReason).toBe(
                `child ${qualify(queue, queueName)}:${tree.children[1].job.id} failed`,
              );
              resolve();
            }
          });
        });

        expect(tree).toHaveProperty('job');
        expect(tree).toHaveProperty('children');

        const { children, job } = tree;
        const parentState = await job.getState();

        expect(parentState).toEqual('waiting-children');

        await processingChildren;
        await failed;

        const { failed: failedCount } = await job.getDependenciesCount({
          failed: true,
        });

        expect(failedCount).toBe(1);

        const flowTree = await flow.getFlow({
          id: job.id!,
          queueName: parentQueueName,
        });
        expect(flowTree.children?.length).toBe(2);

        const { children: grandChildren } = children[1];
        const updatedGrandchildJob = await grandChildrenQueue.getJob(
          grandChildren[0].job.id,
        );
        const grandChildState = await updatedGrandchildJob.getState();

        expect(grandChildState).toEqual('failed');
        expect(updatedGrandchildJob.failedReason).toEqual('failed');

        const updatedParentJob = await queue.getJob(children[1].job.id);
        const updatedParentState = await updatedParentJob.getState();

        expect(updatedParentState).toEqual('failed');
        expect(updatedParentJob.failedReason).toEqual(
          `child ${qualify(queue, grandChildrenQueueName)}:${updatedGrandchildJob.id} failed`,
        );

        const updatedGrandparentJob = await parentQueue.getJob(job.id);
        const updatedGrandparentState = await updatedGrandparentJob.getState();

        expect(updatedGrandparentState).toEqual('failed');
        expect(updatedGrandparentJob.failedReason).toEqual(
          `child ${qualify(queue, queueName)}:${updatedParentJob.id} failed`,
        );

        await parentQueue.close();
        await grandChildrenQueue.close();
        await grandChildrenWorker.close();
        await childrenWorker.close();
        await parentWorker.close();
        await flow.close();
        await queueEvents.close();

        await cleanupQueue(parentQueueName);
        await cleanupQueue(grandChildrenQueueName);
      });
    });

    describe('when parent is in delayed state', async () => {
      it('should move parent to failed when child is moved to failed', async () => {
        const childrenQueueName = `children-queue-${randomUUID()}`;
        const grandchildrenQueueName = `grandchildren-queue-${randomUUID()}`;

        enum Step {
          Initial,
          Second,
          Third,
          Finish,
        }

        const flow = new FlowProducer({ connection, prefix });

        const grandchildrenWorker = new Worker(
          grandchildrenQueueName,
          async () => {
            await delay(500);
            throw new Error('failed');
          },
          { connection, prefix },
        );
        const childrenWorker = new Worker(childrenQueueName, async () => {}, {
          connection,
          prefix,
        });

        const queueEvents = new QueueEvents(queueName, {
          connection,
          prefix,
        });
        await queueEvents.waitUntilReady();

        let childId;
        const worker = new Worker(
          queueName,
          async (job: Job, token?: string) => {
            let step = job.data.step;
            while (step !== Step.Finish) {
              switch (step) {
                case Step.Initial: {
                  const { job: child } = await flow.add({
                    name: 'child-job',
                    queueName: childrenQueueName,
                    data: {},
                    children: [
                      {
                        name: 'grandchild-job',
                        data: { idx: 0, foo: 'bar' },
                        queueName: grandchildrenQueueName,
                        opts: {
                          failParentOnFailure: true,
                        },
                      },
                    ],
                    opts: {
                      failParentOnFailure: true,
                      parent: {
                        id: job.id!,
                        queue: job.queueQualifiedName,
                      },
                    },
                  });
                  childId = child.id;
                  await job.updateData({
                    step: Step.Second,
                  });
                  step = Step.Second;
                  break;
                }
                case Step.Second: {
                  await job.moveToDelayed(Date.now() + 5000, job.token);
                  await job.updateData({
                    step: Step.Third,
                  });
                  step = Step.Third;
                  throw new DelayedError();
                }
                case Step.Third: {
                  const shouldWait = await job.moveToWaitingChildren(token!);
                  if (!shouldWait) {
                    await job.updateData({
                      step: Step.Finish,
                    });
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
        await grandchildrenWorker.waitUntilReady();
        await childrenWorker.waitUntilReady();
        await worker.waitUntilReady();

        const failed = new Promise<void>((resolve, reject) => {
          queueEvents.on('failed', async ({ jobId, failedReason, prev }) => {
            try {
              expect(jobId).toBe(job.id);
              expect(prev).toBe('active');
              expect(failedReason).toBe(
                `child ${qualify(queue, childrenQueueName)}:${childId} failed`,
              );
              resolve();
            } catch (error) {
              reject(error);
            }
          });
        });

        const job = await queue.add(
          'test',
          { step: Step.Initial },
          {
            attempts: 3,
            backoff: 1000,
          },
        );

        await failed;
        await flow.close();
        await worker.close();
        await childrenWorker.close();
        await grandchildrenWorker.close();
        await queueEvents.close();
        await cleanupQueue(childrenQueueName);
        await cleanupQueue(grandchildrenQueueName);
      });
    });

    describe('when parent is in prioritized state', async () => {
      it('should move parent to failed when child is moved to failed', async () => {
        const childrenQueueName = `children-queue-${randomUUID()}`;
        const grandchildrenQueueName = `grandchildren-queue-${randomUUID()}`;

        enum Step {
          Initial,
          Second,
          Third,
          Finish,
        }

        const flow = new FlowProducer({ connection, prefix });

        const grandchildrenWorker = new Worker(
          grandchildrenQueueName,
          async () => {
            await delay(500);
            throw new Error('failed');
          },
          { connection, prefix },
        );
        const childrenWorker = new Worker(childrenQueueName, async () => {}, {
          connection,
          prefix,
        });

        const queueEvents = new QueueEvents(queueName, {
          connection,
          prefix,
        });
        await queueEvents.waitUntilReady();

        let childId;
        const worker = new Worker(
          queueName,
          async (job: Job, token?: string) => {
            let step = job.data.step;
            while (step !== Step.Finish) {
              switch (step) {
                case Step.Initial: {
                  const { job: child } = await flow.add({
                    name: 'child-job',
                    queueName: childrenQueueName,
                    data: {},
                    children: [
                      {
                        name: 'grandchild-job',
                        data: { idx: 0, foo: 'bar' },
                        queueName: grandchildrenQueueName,
                        opts: {
                          failParentOnFailure: true,
                        },
                      },
                    ],
                    opts: {
                      failParentOnFailure: true,
                      parent: {
                        id: job.id!,
                        queue: job.queueQualifiedName,
                      },
                    },
                  });
                  childId = child.id;
                  await job.updateData({
                    step: Step.Second,
                  });
                  step = Step.Second;
                  break;
                }
                case Step.Second: {
                  await queue.rateLimit(2000);
                  await job.updateData({
                    step: Step.Third,
                  });
                  step = Step.Third;
                  throw new RateLimitError();
                }
                case Step.Third: {
                  const shouldWait = await job.moveToWaitingChildren(token!);
                  if (!shouldWait) {
                    await job.updateData({
                      step: Step.Finish,
                    });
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
        await grandchildrenWorker.waitUntilReady();
        await childrenWorker.waitUntilReady();
        await worker.waitUntilReady();

        const failed = new Promise<void>((resolve, reject) => {
          queueEvents.on('failed', async ({ jobId, failedReason, prev }) => {
            try {
              expect(jobId).toBe(job.id);
              expect(prev).toBe('active');
              expect(failedReason).toBe(
                `child ${qualify(queue, childrenQueueName)}:${childId} failed`,
              );
              resolve();
            } catch (error) {
              reject(error);
            }
          });
        });

        const job = await queue.add(
          'test',
          { step: Step.Initial },
          {
            priority: 10,
          },
        );

        await failed;
        await flow.close();
        await worker.close();
        await childrenWorker.close();
        await grandchildrenWorker.close();
        await queueEvents.close();
        await cleanupQueue(childrenQueueName);
        await cleanupQueue(grandchildrenQueueName);
      });
    });

    describe('when removeOnFail option is provided', async () => {
      it('should remove parent when child is moved to failed', async () => {
        const name = 'child-job';

        const parentQueueName = `parent-queue-${randomUUID()}`;
        const grandChildrenQueueName = `grand-children-queue-${randomUUID()}`;

        const parentQueue = new Queue(parentQueueName, {
          connection,
          prefix,
        });
        const grandChildrenQueue = new Queue(grandChildrenQueueName, {
          connection,
          prefix,
        });
        const queueEvents = new QueueEvents(parentQueueName, {
          connection,
          prefix,
        });
        await queueEvents.waitUntilReady();

        let grandChildrenProcessor,
          processedGrandChildren = 0;
        const processingChildren = new Promise<void>(resolve => {
          grandChildrenProcessor = async () => {
            processedGrandChildren++;

            if (processedGrandChildren === 2) {
              return resolve();
            }

            await delay(200);

            throw new Error('failed');
          };
        });

        const grandChildrenWorker = new Worker(
          grandChildrenQueueName,
          grandChildrenProcessor,
          { connection, prefix },
        );
        const childrenWorker = new Worker(queueName, async () => {}, {
          connection,
          prefix,
        });
        const parentWorker = new Worker(parentQueueName, async () => {}, {
          connection,
          prefix,
        });

        await grandChildrenWorker.waitUntilReady();
        await childrenWorker.waitUntilReady();
        await parentWorker.waitUntilReady();

        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            {
              name,
              data: { foo: 'bar' },
              queueName,
            },
            {
              name,
              data: { foo: 'qux' },
              queueName,
              opts: { failParentOnFailure: true, removeOnFail: true },
              children: [
                {
                  name,
                  data: { foo: 'bar' },
                  queueName: grandChildrenQueueName,
                  opts: { failParentOnFailure: true },
                },
                {
                  name,
                  data: { foo: 'baz' },
                  queueName: grandChildrenQueueName,
                },
              ],
            },
          ],
        });

        const failing = new Promise<void>(resolve => {
          queueEvents.on('failed', async ({ jobId, failedReason, prev }) => {
            if (jobId === tree.job.id) {
              expect(prev).toBe('active');
              expect(failedReason).toBe(
                `child ${qualify(queue, queueName)}:${tree.children[1].job.id} failed`,
              );
              resolve();
            }
          });
        });

        expect(tree).toHaveProperty('job');
        expect(tree).toHaveProperty('children');

        const { children, job } = tree;
        const parentState = await job.getState();

        expect(parentState).toEqual('waiting-children');

        await processingChildren;
        await failing;

        const { failed } = await job.getDependenciesCount({ failed: true });

        expect(failed).toBe(1);

        const { children: grandChildren } = children[1];
        const updatedGrandchildJob = await grandChildrenQueue.getJob(
          grandChildren[0].job.id,
        );
        const grandChildState = await updatedGrandchildJob.getState();

        expect(grandChildState).toEqual('failed');
        expect(updatedGrandchildJob.failedReason).toEqual('failed');

        const updatedParentJob = await queue.getJob(children[1].job.id);
        expect(updatedParentJob).toBeUndefined();

        const updatedGrandparentJob = await parentQueue.getJob(job.id);
        const updatedGrandparentState = await updatedGrandparentJob.getState();

        expect(updatedGrandparentState).toEqual('failed');
        expect(updatedGrandparentJob.failedReason).toEqual(
          `child ${qualify(queue, queueName)}:${children[1].job.id} failed`,
        );

        await parentQueue.close();
        await grandChildrenQueue.close();
        await parentWorker.close();
        await childrenWorker.close();
        await grandChildrenWorker.close();
        await flow.close();
        await queueEvents.close();

        await cleanupQueue(parentQueueName);
        await cleanupQueue(grandChildrenQueueName);
      });
    });

    describe('when removeDependencyOnFailure is provided', async () => {
      it('moves parent to wait after children fail', async () => {
        const name = 'child-job';

        const parentQueueName = `parent-queue-${randomUUID()}`;
        const grandChildrenQueueName = `grand-children-queue-${randomUUID()}`;

        const parentQueue = new Queue(parentQueueName, {
          connection,
          prefix,
        });
        const grandChildrenQueue = new Queue(grandChildrenQueueName, {
          connection,
          prefix,
        });
        const queueEvents = new QueueEvents(queueName, { connection, prefix });
        await queueEvents.waitUntilReady();

        let grandChildrenProcessor,
          processedGrandChildren = 0;
        const processingChildren = new Promise<void>(resolve => {
          grandChildrenProcessor = async job => {
            processedGrandChildren++;

            if (processedGrandChildren === 2) {
              return resolve();
            }

            if (job.data.foo === 'bar') {
              throw new Error('failed');
            }
          };
        });

        const grandChildrenWorker = new Worker(
          grandChildrenQueueName,
          grandChildrenProcessor,
          { connection, prefix },
        );
        const childrenWorker = new Worker(queueName, async () => {}, {
          connection,
          prefix,
        });
        await grandChildrenWorker.waitUntilReady();
        await childrenWorker.waitUntilReady();

        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            {
              name,
              data: { foo: 'qux' },
              queueName,
              opts: { removeDependencyOnFailure: true },
              children: [
                {
                  name,
                  data: { foo: 'bar' },
                  queueName: grandChildrenQueueName,
                  opts: { failParentOnFailure: true },
                },
                {
                  name,
                  data: { foo: 'baz' },
                  queueName: grandChildrenQueueName,
                },
              ],
            },
          ],
        });

        const failed = new Promise<void>((resolve, reject) => {
          queueEvents.on('failed', async ({ jobId, failedReason, prev }) => {
            try {
              if (jobId === tree!.children![0].job.id) {
                expect(prev).toBe('active');
                expect(failedReason).toBe(
                  `child ${qualify(queue, grandChildrenQueueName)}:${
                    tree!.children![0].children![0].job.id
                  } failed`,
                );
                resolve();
              } else {
                reject(
                  new Error(
                    `wrong job (${jobId}) failed instead of ${
                      tree!.children![0].job.id
                    }`,
                  ),
                );
              }
            } catch (err) {
              reject(err);
            }
          });
        });

        expect(tree).toHaveProperty('job');
        expect(tree).toHaveProperty('children');

        const { children, job } = tree;
        const parentState = await job.getState();

        expect(parentState).toEqual('waiting-children');

        await processingChildren;
        await failed;

        const { children: grandChildren } = children[0];
        const updatedGrandchildJob = await grandChildrenQueue.getJob(
          grandChildren[0].job.id,
        );
        const grandChildState = await updatedGrandchildJob.getState();
        expect(grandChildState).toEqual('failed');
        expect(updatedGrandchildJob.failedReason).toEqual('failed');

        const updatedParentJob = await queue.getJob(children[0].job.id);
        const updatedParentState = await updatedParentJob.getState();

        expect(updatedParentState).toEqual('failed');
        expect(updatedParentJob.failedReason).toEqual(
          `child ${qualify(queue, grandChildrenQueueName)}:${updatedGrandchildJob.id} failed`,
        );

        const updatedGrandparentJob = await parentQueue.getJob(job.id);
        const updatedGrandparentState = await updatedGrandparentJob.getState();

        expect(updatedGrandparentState).toEqual('waiting');

        await parentQueue.close();
        await grandChildrenQueue.close();
        await grandChildrenWorker.close();
        await childrenWorker.close();
        await flow.close();
        await queueEvents.close();

        await cleanupQueue(parentQueueName);
        await cleanupQueue(grandChildrenQueueName);
      }); // TODO: Add { timeout: 8000 } to the it() options
    });

    describe('when ignoreDependencyOnFailure is provided', async () => {
      it('moves parent to wait after children fail', async () => {
        const name = 'child-job';

        const parentQueueName = `parent-queue-${randomUUID()}`;
        const grandChildrenQueueName = `grand-children-queue-${randomUUID()}`;

        const parentQueue = new Queue(parentQueueName, {
          connection,
          prefix,
        });
        const grandChildrenQueue = new Queue(grandChildrenQueueName, {
          connection,
          prefix,
        });
        const queueEvents = new QueueEvents(queueName, { connection, prefix });
        await queueEvents.waitUntilReady();

        let grandChildrenProcessor,
          processedGrandChildren = 0;
        const processingChildren = new Promise<void>(resolve => {
          grandChildrenProcessor = async job => {
            processedGrandChildren++;

            if (processedGrandChildren === 2) {
              return resolve();
            }

            if (job.data.foo === 'bar') {
              throw new Error('failed');
            }
          };
        });

        const grandChildrenWorker = new Worker(
          grandChildrenQueueName,
          grandChildrenProcessor,
          { connection, prefix },
        );
        const childrenWorker = new Worker(queueName, async () => {}, {
          connection,
          prefix,
        });

        await grandChildrenWorker.waitUntilReady();
        await childrenWorker.waitUntilReady();

        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            {
              name,
              data: { foo: 'qux' },
              queueName,
              opts: { ignoreDependencyOnFailure: true },
              children: [
                {
                  name,
                  data: { foo: 'bar' },
                  queueName: grandChildrenQueueName,
                  opts: { failParentOnFailure: true },
                },
                {
                  name,
                  data: { foo: 'baz' },
                  queueName: grandChildrenQueueName,
                },
              ],
            },
          ],
        });

        const failed = new Promise<void>((resolve, reject) => {
          queueEvents.on('failed', async ({ jobId, failedReason, prev }) => {
            try {
              if (jobId === tree!.children![0].job.id) {
                expect(prev).toBe('active');
                expect(failedReason).toBe(
                  `child ${qualify(queue, grandChildrenQueueName)}:${
                    tree!.children![0].children![0].job.id
                  } failed`,
                );
                resolve();
              } else {
                reject(
                  new Error(
                    `wrong job (${jobId}) failed instead of ${
                      tree!.children![0].job.id
                    }`,
                  ),
                );
              }
            } catch (err) {
              reject(err);
            }
          });
        });

        expect(tree).toHaveProperty('job');
        expect(tree).toHaveProperty('children');

        const { children, job } = tree;
        const parentState = await job.getState();

        expect(parentState).toEqual('waiting-children');

        await processingChildren;
        await failed;

        const { children: grandChildren } = children[0];
        const updatedGrandchildJob = await grandChildrenQueue.getJob(
          grandChildren[0].job.id,
        );
        const grandChildState = await updatedGrandchildJob.getState();
        expect(grandChildState).toEqual('failed');
        expect(updatedGrandchildJob.failedReason).toEqual('failed');

        const updatedParentJob = await queue.getJob(children[0].job.id);
        const updatedParentState = await updatedParentJob.getState();

        expect(updatedParentState).toEqual('failed');
        expect(updatedParentJob.failedReason).toEqual(
          `child ${qualify(queue, grandChildrenQueueName)}:${updatedGrandchildJob.id} failed`,
        );

        const values = await tree.job.getDependencies();
        expect(Object.keys(values.ignored!).length).toBe(1);

        const updatedGrandparentJob = await parentQueue.getJob(job.id);
        const updatedGrandparentState = await updatedGrandparentJob.getState();

        expect(updatedGrandparentState).toEqual('waiting');

        const ignoredChildrenValues =
          await updatedGrandparentJob.getIgnoredChildrenFailures();

        const failedReason = `child ${qualify(queue, grandChildrenQueueName)}:${updatedGrandchildJob.id} failed`;
        expect(ignoredChildrenValues).toEqual({
          [`${queue.qualifiedName}:${children[0].job.id}`]: failedReason,
        });

        await parentQueue.close();
        await grandChildrenQueue.close();
        await grandChildrenWorker.close();
        await childrenWorker.close();
        await flow.close();
        await queueEvents.close();

        await cleanupQueue(parentQueueName);
        await cleanupQueue(grandChildrenQueueName);
      }); // TODO: Add { timeout: 8000 } to the it() options
    });
  });

  describe('when continueParentOnFailure option is provided', async () => {
    it('should start processing parent after a child fails', async () => {
      const name = 'child-job';
      const parentQueueName = `parent-queue-${randomUUID()}`;

      const flow = new FlowProducer({ connection, prefix });
      const flowTree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [
          {
            name,
            data: { foo: 'bar' },
            queueName,
            opts: { continueParentOnFailure: true },
          },
        ],
      });

      const child = flowTree.children![0].job;

      let parentWorker;
      const processing = new Promise<void>((resolve, reject) => {
        parentWorker = new Worker(
          parentQueueName,
          async job => {
            try {
              const children = await job.getFailedChildrenValues();
              const childKey = `${child.queueQualifiedName}:${child.id}`;

              expect(children[childKey]).toBe('failed');

              const childrenCounts = await job.getDependenciesCount();
              expect(childrenCounts).toEqual({
                processed: 0,
                unprocessed: 0,
                ignored: 1,
                failed: 0,
              });
              resolve();
            } catch (err) {
              reject(err);
            }
          },
          {
            connection,
            prefix,
          },
        );
      });

      const childrenWorker = new Worker(
        queueName,
        async job => {
          throw new Error('failed');
        },
        {
          connection,
          prefix,
        },
      );

      await processing;

      await parentWorker.close();
      await childrenWorker.close();
      await flow.close();
      await cleanupQueue(parentQueueName);
    });

    it('should start processing parent after child fails even with more unprocessed children', async () => {
      const name = 'child-job';
      const parentQueueName = `parent-queue-${randomUUID()}`;

      const flow = new FlowProducer({ connection, prefix });
      const flowTree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [
          {
            name,
            data: { foo: 'baz' },
            queueName,
          },
          {
            name,
            data: { foo: 'baz' },
            queueName,
          },
          {
            name,
            data: { foo: 'bar' },
            queueName,
            opts: { continueParentOnFailure: true },
          },
          {
            name,
            data: { foo: 'baz' },
            queueName,
          },
          {
            name,
            data: { foo: 'baz' },
            queueName,
          },
        ],
      });

      const childToFail = flowTree.children![2].job;

      let parentWorker;
      const processing = new Promise<void>((resolve, reject) => {
        parentWorker = new Worker(
          parentQueueName,
          async job => {
            try {
              const failedChildren = await job.getFailedChildrenValues();
              const childKey = `${childToFail.queueQualifiedName}:${childToFail.id}`;
              expect(failedChildren[childKey]).toBe('failed');
              resolve();
            } catch (err) {
              reject(err);
            }
          },
          {
            connection,
            prefix,
          },
        );
      });

      let counter = 0;

      let childrenWorker;
      const waitingChildren = new Promise<void>(resolve => {
        childrenWorker = new Worker(
          queueName,
          async job => {
            counter++;
            if (job.id === childToFail.id) {
              throw new Error('failed');
            }
            if (counter === 5) {
              resolve();
            }
          },
          {
            connection,
            prefix,
          },
        );
      });

      await processing;
      await parentWorker.close();
      await waitingChildren;
      await childrenWorker.close();
      await flow.close();
      await cleanupQueue(parentQueueName);
    });

    it('should ignore parent if a child has already failed and another one fails afterwards', async () => {
      const name = 'child-job';
      const parentQueueName = `parent-queue-${randomUUID()}`;

      const flow = new FlowProducer({ connection, prefix });
      const flowTree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [
          {
            name,
            data: { foo: 'baz' },
            queueName,
          },
          {
            name,
            data: { foo: 'bar' },
            queueName,
            opts: { continueParentOnFailure: true },
          },
          {
            name,
            data: { foo: 'bar' },
            queueName,
            opts: { continueParentOnFailure: true },
          },
          {
            name,
            data: { foo: 'baz' },
            queueName,
          },
          {
            name,
            data: { foo: 'baz' },
            queueName,
          },
        ],
      });

      const childToFail = flowTree.children![1].job;

      let parentWorker;
      const processing = new Promise<void>((resolve, reject) => {
        parentWorker = new Worker(
          parentQueueName,
          async job => {
            try {
              const failedChildren = await job.getFailedChildrenValues();
              const childKey = `${childToFail.queueQualifiedName}:${childToFail.id}`;
              expect(failedChildren[childKey]).toBe('failed');
              resolve();
            } catch (err) {
              reject(err);
            }
          },
          {
            connection,
            prefix,
          },
        );
      });
      let counter = 0;
      let childrenWorker;
      const waitingChildren = new Promise<void>(resolve => {
        childrenWorker = new Worker(
          queueName,
          async job => {
            counter++;
            if (job.id === childToFail.id) {
              throw new Error('failed');
            }
            if (counter === 5) {
              resolve();
            }
          },
          {
            connection,
            prefix,
          },
        );
      });
      await processing;
      await parentWorker.close();
      await waitingChildren;
      await childrenWorker.close();
      await flow.close();
      await cleanupQueue(parentQueueName);
    });

    it('should move the parent to delayed after a child fails', async () => {
      const name = 'child-job';
      const parentQueueName = `parent-queue-${randomUUID()}`;

      const parentQueue = new Queue(parentQueueName, {
        connection,
        prefix,
      });

      const flow = new FlowProducer({ connection, prefix });
      const flowTree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        opts: {
          delay: 1000,
        },
        data: {},
        children: [
          {
            name,
            data: { foo: 'bar' },
            queueName,
            opts: { continueParentOnFailure: true },
          },
        ],
      });

      const child = flowTree.children![0].job;

      let parentWorker;
      const processing = new Promise<void>((resolve, reject) => {
        parentWorker = new Worker(
          parentQueueName,
          async job => {
            try {
              const children = await job.getFailedChildrenValues();
              const childKey = `${child.queueQualifiedName}:${child.id}`;

              expect(children[childKey]).toBe('failed');
              resolve();
            } catch (err) {
              reject(err);
            }
          },
          {
            connection,
            prefix,
          },
        );
      });

      const childrenWorker = new Worker(
        queueName,
        async () => {
          throw new Error('failed');
        },
        {
          connection,
          prefix,
        },
      );

      const waitingFailedChildren = new Promise<void>((resolve, reject) => {
        childrenWorker.on('failed', async () => {
          try {
            const delayedCount = await parentQueue.getDelayedCount();
            expect(delayedCount).toBe(1);

            const waitingCount = await parentQueue.getWaitingCount();
            expect(waitingCount).toBe(0);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await waitingFailedChildren;

      await processing;

      await parentWorker.close();
      await childrenWorker.close();
      await parentQueue.close();
      await flow.close();
      await cleanupQueue(parentQueueName);
    });

    it('should move the parent to prioritized after a child fails', async () => {
      const name = 'child-job';
      const parentQueueName = `parent-queue-${randomUUID()}`;

      const parentQueue = new Queue(parentQueueName, {
        connection,
        prefix,
      });

      const flow = new FlowProducer({ connection, prefix });
      const flowTree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        opts: {
          priority: 42,
        },
        data: {},
        children: [
          {
            name,
            data: { foo: 'bar' },
            queueName,
            opts: { continueParentOnFailure: true },
          },
        ],
      });

      const childrenWorker = new Worker(
        queueName,
        async job => {
          throw new Error('failed');
        },
        {
          connection,
          prefix,
        },
      );

      const waitingFailedChildren = new Promise<void>((resolve, reject) => {
        childrenWorker.on('failed', async () => {
          try {
            const prioritizedCount = await parentQueue.getPrioritizedCount();
            expect(prioritizedCount).toBe(1);

            const delayedCount = await parentQueue.getDelayedCount();
            expect(delayedCount).toBe(0);

            const waitingCount = await parentQueue.getWaitingCount();
            expect(waitingCount).toBe(0);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await waitingFailedChildren;

      const child = flowTree.children![0].job;

      let parentWorker;
      const processing = new Promise<void>((resolve, reject) => {
        parentWorker = new Worker(
          parentQueueName,
          async job => {
            try {
              const children = await job.getFailedChildrenValues();
              const childKey = `${child.queueQualifiedName}:${child.id}`;

              expect(children[childKey]).toBe('failed');
              resolve();
            } catch (err) {
              reject(err);
            }
          },
          {
            connection,
            prefix,
          },
        );
      });

      await processing;

      await parentWorker.close();
      await childrenWorker.close();
      await parentQueue.close();
      await flow.close();
      await cleanupQueue(parentQueueName);
    });
  });

  it('should get paginated processed dependencies keys', async () => {
    const name = 'child-job';
    const values = Array.from(Array(72).keys()).map(() => ({
      bar: 'something',
    }));

    const parentQueueName = `parent-queue-${randomUUID()}`;

    let childrenProcessor,
      parentProcessor,
      processedChildren = 0;
    const processingChildren = new Promise<void>(
      resolve =>
        (childrenProcessor = async (job: Job) => {
          processedChildren++;

          if (processedChildren == values.length) {
            resolve();
          }
          return values[job.data.idx];
        }),
    );

    const processingParent = new Promise<void>((resolve, reject) => [
      (parentProcessor = async (job: Job) => {
        try {
          const { processed, nextProcessedCursor } = await job.getDependencies({
            processed: { cursor: 0, count: 50 },
            unprocessed: { cursor: 0, count: 50 },
          });
          expect(Object.keys(processed).length).greaterThanOrEqual(50);

          const { processed: processed2, nextProcessedCursor: nextCursor2 } =
            await job.getDependencies({
              processed: { cursor: nextProcessedCursor, count: 50 },
            });
          expect(Object.keys(processed2).length).lessThanOrEqual(22);
          expect(nextCursor2).toBe(0);

          resolve();
        } catch (err) {
          console.error(err);
          reject(err);
        }
      }),
    ]);

    const parentWorker = new Worker(parentQueueName, parentProcessor, {
      connection,
      prefix,
    });
    const childrenWorker = new Worker(queueName, childrenProcessor, {
      connection,
      prefix,
    });
    await parentWorker.waitUntilReady();
    await childrenWorker.waitUntilReady();

    const otherValues = Array.from(Array(72).keys()).map(() => ({
      name,
      data: { bar: 'something' },
      queueName,
    }));
    const flow = new FlowProducer({ connection, prefix });
    const tree = await flow.add({
      name: 'parent-job',
      queueName: parentQueueName,
      data: {},
      children: otherValues,
    });

    expect(tree).toHaveProperty('job');
    expect(tree).toHaveProperty('children');

    const { children, job } = tree;
    const parentState = await job.getState();

    expect(parentState).toEqual('waiting-children');
    expect(children).toHaveLength(values.length);

    await processingChildren;
    await childrenWorker.close();

    await processingParent;
    await parentWorker.close();

    await flow.close();

    await cleanupQueue(parentQueueName);
  });

  it('should get a flow tree', async () => {
    const name = 'child-job';

    const topQueueName = `parent-queue-${randomUUID()}`;

    const flow = new FlowProducer({ connection, prefix });
    const originalTree = await flow.add({
      name: 'root-job',
      queueName: topQueueName,
      data: {},
      children: [
        {
          name,
          data: { idx: 0, foo: 'bar' },
          queueName,
          children: [
            {
              name,
              data: { idx: 1, foo: 'baz' },
              queueName,
              children: [{ name, data: { idx: 2, foo: 'qux' }, queueName }],
            },
          ],
        },
      ],
    });

    const { job: topJob } = originalTree;

    const tree = await flow.getFlow({
      id: topJob.id!,
      queueName: topQueueName,
      prefix,
    });

    expect(tree).toHaveProperty('job');
    expect(tree).toHaveProperty('children');

    const { children, job } = tree;
    const isWaitingChildren = await job.isWaitingChildren();

    expect(isWaitingChildren).toBe(true);
    expect(children).toHaveLength(1);

    expect(children[0].job.id).toBeTruthy();
    expect(children[0].job.data.foo).toEqual('bar');
    expect(children[0].job.queueName).toEqual(queueName);
    expect(children[0].children).toHaveLength(1);

    expect(children[0].children[0].job.id).toBeTruthy();
    expect(children[0].children[0].job.queueName).toEqual(queueName);
    expect(children[0].children[0].job.data.foo).toEqual('baz');

    expect(children[0].children[0].children[0].job.id).toBeTruthy();
    expect(children[0].children[0].children[0].job.data.foo).toEqual('qux');

    await flow.close();

    await cleanupQueue(topQueueName);
  });

  it('should get part of flow tree', async () => {
    const name = 'child-job';

    const topQueueName = `parent-queue-${randomUUID()}`;

    const flow = new FlowProducer({ connection, prefix });
    const originalTree = await flow.add({
      name: 'root-job',
      queueName: topQueueName,
      data: {},
      children: [
        {
          name,
          data: { idx: 0, foo: 'bar' },
          queueName,
          children: [
            {
              name,
              data: { idx: 1, foo: 'baz' },
              queueName,
              children: [{ name, data: { idx: 2, foo: 'qux' }, queueName }],
            },
          ],
        },
        {
          name,
          data: { idx: 3, foo: 'bax' },
          queueName,
        },
        {
          name,
          data: { idx: 4, foo: 'baz' },
          queueName,
        },
      ],
    });

    const { job: topJob } = originalTree;

    const tree = await flow.getFlow({
      id: topJob.id!,
      queueName: topQueueName,
      depth: 2,
      maxChildren: 2,
      prefix,
    });

    expect(tree).toHaveProperty('job');
    expect(tree).toHaveProperty('children');

    const { children, job } = tree;
    const isWaitingChildren = await job.isWaitingChildren();

    expect(isWaitingChildren).toBe(true);
    expect(children.length).toBeGreaterThanOrEqual(2);

    expect(children[0].job.id).toBeTruthy();
    expect(children[0].children).toBeUndefined();

    expect(children[1].job.id).toBeTruthy();
    expect(children[1].children).toBeUndefined();

    await flow.close();

    await cleanupQueue(topQueueName);
  });

  describe('when prefix is not provided in getFlow', () => {
    it('should get a flow tree using default prefix from FlowProducer', async () => {
      const name = 'child-job';
      const topQueueName = `parent-queue-${randomUUID()}`;
      const customPrefix = `{${prefix}}`;

      const flow = new FlowProducer({ connection, prefix: customPrefix });
      const originalTree = await flow.add({
        name: 'root-job',
        queueName: topQueueName,
        data: {},
        children: [
          {
            name,
            data: { idx: 0, foo: 'bar' },
            queueName,
            children: [
              {
                name,
                data: { idx: 1, foo: 'baz' },
                queueName,
                children: [{ name, data: { idx: 2, foo: 'qux' }, queueName }],
              },
            ],
          },
        ],
      });

      const { job: topJob } = originalTree;

      const tree = await flow.getFlow({
        id: topJob.id!,
        queueName: topQueueName,
      });

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;
      const isWaitingChildren = await job.isWaitingChildren();

      expect(isWaitingChildren).toBe(true);
      expect(children).toHaveLength(1);

      expect(children[0].job.id).toBeTruthy();
      expect(children[0].job.data.foo).toEqual('bar');
      expect(children[0].job.queueName).toEqual(queueName);
      expect(children[0].children).toHaveLength(1);

      expect(children[0].children[0].job.id).toBeTruthy();
      expect(children[0].children[0].job.queueName).toEqual(queueName);
      expect(children[0].children[0].job.data.foo).toEqual('baz');

      expect(children[0].children[0].children[0].job.id).toBeTruthy();
      expect(children[0].children[0].children[0].job.data.foo).toEqual('qux');

      await flow.close();

      await cleanupQueue(topQueueName);
    });
  });

  describe('when parent has removeOnComplete as true', () => {
    it('removes processed data', async () => {
      const name = 'child-job';
      const values = [
        { bar: 'something' },
        { baz: 'something' },
        { qux: 'something' },
      ];

      const parentQueueName = `parent-queue-${randomUUID()}`;

      const parentQueue = new Queue(parentQueueName, { connection, prefix });

      let childrenProcessor,
        parentProcessor,
        processedChildren = 0;
      const processingChildren = new Promise<void>(
        resolve =>
          (childrenProcessor = async (job: Job) => {
            processedChildren++;

            if (processedChildren == values.length) {
              resolve();
            }
            return values[job.data.idx];
          }),
      );

      const processingParent = new Promise<void>((resolve, reject) => [
        (parentProcessor = async (job: Job) => {
          try {
            const { processed, nextProcessedCursor } =
              await job.getDependencies({
                processed: {},
              });
            expect(nextProcessedCursor).toBe(0);
            expect(Object.keys(processed!)).toHaveLength(3);

            const childrenValues = await job.getChildrenValues();

            for (let i = 0; i < values.length; i++) {
              const jobKey = queue.toKey(tree.children[i].job.id);
              expect(childrenValues[jobKey]).toEqual(values[i]);
            }
            resolve();
          } catch (err) {
            console.error(err);
            reject(err);
          }
        }),
      ]);

      const parentWorker = new Worker(parentQueueName, parentProcessor, {
        connection,
        prefix,
      });
      const childrenWorker = new Worker(queueName, childrenProcessor, {
        connection,
        prefix,
      });
      await parentWorker.waitUntilReady();
      await childrenWorker.waitUntilReady();

      const waitOnComplete = new Promise<void>((resolve, reject) => {
        parentWorker.on('completed', async job => {
          try {
            const gotJob = await parentQueue.getJob(job.id);
            const { processed } = await job.getDependencies();

            expect(gotJob).toBe(undefined);
            expect(Object.keys(processed!).length).toBe(0);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        opts: {
          removeOnComplete: true,
        },
        children: [
          { name, data: { idx: 0, foo: 'bar' }, queueName },
          { name, data: { idx: 1, foo: 'baz' }, queueName },
          { name, data: { idx: 2, foo: 'qux' }, queueName },
        ],
      });

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;
      const parentState = await job.getState();

      expect(parentState).toEqual('waiting-children');
      expect(children).toHaveLength(3);

      await processingChildren;
      await childrenWorker.close();

      await processingParent;
      await waitOnComplete;
      await parentWorker.close();

      await flow.close();
      await parentQueue.close();

      await cleanupQueue(parentQueueName);
    });
  });

  it('should process parent when children is an empty array', async () => {
    const parentQueueName = `parent-queue-${randomUUID()}`;

    let parentProcessor;

    const processingParent = new Promise<void>(
      resolve =>
        (parentProcessor = () => {
          resolve();
        }),
    );

    const parentWorker = new Worker(parentQueueName, parentProcessor, {
      connection,
      prefix,
    });

    const flow = new FlowProducer({ connection, prefix });
    const tree = await flow.add({
      name: 'parent-job',
      queueName: parentQueueName,
      data: {},
      children: [],
    });

    expect(tree).toHaveProperty('job');
    expect(tree).not.toHaveProperty('children');

    await processingParent;
    await parentWorker.close();

    await flow.close();

    await cleanupQueue(parentQueueName);
  });

  it('should allow passing custom jobId in options', async () => {
    const name = 'child-job';
    const values = [
      { bar: 'something' },
      { baz: 'something' },
      { qux: 'something' },
    ];

    const parentQueueName = `parent-queue-${randomUUID()}`;

    let childrenProcessor,
      parentProcessor,
      processedChildren = 0;
    const processingChildren = new Promise<void>(
      resolve =>
        (childrenProcessor = async (job: Job) => {
          processedChildren++;

          await delay(50);
          if (processedChildren == values.length) {
            resolve();
          }
          return values[job.data.idx];
        }),
    );

    const processingParent = new Promise<void>(
      (resolve, reject) =>
        (parentProcessor = async (job: Job) => {
          try {
            const { processed, unprocessed } = await job.getDependenciesCount();

            expect(processed).toBe(3);
            expect(unprocessed).toBe(0);

            const childrenValues = await job.getChildrenValues();

            for (let i = 0; i < values.length; i++) {
              const jobKey = queue.toKey(tree.children[i].job.id);
              expect(childrenValues[jobKey]).toEqual(values[i]);
            }
            resolve();
          } catch (err) {
            console.error(err);
            reject(err);
          }
        }),
    );

    const parentWorker = new Worker(parentQueueName, parentProcessor, {
      connection,
      prefix,
    });
    const childrenWorker = new Worker(queueName, childrenProcessor, {
      connection,
      prefix,
    });

    const flow = new FlowProducer({ connection, prefix });
    const tree = await flow.add({
      name: 'parent-job',
      queueName: parentQueueName,
      data: {},
      opts: { jobId: 'my-parent-job-id' },
      children: [
        { name, data: { idx: 0, foo: 'bar' }, queueName },
        { name, data: { idx: 1, foo: 'baz' }, queueName },
        { name, data: { idx: 2, foo: 'qux' }, queueName },
      ],
    });

    expect(tree).toHaveProperty('job');
    expect(tree).toHaveProperty('children');

    const { children, job } = tree;
    const parentState = await job.getState();

    expect(parentState).toEqual('waiting-children');
    expect(children).toHaveLength(3);

    const { unprocessed } = await job.getDependencies();

    expect(unprocessed.length).toBeGreaterThan(0);
    expect(children[0].job.id).toBeTruthy();
    expect(children[0].job.data.foo).toEqual('bar');
    expect(children[1].job.id).toBeTruthy();
    expect(children[1].job.data.foo).toEqual('baz');
    expect(children[2].job.id).toBeTruthy();
    expect(children[2].job.data.foo).toEqual('qux');

    await processingChildren;
    await childrenWorker.close();

    await processingParent;
    await parentWorker.close();

    await flow.close();

    await cleanupQueue(parentQueueName);
  });

  it('should process a chain of jobs', async () => {
    const name = 'child-job';
    const values = [
      { idx: 0, bar: 'something' },
      { idx: 1, baz: 'something' },
      { idx: 2, qux: 'something' },
    ];

    const topQueueName = `top-queue-${randomUUID()}`;

    let childrenProcessor,
      parentProcessor,
      processedChildren = 0;
    const processingChildren = new Promise<void>((resolve, reject) => [
      (childrenProcessor = async (job: Job) => {
        try {
          const childrenValues = await job.getChildrenValues();
          const waitingChildrenCount = await queue.getWaitingChildrenCount();

          expect(job.data.idx).toEqual(values.length - 1 - processedChildren);
          switch (job.data.idx) {
            case 0:
              {
                const jobKey = queue.toKey(tree.children[0].children[0].job.id);
                expect(childrenValues[jobKey]).toEqual(values[1]);
                expect(waitingChildrenCount).toEqual(0);
              }
              break;
            case 1:
              {
                const jobKey = queue.toKey(
                  tree.children[0].children[0].children[0].job.id,
                );
                expect(childrenValues[jobKey]).toEqual(values[2]);
                expect(waitingChildrenCount).toEqual(1);
              }
              break;
          }

          processedChildren++;
          if (processedChildren == values.length) {
            resolve();
          }
          return values[job.data.idx];
        } catch (err) {
          reject(err);
        }
      }),
    ]);

    const processingTop = new Promise<void>((resolve, reject) => [
      (parentProcessor = async (job: Job) => {
        try {
          const { processed } = await job.getDependencies();
          expect(Object.keys(processed)).toHaveLength(1);

          const childrenValues = await job.getChildrenValues();

          const jobKey = queue.toKey(tree.children[0].job.id);
          expect(childrenValues[jobKey]).toEqual(values[0]);
          expect(processed[jobKey]).toEqual(values[0]);

          resolve();
        } catch (err) {
          console.error(err);
          reject(err);
        }
      }),
    ]);

    const parentWorker = new Worker(topQueueName, parentProcessor, {
      connection,
      prefix,
    });
    const childrenWorker = new Worker(queueName, childrenProcessor, {
      connection,
      prefix,
    });

    const flow = new FlowProducer({ connection, prefix });
    const tree = await flow.add({
      name: 'root-job',
      queueName: topQueueName,
      data: {},
      children: [
        {
          name,
          data: { idx: 0, foo: 'bar' },
          queueName,
          children: [
            {
              name,
              data: { idx: 1, foo: 'baz' },
              queueName,
              children: [{ name, data: { idx: 2, foo: 'qux' }, queueName }],
            },
          ],
        },
      ],
    });

    expect(tree).toHaveProperty('job');
    expect(tree).toHaveProperty('children');

    const { children, job } = tree;
    const isWaitingChildren = await job.isWaitingChildren();

    expect(isWaitingChildren).toBe(true);
    expect(children).toHaveLength(1);

    expect(children![0].job.id).toBeTruthy();
    expect(children![0].job.data.foo).toEqual('bar');
    expect(children![0].children).toHaveLength(1);

    expect(children![0].children![0].job.id).toBeTruthy();
    expect(children![0].children![0].job.data.foo).toEqual('baz');

    expect(children![0].children![0].children![0].job.id).toBeTruthy();
    expect(children![0].children![0].children![0].job.data.foo).toEqual('qux');

    await processingChildren;
    await childrenWorker.close();

    await processingTop;
    await parentWorker.close();

    await flow.close();

    await cleanupQueue(topQueueName);
  });

  describe('when parent has delay', () => {
    it('moves process to delayed after children are processed', async () => {
      const name = 'child-job';
      const values = [{ idx: 0, bar: 'something' }];

      const topQueueName = `top-queue-${randomUUID()}`;

      let parentProcessor;
      const childrenWorker = new Worker(
        queueName,
        async (job: Job) => {
          await delay(400);
          return values[job.data.idx];
        },
        {
          autorun: false,
          connection,
          prefix,
        },
      );
      const queueEvents = new QueueEvents(topQueueName, { connection, prefix });
      await queueEvents.waitUntilReady();

      const delayed = new Promise<void>((resolve, reject) => {
        queueEvents.on('delayed', async ({ jobId, delay }) => {
          try {
            expect(typeof delay).toBe('number');
            const milliseconds = delay - Date.now();
            expect(milliseconds).toBeLessThanOrEqual(3000);
            expect(milliseconds).toBeGreaterThan(2000);
            resolve();
          } catch (error) {
            console.error(error);
            reject(error);
          }
        });
      });

      const completed = new Promise<void>((resolve, reject) => {
        childrenWorker.on('completed', async function () {
          resolve();
        });
      });

      const processingTop = new Promise<void>((resolve, reject) => [
        (parentProcessor = async (job: Job) => {
          try {
            const { processed } = await job.getDependencies();
            expect(Object.keys(processed)).toHaveLength(1);

            const childrenValues = await job.getChildrenValues();

            const jobKey = queue.toKey(tree.children[0].job.id);
            expect(childrenValues[jobKey]).toEqual(values[0]);
            expect(processed[jobKey]).toEqual(values[0]);

            resolve();
          } catch (err) {
            console.error(err);
            reject(err);
          }
        }),
      ]);

      const parentWorker = new Worker(topQueueName, parentProcessor, {
        autorun: false,
        connection,
        prefix,
      });

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'root-job',
        queueName: topQueueName,
        data: {},
        children: [
          {
            name,
            data: { idx: 0, foo: 'bar' },
            queueName,
          },
        ],
        opts: {
          delay: 3000,
        },
      });

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;
      const isWaitingChildren = await job.isWaitingChildren();

      expect(isWaitingChildren).toBe(true);
      expect(children).toHaveLength(1);

      expect(children[0].job.id).toBeTruthy();
      expect(children[0].job.data.foo).toEqual('bar');

      childrenWorker.run();
      parentWorker.run();

      await completed;
      await delayed;
      await childrenWorker.close();

      const isDelayed = await job.isDelayed();

      expect(isDelayed).toBe(true);
      await processingTop;
      await parentWorker.close();
      await queueEvents.close();
      await flow.close();

      await cleanupQueue(topQueueName);
    }); // TODO: Add { timeout: 4500 } to the it() options
  });

  describe('when children have delay', () => {
    it('moves children to delayed', async () => {
      const name = 'child-job';
      const values = [{ idx: 0, bar: 'something' }];

      const topQueueName = `top-queue-${randomUUID()}`;

      let parentProcessor;
      const childrenWorker = new Worker(
        queueName,
        async (job: Job) => {
          await delay(500);
          return values[job.data.idx];
        },
        {
          connection,
          prefix,
        },
      );

      const completed = new Promise<void>((resolve, reject) => {
        childrenWorker.on('completed', async function () {
          resolve();
        });
      });

      const processingTop = new Promise<void>((resolve, reject) => [
        (parentProcessor = async (job: Job) => {
          try {
            const { processed } = await job.getDependencies();
            expect(Object.keys(processed)).toHaveLength(1);

            const childrenValues = await job.getChildrenValues();

            const jobKey = queue.toKey(tree.children[0].job.id);
            expect(childrenValues[jobKey]).toEqual(values[0]);
            expect(processed[jobKey]).toEqual(values[0]);

            resolve();
          } catch (err) {
            console.error(err);
            reject(err);
          }
        }),
      ]);

      const parentWorker = new Worker(topQueueName, parentProcessor, {
        connection,
        prefix,
      });

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'root-job',
        queueName: topQueueName,
        data: {},
        children: [
          {
            name,
            data: { idx: 0, foo: 'bar' },
            queueName,
            opts: {
              delay: 2000,
            },
          },
        ],
      });

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;
      const isWaitingChildren = await job.isWaitingChildren();

      expect(isWaitingChildren).toBe(true);
      expect(children).toHaveLength(1);

      expect(children[0].job.id).toBeTruthy();
      expect(children[0].job.data.foo).toEqual('bar');

      const isDelayed = await children![0].job.isDelayed();

      expect(isDelayed).toBe(true);

      await completed;

      await childrenWorker.close();

      await processingTop;
      await parentWorker.close();
      await flow.close();

      await cleanupQueue(topQueueName);
    });
  });

  it('should not process parent if child fails', async () => {
    const name = 'child-job';

    const parentQueueName = `parent-queue-${randomUUID()}`;

    let childrenProcessor;
    const processingChildren = new Promise<void>(
      resolve =>
        (childrenProcessor = async () => {
          resolve();
          throw new Error('failed job');
        }),
    );

    const childrenWorker = new Worker(queueName, childrenProcessor, {
      connection,
      prefix,
    });

    const flow = new FlowProducer({ connection, prefix });
    const tree = await flow.add({
      name: 'parent-job',
      queueName: parentQueueName,
      data: {},
      children: [{ name, data: { idx: 0, foo: 'bar' }, queueName }],
    });

    expect(tree).toHaveProperty('job');
    expect(tree).toHaveProperty('children');

    const { children } = tree;

    expect(children).toHaveLength(1);

    expect(children![0].job.id).toBeTruthy();
    expect(children![0].job.data.foo).toEqual('bar');

    await processingChildren;
    await childrenWorker.close();

    const parentQueue = new Queue(parentQueueName, { connection, prefix });
    const numJobs = await parentQueue.getWaitingCount();
    expect(numJobs).toBe(0);

    await flow.close();
    await parentQueue.close();
    await cleanupQueue(parentQueueName);
  });

  it('should not process parent until queue is unpaused', async () => {
    const name = 'child-job';
    const parentQueueName = `parent-queue-${randomUUID()}`;

    let childrenProcessor, parentProcessor;
    const processingChildren = new Promise<void>(
      resolve =>
        (childrenProcessor = async () => {
          resolve();
        }),
    );

    const childrenWorker = new Worker(queueName, childrenProcessor, {
      connection,
      prefix,
    });

    const processingParent = new Promise<void>(
      resolve =>
        (parentProcessor = async () => {
          resolve();
        }),
    );

    const parentWorker = new Worker(parentQueueName, parentProcessor, {
      connection,
      prefix,
    });

    const parentQueue = new Queue(parentQueueName, { connection, prefix });
    await parentQueue.pause();

    const flow = new FlowProducer({ connection, prefix });
    const tree = await flow.add({
      name: 'parent-job',
      queueName: parentQueueName,
      data: {},
      children: [{ name, data: { idx: 0, foo: 'bar' }, queueName }],
    });

    expect(tree).toHaveProperty('job');
    expect(tree).toHaveProperty('children');

    const { children } = tree;

    expect(children).toHaveLength(1);

    expect(children![0].job.id).toBeTruthy();
    expect(children![0].job.data.foo).toEqual('bar');

    await processingChildren;
    await childrenWorker.close();

    await delay(500);

    let numJobs = await parentQueue.getWaitingCount();
    expect(numJobs).toBe(1);

    await parentQueue.resume();

    await processingParent;
    await parentWorker.close();

    numJobs = await parentQueue.getWaitingCount();
    expect(numJobs).toBe(0);

    await flow.close();
    await parentQueue.close();
    await cleanupQueue(parentQueueName);
  });

  describe('.addBulk', () => {
    it('should allow parent opts on the root job', async () => {
      const name = 'child-job';
      const values = [{ bar: 'something' }, { baz: 'something' }];

      const parentQueueName = `parent-queue-${randomUUID()}`;
      const grandparentQueueName = `grandparent-queue-${randomUUID()}`;
      const grandparentQueue = new Queue(grandparentQueueName, {
        connection,
        prefix,
      });
      const grandparentJob = await grandparentQueue.add('grandparent', {
        foo: 'bar',
      });

      let childrenProcessor,
        parentProcessor,
        processedChildren = 0;
      const processingChildren = new Promise<void>(
        resolve =>
          (childrenProcessor = async (job: Job) => {
            processedChildren++;

            if (processedChildren == values.length) {
              resolve();
            }
            return values[job.data.idx];
          }),
      );

      const processingParent = new Promise<void>((resolve, reject) => [
        (parentProcessor = async (job: Job) => {
          try {
            const { processed, nextProcessedCursor } =
              await job.getDependencies({
                processed: {},
              });
            expect(nextProcessedCursor).toBe(0);
            expect(Object.keys(processed)).toHaveLength(2);

            const childrenValues = await job.getChildrenValues();

            for (let i = 0; i < values.length; i++) {
              const jobKey = queue.toKey(tree.children[i].job.id);
              expect(childrenValues[jobKey]).toEqual(values[i]);
            }
            resolve();
          } catch (err) {
            console.error(err);
            reject(err);
          }
        }),
      ]);

      const parentWorker = new Worker(parentQueueName, parentProcessor, {
        connection,
        prefix,
      });
      const childrenWorker = new Worker(queueName, childrenProcessor, {
        connection,
        prefix,
      });
      await parentWorker.waitUntilReady();
      await childrenWorker.waitUntilReady();

      const flow = new FlowProducer({ connection, prefix });
      const [tree] = await flow.addBulk([
        {
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            { name, data: { idx: 0, foo: 'bar' }, queueName },
            { name, data: { idx: 1, foo: 'baz' }, queueName },
          ],
          opts: {
            parent: {
              id: grandparentJob.id!,
              queue: `${qualify(queue, grandparentQueueName)}`,
            },
          },
        },
      ]);

      expect(tree).toHaveProperty('job');
      expect(tree).toHaveProperty('children');

      const { children, job } = tree;

      expect(job.parentKey).toBe(
        `${qualify(queue, grandparentQueueName)}:${grandparentJob.id}`,
      );
      const parentState = await job.getState();

      expect(parentState).toEqual('waiting-children');
      expect(children).toHaveLength(2);

      await processingChildren;
      await childrenWorker.close();

      await processingParent;
      await parentWorker.close();

      await flow.close();

      await grandparentQueue.close();
      await cleanupQueue(grandparentQueueName);
      await cleanupQueue(parentQueueName);
    });

    it('should process jobs', async () => {
      const name = 'child-job';
      const values = [
        { idx: 0, bar: 'something' },
        { idx: 1, baz: 'something' },
      ];

      const rootQueueName = 'root-queue';

      let childrenProcessor,
        rootProcessor,
        processedChildren = 0,
        processedRoot = 0;
      const processingChildren = new Promise<void>((resolve, reject) => [
        (childrenProcessor = async (job: Job) => {
          try {
            processedChildren++;
            if (processedChildren === values.length) {
              resolve();
            }
            return values[job.data.idx];
          } catch (err) {
            reject(err);
          }
        }),
      ]);

      const processingRoot = new Promise<void>((resolve, reject) => [
        (rootProcessor = async (job: Job) => {
          try {
            const childrenValues = await job.getChildrenValues();
            const index = job.name === 'root-job-1' ? 0 : 1;
            const jobKey = queue.toKey(trees[index].children[0].job.id);
            expect(childrenValues[jobKey]).toEqual(values[index]);

            processedRoot++;
            if (processedRoot === 2) {
              resolve();
            }
            return processedRoot;
          } catch (err) {
            console.error(err);
            reject(err);
          }
        }),
      ]);

      const flow = new FlowProducer({ connection, prefix });
      const trees = await flow.addBulk([
        {
          name: 'root-job-1',
          queueName: rootQueueName,
          data: {},
          children: [
            {
              name,
              data: { idx: 0, foo: 'bar' },
              queueName,
            },
          ],
        },
        {
          name: 'root-job-2',
          queueName: rootQueueName,
          data: {},
          children: [
            {
              name,
              data: { idx: 1, foo: 'baz' },
              queueName,
            },
          ],
        },
      ]);

      expect(trees).toHaveLength(2);

      expect(trees[0]).toHaveProperty('job');
      expect(trees[0]).toHaveProperty('children');

      expect(trees[1]).toHaveProperty('job');
      expect(trees[1]).toHaveProperty('children');

      const firstJob = trees[0];
      const isFirstJobWaitingChildren = await firstJob.job.isWaitingChildren();
      expect(isFirstJobWaitingChildren).toBe(true);
      expect(firstJob.children).toHaveLength(1);

      expect(firstJob.children[0].job.id).toBeTruthy();
      expect(firstJob.children[0].job.data.foo).toEqual('bar');
      expect(firstJob.children).toHaveLength(1);

      const secondJob = trees[1];
      const isSecondJobWaitingChildren =
        await secondJob.job.isWaitingChildren();
      expect(isSecondJobWaitingChildren).toBe(true);
      expect(secondJob.children).toHaveLength(1);

      expect(secondJob.children[0].job.id).toBeTruthy();
      expect(secondJob.children[0].job.data.foo).toEqual('baz');

      const parentWorker = new Worker(rootQueueName, rootProcessor, {
        connection,
        prefix,
      });
      const childrenWorker = new Worker(queueName, childrenProcessor, {
        connection,
        prefix,
      });

      await processingChildren;
      await childrenWorker.close();

      await processingRoot;
      await parentWorker.close();

      await flow.close();

      await cleanupQueue(rootQueueName);
    });
  });

  describe('.removeUnprocessedChildren', async () => {
    it('should remove unprocessed children', async () => {
      const name = 'child-job';
      const values = [{ idx: 0, bar: 'something' }];

      const parentQueueName = `parent-queue-${randomUUID()}`;
      const flow = new FlowProducer({ connection, prefix });

      const tree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [
          { name, data: { idx: 0, foo: 'bar' }, queueName },
          {
            name,
            data: { idx: 1, foo: 'bar' },
            queueName,
            opts: { priority: 1 },
          },
          {
            name,
            data: { idx: 2, foo: 'bar' },
            queueName,
            opts: { delay: 1000 },
          },
          { name, data: { idx: 3, foo: 'bar' }, queueName },
          { name, data: { idx: 4, foo: 'bar' }, queueName },
          {
            name,
            data: { idx: 0, foo: 'baz' },
            queueName,
            children: [{ name, data: { idx: 0, foo: 'qux' }, queueName }],
          },
        ],
      });

      // We will process one job, we will fail the second job and then on the third job we will try
      // to remove all children.
      // so that we can test that it does not remove the active nor the completed and failed jobs.

      let counter = 0;
      const processed: string[] = [];
      let worker;

      const processing = new Promise<void>((resolve, reject) => {
        worker = new Worker(
          queueName,
          async (job: Job) => {
            counter++;
            if (counter === 1) {
              processed.push(job.id!);
              return values[job.data.idx];
            } else if (counter === 2) {
              processed.push(job.id!);
              throw new Error('failed job');
            } else if (counter === 3) {
              try {
                await tree.job.removeUnprocessedChildren();
                const children = tree.children!;
                processed.push(job.id!);

                for (let i = 0; i < children.length; i++) {
                  const child = children[i]!;
                  const childJob = await Job.fromId(queue, child.job.id!);

                  if (!processed.includes(child.job.id!)) {
                    expect(childJob).toBeUndefined();
                  } else {
                    expect(childJob).toBeTruthy();
                    expect(childJob!.parent).toEqual({
                      id: tree.job.id,
                      queueKey: `${qualify(queue, parentQueueName)}`,
                    });
                  }
                }
                resolve();
              } catch (err) {
                reject(err);
              }
            }
          },
          {
            connection,
            prefix,
          },
        );
      });
      try {
        await processing;
      } finally {
        await worker.close();
        await flow.close();
        await cleanupQueue(parentQueueName);
      }
    });

    it('should not remove completed children', async () => {
      const parentQueueName = `parent-queue-${randomUUID()}`;
      const name = 'child-job';
      const numChildren = 6;

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [
          { name, data: { idx: 0, foo: 'bar' }, queueName },
          { name, data: { idx: 1, foo: 'bar' }, queueName },
          { name, data: { idx: 2, foo: 'bar' }, queueName },
          { name, data: { idx: 3, foo: 'bar' }, queueName },
          {
            name,
            data: { idx: 0, foo: 'baz' },
            queueName,
            children: [{ name, data: { idx: 0, foo: 'qux' }, queueName }],
          },
        ],
      });

      const parentWorker = new Worker(parentQueueName, async job => {}, {
        connection,
        prefix,
      });
      const childrenWorker = new Worker(
        queueName,
        async job => {
          await delay(10);
        },
        {
          connection,
          prefix,
        },
      );
      await parentWorker.waitUntilReady();
      await childrenWorker.waitUntilReady();

      const completing = new Promise(resolve => {
        parentWorker.on('completed', resolve);
      });

      await completing;

      const childrenJobs = await queue.getJobCountByTypes('completed');
      expect(childrenJobs).toBe(numChildren);

      // We try to remove now, but no children should be removed as they are all completed
      await tree.job.removeUnprocessedChildren();

      const jobs = await queue.getJobCountByTypes('completed');
      expect(jobs).toBe(numChildren);

      await flow.close();
      await childrenWorker.close();
      await parentWorker.close();
      await cleanupQueue(parentQueueName);
    });
  });

  describe('.remove', () => {
    it('should remove all children when removing a parent', async () => {
      const parentQueueName = `parent-queue-${randomUUID()}`;
      const name = 'child-job';

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [
          { name, data: { idx: 0, foo: 'bar' }, queueName },
          {
            name,
            data: { idx: 0, foo: 'baz' },
            queueName,
            children: [{ name, data: { idx: 0, foo: 'qux' }, queueName }],
          },
        ],
      });

      expect(await tree.job.getState()).toBe('waiting-children');

      expect(await tree.children[0].job.getState()).toBe('waiting');
      expect(await tree.children[1].job.getState()).toBe('waiting-children');

      expect(await tree.children[1].children[0].job.getState()).toBe('waiting');

      for (let i = 0; i < tree.children.length; i++) {
        const child = tree.children[i];
        const childJob = await Job.fromId(queue, child.job.id);
        expect(childJob.parent).toEqual({
          id: tree.job.id,
          queueKey: `${qualify(queue, parentQueueName)}`,
        });
      }

      await tree.job.remove();

      const parentQueue = new Queue(parentQueueName, { connection, prefix });
      const parentJob = await Job.fromId(parentQueue, tree.job.id);
      expect(parentJob).toBeUndefined();

      for (let i = 0; i < tree.children.length; i++) {
        const child = tree.children[i];
        const childJob = await Job.fromId(queue, child.job.id);
        expect(childJob).toBeUndefined();
      }

      expect(await tree.children[0].job.getState()).toBe('unknown');
      expect(await tree.children[1].job.getState()).toBe('unknown');
      expect(await tree.job.getState()).toBe('unknown');

      const jobs = await queue.getJobCountByTypes('waiting');
      expect(jobs).toBe(0);

      await flow.close();
      await parentQueue.close();
      await cleanupQueue(parentQueueName);
    });

    describe('when removeChildren option is provided as false', () => {
      it('does not remove any children when removing a parent', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            { name, data: { idx: 0, foo: 'bar' }, queueName },
            {
              name,
              data: { idx: 0, foo: 'baz' },
              queueName,
              children: [{ name, data: { idx: 0, foo: 'qux' }, queueName }],
            },
          ],
        });

        expect(await tree.job.getState()).toBe('waiting-children');

        expect(await tree.children[0].job.getState()).toBe('waiting');
        expect(await tree.children[1].job.getState()).toBe('waiting-children');

        expect(await tree.children[1].children[0].job.getState()).toBe(
          'waiting',
        );

        for (let i = 0; i < tree.children.length; i++) {
          const child = tree.children[i];
          const childJob = await Job.fromId(queue, child.job.id);
          expect(childJob.parent).toEqual({
            id: tree.job.id,
            queueKey: `${qualify(queue, parentQueueName)}`,
          });
        }

        await tree.job.remove({ removeChildren: false });

        const parentQueue = new Queue(parentQueueName, { connection, prefix });
        const parentJob = await Job.fromId(parentQueue, tree.job.id);
        expect(parentJob).toBeUndefined();

        for (let i = 0; i < tree.children.length; i++) {
          const child = tree.children[i];
          const childJob = await Job.fromId(queue, child.job.id);
          expect(childJob).toBeDefined();
        }

        expect(await tree.children[0].job.getState()).toBe('waiting');
        expect(await tree.children[1].job.getState()).toBe('waiting-children');
        expect(await tree.job.getState()).toBe('unknown');

        const jobs = await queue.getJobCountByTypes('waiting');
        expect(jobs).toBe(2);

        await flow.close();
        await parentQueue.close();
        await cleanupQueue(parentQueueName);
      });
    });

    describe('when there are processed children', () => {
      it('removes all children when removing a parent', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            { name, data: { idx: 0, foo: 'bar' }, queueName },
            {
              name,
              data: { idx: 0, foo: 'baz' },
              queueName,
              children: [{ name, data: { idx: 0, foo: 'qux' }, queueName }],
            },
          ],
        });

        expect(await tree.job.getState()).toBe('waiting-children');

        expect(await tree.children[0].job.getState()).toBe('waiting');
        expect(await tree.children[1].job.getState()).toBe('waiting-children');

        expect(await tree.children[1].children[0].job.getState()).toBe(
          'waiting',
        );

        for (let i = 0; i < tree.children.length; i++) {
          const child = tree.children[i];
          const childJob = await Job.fromId(queue, child.job.id);
          expect(childJob.parent).toEqual({
            id: tree.job.id,
            queueKey: `${qualify(queue, parentQueueName)}`,
          });
        }

        const parentWorker = new Worker(parentQueueName, async () => {}, {
          connection,
          prefix,
        });
        const childrenWorker = new Worker(
          queueName,
          async () => {
            await delay(10);
          },
          {
            connection,
            prefix,
          },
        );
        await parentWorker.waitUntilReady();
        await childrenWorker.waitUntilReady();

        const completing = new Promise(resolve => {
          parentWorker.on('completed', resolve);
        });

        await completing;
        await tree.job.remove();

        const parentQueue = new Queue(parentQueueName, { connection, prefix });
        const parentJob = await Job.fromId(parentQueue, tree.job.id);
        expect(parentJob).toBeUndefined();

        for (let i = 0; i < tree.children.length; i++) {
          const child = tree.children[i];
          const childJob = await Job.fromId(queue, child.job.id);
          expect(childJob).toBeUndefined();
        }

        const jobs = await queue.getJobCountByTypes('completed');
        expect(jobs).toBe(0);

        expect(await tree.children[0].job.getState()).toBe('unknown');
        expect(await tree.children[1].job.getState()).toBe('unknown');
        expect(await tree.job.getState()).toBe('unknown');

        await flow.close();
        await childrenWorker.close();
        await parentWorker.close();
        await parentQueue.close();
        await cleanupQueue(parentQueueName);
      });

      describe('when there is a grand parent', () => {
        it('removes all children when removing a parent, but not grandparent', async () => {
          const parentQueueName = `parent-queue-${randomUUID()}`;
          const grandparentQueueName = `grandparent-queue-${randomUUID()}`;
          const name = 'child-job';

          const flow = new FlowProducer({ connection, prefix });
          const tree = await flow.add({
            name: 'grandparent-job',
            queueName: grandparentQueueName,
            data: {},
            children: [
              {
                name: 'parent-job',
                queueName: parentQueueName,
                data: {},
                children: [
                  { name, data: { idx: 0, foo: 'bar' }, queueName },
                  {
                    name,
                    data: { idx: 0, foo: 'baz' },
                    queueName,
                    children: [
                      { name, data: { idx: 0, foo: 'qux' }, queueName },
                    ],
                  },
                ],
              },
            ],
          });

          expect(await tree.job.getState()).toBe('waiting-children');
          expect(await tree.children![0].job.getState()).toBe(
            'waiting-children',
          );

          expect(await tree.children![0].children![0].job.getState()).toBe(
            'waiting',
          );
          expect(await tree.children![0].children![1].job.getState()).toBe(
            'waiting-children',
          );

          expect(
            await tree.children![0].children![1].children![0].job.getState(),
          ).toBe('waiting');

          for (let i = 0; i < tree.children![0].children!.length; i++) {
            const child = tree.children![0].children![i];
            const childJob = await Job.fromId(queue, child.job.id);
            expect(childJob.parent).toEqual({
              id: tree.children![0].job.id,
              queueKey: `${qualify(queue, parentQueueName)}`,
            });
          }

          const parentWorker = new Worker(parentQueueName, async () => {}, {
            connection,
            prefix,
          });
          const childrenWorker = new Worker(
            queueName,
            async () => {
              await delay(10);
            },
            {
              connection,
              prefix,
            },
          );
          await parentWorker.waitUntilReady();
          await childrenWorker.waitUntilReady();

          const completing = new Promise(resolve => {
            parentWorker.on('completed', resolve);
          });

          await completing;
          await tree.children![0].job.remove();

          const parentQueue = new Queue(parentQueueName, {
            connection,
            prefix,
          });
          const parentJob = await Job.fromId(parentQueue, tree.job.id);
          expect(parentJob).toBeUndefined();

          for (let i = 0; i < tree.children![0].children!.length; i++) {
            const child = tree.children![0].children![i];
            const childJob = await Job.fromId(queue, child.job.id);
            expect(childJob).toBeUndefined();
          }

          const jobs = await queue.getJobCountByTypes('completed');
          expect(jobs).toBe(0);

          expect(await tree.children![0].children![0].job.getState()).toBe(
            'unknown',
          );
          expect(await tree.children![0].children![1].job.getState()).toBe(
            'unknown',
          );
          expect(await tree.children![0].job.getState()).toBe('unknown');
          expect(await tree.job.getState()).toBe('waiting');

          await flow.close();
          await childrenWorker.close();
          await parentWorker.close();
          await parentQueue.close();
          await cleanupQueue(grandparentQueueName);
          await cleanupQueue(parentQueueName);
        });
      });
    });

    describe('when there are unsuccessful children', () => {
      it('removes all children when removing a parent', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            { name, data: { idx: 0, foo: 'bar' }, queueName },
            {
              name,
              data: { idx: 0, foo: 'baz' },
              queueName,
              children: [
                {
                  name,
                  data: { idx: 0, foo: 'qux' },
                  queueName,
                  opts: { failParentOnFailure: true },
                },
              ],
              opts: { failParentOnFailure: true },
            },
          ],
        });

        expect(await tree.job.getState()).toBe('waiting-children');

        expect(await tree.children[0].job.getState()).toBe('waiting');
        expect(await tree.children[1].job.getState()).toBe('waiting-children');

        expect(await tree.children[1].children[0].job.getState()).toBe(
          'waiting',
        );

        for (let i = 0; i < tree.children.length; i++) {
          const child = tree.children[i];
          const childJob = await Job.fromId(queue, child.job.id);
          expect(childJob.parent).toMatchObject({
            id: tree.job.id,
            queueKey: `${qualify(queue, parentQueueName)}`,
          });
        }

        const parentQueueEvents = new QueueEvents(parentQueueName, {
          connection,
          prefix,
        });
        await parentQueueEvents.waitUntilReady();

        const childrenWorker = new Worker(
          queueName,
          async () => {
            throw new Error('failure');
          },
          {
            autorun: false,
            connection,
            prefix,
          },
        );
        const parentWorker = new Worker(parentQueueName, async () => {}, {
          connection,
          prefix,
        });
        await childrenWorker.waitUntilReady();
        await parentWorker.waitUntilReady();

        const failing = new Promise<void>(resolve => {
          parentQueueEvents.on('failed', ({ jobId }) => {
            if (jobId === tree.job.id) {
              resolve();
            }
          });
        });

        childrenWorker.run();
        await failing;
        await tree.job.remove();

        const parentQueue = new Queue(parentQueueName, { connection, prefix });
        const parentJob = await Job.fromId(parentQueue, tree.job.id);
        expect(parentJob).toBeUndefined();

        for (let i = 0; i < tree.children.length; i++) {
          const child = tree.children[i];
          const childJob = await Job.fromId(queue, child.job.id);
          expect(childJob).toBeUndefined();
        }

        const jobs = await queue.getJobCountByTypes('failed');
        expect(jobs).toBe(0);

        expect(await tree.children[0].job.getState()).toBe('unknown');
        expect(await tree.children[1].job.getState()).toBe('unknown');
        expect(await tree.job.getState()).toBe('unknown');

        await flow.close();
        await parentQueueEvents.close();
        await childrenWorker.close();
        await parentWorker.close();
        await parentQueue.close();
        await cleanupQueue(parentQueueName);
      });
    });

    it('should not remove anything if there is a locked job in the tree', async () => {
      const parentQueueName = `parent-queue-${randomUUID()}`;
      const name = 'child-job';

      const worker = new Worker(queueName, null, { connection, prefix });

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [
          { name, data: { idx: 0, foo: 'bar' }, queueName },
          { name, data: { idx: 0, foo: 'baz' }, queueName },
        ],
      });

      // Get job so that it gets locked.
      const nextJob = await worker.getNextJob('1234');

      expect(nextJob).toBeDefined();
      expect(await (nextJob as Job).getState()).toBe('active');

      await expect(tree.job.remove()).rejects.toThrow(
        `Job ${tree.job.id} could not be removed because it is locked by another worker`,
      );

      expect(await tree.job.getState()).toBe('waiting-children');
      expect(await tree.children[0].job.getState()).toBe('active');
      expect(await tree.children[1].job.getState()).toBe('waiting');

      await flow.close();
      await worker.close();
      await cleanupQueue(parentQueueName);
    });

    it('should remove from parent dependencies and move parent to wait', async () => {
      const parentQueueName = `parent-queue-${randomUUID()}`;
      const name = 'child-job';

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'root-job',
        queueName: parentQueueName,
        data: {},
        children: [
          {
            name,
            data: { idx: 0, foo: 'bar' },
            queueName,
            children: [
              {
                name,
                data: { idx: 1, foo: 'baz' },
                queueName,
                children: [{ name, data: { idx: 2, foo: 'qux' }, queueName }],
              },
            ],
          },
        ],
      });

      // We remove from deepest child and upwards to check if jobs
      // are moved to the wait status correctly
      const parentQueue = new Queue(parentQueueName, { connection, prefix });

      async function removeChildJob(node: JobNode) {
        expect(await node.job.getState()).toBe('waiting-children');

        await node.children[0].job.remove();

        expect(await node.job.getState()).toBe('waiting');
      }

      await removeChildJob(tree.children[0].children[0]);
      await removeChildJob(tree.children[0]);
      await removeChildJob(tree);

      await flow.close();
      await parentQueue.close();
      await cleanupQueue(parentQueueName);
    });

    it(`should only move parent to wait when all children have been removed`, async () => {
      const parentQueueName = `parent-queue-${randomUUID()}`;
      const name = 'child-job';

      const flow = new FlowProducer({ connection, prefix });
      const tree = await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        children: [
          { name, data: { idx: 0, foo: 'bar' }, queueName },
          { name, data: { idx: 0, foo: 'baz' }, queueName },
        ],
      });

      expect(await tree.job.getState()).toBe('waiting-children');
      expect(await tree.children![0].job.getState()).toBe('waiting');

      await tree.children![0].job.remove();

      expect(await tree.children![0].job.getState()).toBe('unknown');
      expect(await tree.job.getState()).toBe('waiting-children');

      await tree.children![1].job.remove();
      expect(await tree.children![1].job.getState()).toBe('unknown');
      expect(await tree.job.getState()).toBe('waiting');

      await flow.close();
      await cleanupQueue(parentQueueName);
    });
  });

  describe('.retry', () => {
    describe('when retrying a failed child', () => {
      it('should update parent dependencies reference', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const flow = new FlowProducer({ connection, prefix });
        await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [{ name, data: { idx: 0, foo: 'bar' }, queueName }],
        });

        const parentWorker = new Worker(parentQueueName, async job => {}, {
          connection,
          prefix,
        });
        const childrenWorker = new Worker(
          queueName,
          async job => {
            await delay(10);
            if (job.data.idx === 0) {
              await job.updateData({ idx: 1, foo: 'baz' });
              throw new Error('error');
            }
          },
          {
            connection,
            prefix,
          },
        );
        // Attach the 'failed' listener before the workers become ready. The
        // child job already exists (added via the flow above), so an autorun
        // worker can claim and fail it as soon as it is ready — which, on
        // backends where each worker owns an independent connection, may happen
        // while we are still awaiting `waitUntilReady`. Registering the listener
        // first guarantees we observe that first failure.
        const failing = new Promise<void>(resolve => {
          childrenWorker.on('failed', async job => {
            await job?.retry('failed');
            resolve();
          });
        });

        await parentWorker.waitUntilReady();
        await childrenWorker.waitUntilReady();

        await failing;

        const completing = new Promise(resolve => {
          parentWorker.on('completed', resolve);
        });

        await completing;

        const childrenJobs = await queue.getJobCountByTypes('completed');
        expect(childrenJobs).toBe(1);

        await flow.close();
        await childrenWorker.close();
        await parentWorker.close();
        await cleanupQueue(parentQueueName);
      });
    });

    describe('when retrying a failed child with ignoreDependencyOnFailure', () => {
      it('should move the child back to the parent dependencies', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            {
              name,
              data: { foo: 'bar' },
              queueName,
              opts: { ignoreDependencyOnFailure: true, attempts: 1 },
            },
          ],
        });

        const childrenWorker = new Worker(
          queueName,
          async () => {
            throw new Error('error');
          },
          {
            connection,
            prefix,
          },
        );
        const failing = new Promise<void>(resolve => {
          childrenWorker.once('failed', () => resolve());
        });

        await childrenWorker.waitUntilReady();
        await failing;
        await childrenWorker.close();

        const childJob = await queue.getJob(tree.children![0].job.id!);

        // This used to throw a WRONGTYPE error because the failed child was
        // stored in the parent's :failed hash but reprocessJob tried to ZREM it.
        await childJob!.retry('failed');

        const state = await childJob!.getState();
        expect(state).toBe('waiting');

        const { ignored, unprocessed } = await tree.job.getDependenciesCount({
          ignored: true,
          unprocessed: true,
        });
        expect(ignored).toBe(0);
        expect(unprocessed).toBe(1);

        await flow.close();
        await cleanupQueue(parentQueueName);
      });
    });

    describe('when retrying a failed child with continueParentOnFailure', () => {
      it('should move the child back to the parent dependencies', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            {
              name,
              data: { foo: 'bar' },
              queueName,
              opts: { continueParentOnFailure: true, attempts: 1 },
            },
          ],
        });

        const childrenWorker = new Worker(
          queueName,
          async () => {
            throw new Error('error');
          },
          {
            connection,
            prefix,
          },
        );
        const failing = new Promise<void>(resolve => {
          childrenWorker.once('failed', () => resolve());
        });

        await childrenWorker.waitUntilReady();
        await failing;
        await childrenWorker.close();

        const childJob = await queue.getJob(tree.children![0].job.id!);

        // This used to throw a WRONGTYPE error because the failed child was
        // stored in the parent's :failed hash but reprocessJob tried to ZREM it.
        await childJob!.retry('failed');

        const state = await childJob!.getState();
        expect(state).toBe('waiting');

        const { unprocessed } = await tree.job.getDependenciesCount({
          unprocessed: true,
        });
        expect(unprocessed).toBe(1);

        await flow.close();
        await cleanupQueue(parentQueueName);
      });
    });

    describe('when retrying a completed child', () => {
      it('should update parent dependencies reference', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const flow = new FlowProducer({ connection, prefix });
        await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            { name, data: { idx: 0 }, queueName },
            { name, data: { idx: 1 }, queueName },
          ],
        });

        const parentWorker = new Worker(parentQueueName, async job => {}, {
          connection,
          prefix,
        });
        const childrenWorker = new Worker(
          queueName,
          async job => {
            await job.updateData({ idx: job.data.idx + 2 });
            await delay(200);
          },
          {
            connection,
            prefix,
          },
        );
        await parentWorker.waitUntilReady();
        await childrenWorker.waitUntilReady();

        const childCompletion = new Promise<void>(resolve => {
          childrenWorker.on('completed', async job => {
            if (job?.data.idx === 2) {
              await job?.retry('completed');
              resolve();
            }
          });
        });

        await childCompletion;

        const completing = new Promise(resolve => {
          parentWorker.on('completed', resolve);
        });

        await completing;

        const childrenJobs = await queue.getJobCountByTypes('completed');
        expect(childrenJobs).toBe(2);

        await flow.close();
        await childrenWorker.close();
        await parentWorker.close();
        await cleanupQueue(parentQueueName);
      });
    });

    describe('when retrying a failed child with ignoreDependencyOnFailure using queue.retryJobs', () => {
      it('should move the child back to the parent dependencies', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            {
              name,
              data: { foo: 'bar' },
              queueName,
              opts: { ignoreDependencyOnFailure: true, attempts: 1 },
            },
          ],
        });

        const childrenWorker = new Worker(
          queueName,
          async () => {
            throw new Error('error');
          },
          {
            connection,
            prefix,
          },
        );
        const failing = new Promise<void>(resolve => {
          childrenWorker.once('failed', () => resolve());
        });

        await childrenWorker.waitUntilReady();
        await failing;
        await childrenWorker.close();

        await queue.retryJobs({ state: 'failed' });

        const state = await tree.children![0].job.getState();
        expect(state).toBe('waiting');

        const { ignored, unprocessed } = await tree.job.getDependenciesCount({
          ignored: true,
          unprocessed: true,
        });
        expect(ignored).toBe(0);
        expect(unprocessed).toBe(1);

        await flow.close();
        await cleanupQueue(parentQueueName);
      });
    });

    describe('when retrying completed children using queue.retryJobs', () => {
      it('should move the children back to the parent dependencies', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            { name, data: { idx: 0 }, queueName },
            { name, data: { idx: 1 }, queueName },
          ],
        });

        let completedCount = 0;
        const childrenWorker = new Worker(queueName, async () => {}, {
          connection,
          prefix,
        });
        const completing = new Promise<void>(resolve => {
          childrenWorker.on('completed', () => {
            completedCount++;
            if (completedCount === 2) {
              resolve();
            }
          });
        });

        await childrenWorker.waitUntilReady();
        await completing;
        await childrenWorker.close();

        await queue.retryJobs({ state: 'completed' });

        const { processed, unprocessed } = await tree.job.getDependenciesCount({
          processed: true,
          unprocessed: true,
        });
        expect(processed).toBe(0);
        expect(unprocessed).toBe(2);

        await flow.close();
        await cleanupQueue(parentQueueName);
      });
    });

    describe('when retrying a failed child with failParentOnFailure', () => {
      // Regression tests for the deferred-failure (`defa`) bug: when a child
      // with `failParentOnFailure` fails, the parent gets a `defa` field and is
      // moved to `wait`. Retrying the child must clear that stale deferred
      // failure once no failed child remains, otherwise the parent is failed
      // with `UnrecoverableError("child ... failed")` even though the retried
      // child succeeded.

      it('should clear the deferred failure so the parent is processed after the child succeeds', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const parentQueue = new Queue(parentQueueName, { connection, prefix });
        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            {
              name,
              data: { foo: 'bar' },
              queueName,
              opts: { failParentOnFailure: true, attempts: 1 },
            },
          ],
        });

        // Fail the child on its first attempt, succeed on the manual retry.
        const attempts = new Map<string, number>();
        const childrenWorker = new Worker(
          queueName,
          async job => {
            const n = (attempts.get(job.id!) ?? 0) + 1;
            attempts.set(job.id!, n);
            if (n === 1) {
              throw new Error('child failed');
            }
          },
          { connection, prefix },
        );

        const failing = new Promise<void>(resolve => {
          childrenWorker.once('failed', () => resolve());
        });

        await childrenWorker.waitUntilReady();
        await failing;

        // The deferred failure is recorded on the parent and the parent has
        // been promoted out of waiting-children into wait.
        const parentBeforeRetry = await parentQueue.getJob(tree.job.id!);
        expect(await parentBeforeRetry!.getState()).toBe('waiting');
        expect(parentBeforeRetry!.deferredFailure).toBe(
          `child ${qualify(queue, queueName)}:${tree.children![0].job.id} failed`,
        );

        const childJob = await queue.getJob(tree.children![0].job.id!);
        const childCompleted = new Promise<void>(resolve => {
          childrenWorker.on('completed', job => {
            if (job?.id === tree.children![0].job.id) {
              resolve();
            }
          });
        });

        await childJob!.retry('failed');
        await childCompleted;
        await childrenWorker.close();

        // The deferred failure must have been cleared by the retry.
        const parentAfterRetry = await parentQueue.getJob(tree.job.id!);
        expect(parentAfterRetry!.deferredFailure).toBeFalsy();

        // Now the parent must run to completion. Register the outcome listeners
        // before the worker starts so we do not miss the event for a parent
        // that is already in the wait state.
        let parentProcessed = false;
        const parentWorker = new Worker(
          parentQueueName,
          async () => {
            parentProcessed = true;
          },
          { connection, prefix },
        );
        const parentOutcome = new Promise<string>(resolve => {
          parentWorker.once('completed', () => resolve('completed'));
          parentWorker.once('failed', () => resolve('failed'));
        });
        await parentWorker.waitUntilReady();

        expect(await parentOutcome).toBe('completed');
        expect(parentProcessed).toBe(true);
        const parentFinal = await parentQueue.getJob(tree.job.id!);
        expect(await parentFinal!.getState()).toBe('completed');

        const { processed, unprocessed } = await tree.job.getDependenciesCount({
          processed: true,
          unprocessed: true,
        });
        expect(processed).toBe(1);
        expect(unprocessed).toBe(0);

        await flow.close();
        await parentWorker.close();
        await parentQueue.close();
        await cleanupQueue(parentQueueName);
      });

      it('should keep the parent failing when another failParentOnFailure child is still failed', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const parentQueue = new Queue(parentQueueName, { connection, prefix });
        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            {
              name,
              data: { idx: 0 },
              queueName,
              opts: { failParentOnFailure: true, attempts: 1 },
            },
            {
              name,
              data: { idx: 1 },
              queueName,
              opts: { failParentOnFailure: true, attempts: 1 },
            },
          ],
        });

        const attempts = new Map<string, number>();
        const childrenWorker = new Worker(
          queueName,
          async job => {
            const n = (attempts.get(job.id!) ?? 0) + 1;
            attempts.set(job.id!, n);
            if (n === 1) {
              throw new Error('child failed');
            }
          },
          { connection, prefix },
        );

        let failedCount = 0;
        const bothFailed = new Promise<void>(resolve => {
          childrenWorker.on('failed', () => {
            failedCount++;
            if (failedCount === 2) {
              resolve();
            }
          });
        });

        await childrenWorker.waitUntilReady();
        await bothFailed;

        // Retry only the first child; the second remains failed.
        const childA = await queue.getJob(tree.children![0].job.id!);
        const childCompleted = new Promise<void>(resolve => {
          childrenWorker.on('completed', job => {
            if (job?.id === tree.children![0].job.id) {
              resolve();
            }
          });
        });

        await childA!.retry('failed');
        await childCompleted;
        await childrenWorker.close();

        // The deferred failure must NOT be cleared while a sibling is still
        // failed, so the parent must still fail and never run.
        const parentAfterRetry = await parentQueue.getJob(tree.job.id!);
        expect(parentAfterRetry!.deferredFailure).toBeTruthy();

        let parentProcessed = false;
        const parentWorker = new Worker(
          parentQueueName,
          async () => {
            parentProcessed = true;
          },
          { connection, prefix },
        );
        const parentOutcome = new Promise<string>(resolve => {
          parentWorker.once('failed', () => resolve('failed'));
          parentWorker.once('completed', () => resolve('completed'));
        });
        await parentWorker.waitUntilReady();

        expect(await parentOutcome).toBe('failed');
        expect(parentProcessed).toBe(false);
        const parentFinal = await parentQueue.getJob(tree.job.id!);
        expect(await parentFinal!.getState()).toBe('failed');

        // The still-failed child is tracked as a failed dependency.
        const { failed } = await tree.job.getDependenciesCount({
          failed: true,
        });
        expect(failed).toBe(1);

        await flow.close();
        await parentWorker.close();
        await parentQueue.close();
        await cleanupQueue(parentQueueName);
      });

      it('should clear the deferred failure when all failed children are retried and succeed', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const parentQueue = new Queue(parentQueueName, { connection, prefix });
        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            {
              name,
              data: { idx: 0 },
              queueName,
              opts: { failParentOnFailure: true, attempts: 1 },
            },
            {
              name,
              data: { idx: 1 },
              queueName,
              opts: { failParentOnFailure: true, attempts: 1 },
            },
          ],
        });

        const attempts = new Map<string, number>();
        const childrenWorker = new Worker(
          queueName,
          async job => {
            const n = (attempts.get(job.id!) ?? 0) + 1;
            attempts.set(job.id!, n);
            if (n === 1) {
              throw new Error('child failed');
            }
          },
          { connection, prefix },
        );

        let failedCount = 0;
        const bothFailed = new Promise<void>(resolve => {
          childrenWorker.on('failed', () => {
            failedCount++;
            if (failedCount === 2) {
              resolve();
            }
          });
        });

        await childrenWorker.waitUntilReady();
        await bothFailed;

        // Retry both children.
        const childA = await queue.getJob(tree.children![0].job.id!);
        const childB = await queue.getJob(tree.children![1].job.id!);
        let completedCount = 0;
        const bothCompleted = new Promise<void>(resolve => {
          childrenWorker.on('completed', () => {
            completedCount++;
            if (completedCount === 2) {
              resolve();
            }
          });
        });

        await childA!.retry('failed');
        await childB!.retry('failed');
        await bothCompleted;
        await childrenWorker.close();

        // Both children are healthy now, so the deferred failure must be gone.
        const parentAfterRetry = await parentQueue.getJob(tree.job.id!);
        expect(parentAfterRetry!.deferredFailure).toBeFalsy();

        let parentProcessed = false;
        const parentWorker = new Worker(
          parentQueueName,
          async () => {
            parentProcessed = true;
          },
          { connection, prefix },
        );
        const parentOutcome = new Promise<string>(resolve => {
          parentWorker.once('completed', () => resolve('completed'));
          parentWorker.once('failed', () => resolve('failed'));
        });
        await parentWorker.waitUntilReady();

        expect(await parentOutcome).toBe('completed');
        expect(parentProcessed).toBe(true);

        const { processed, unprocessed } = await tree.job.getDependenciesCount({
          processed: true,
          unprocessed: true,
        });
        expect(processed).toBe(2);
        expect(unprocessed).toBe(0);

        await flow.close();
        await parentWorker.close();
        await parentQueue.close();
        await cleanupQueue(parentQueueName);
      });

      it('should clear the deferred failure when retrying via queue.retryJobs', async () => {
        const parentQueueName = `parent-queue-${randomUUID()}`;
        const name = 'child-job';

        const parentQueue = new Queue(parentQueueName, { connection, prefix });
        const flow = new FlowProducer({ connection, prefix });
        const tree = await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          data: {},
          children: [
            {
              name,
              data: { foo: 'bar' },
              queueName,
              opts: { failParentOnFailure: true, attempts: 1 },
            },
          ],
        });

        const attempts = new Map<string, number>();
        const childrenWorker = new Worker(
          queueName,
          async job => {
            const n = (attempts.get(job.id!) ?? 0) + 1;
            attempts.set(job.id!, n);
            if (n === 1) {
              throw new Error('child failed');
            }
          },
          { connection, prefix },
        );

        const failing = new Promise<void>(resolve => {
          childrenWorker.once('failed', () => resolve());
        });

        await childrenWorker.waitUntilReady();
        await failing;

        // Retry the failed child through the bulk moveJobsToWait path.
        const childCompleted = new Promise<void>(resolve => {
          childrenWorker.on('completed', job => {
            if (job?.id === tree.children![0].job.id) {
              resolve();
            }
          });
        });

        await queue.retryJobs({ state: 'failed' });
        await childCompleted;
        await childrenWorker.close();

        const parentAfterRetry = await parentQueue.getJob(tree.job.id!);
        expect(parentAfterRetry!.deferredFailure).toBeFalsy();

        let parentProcessed = false;
        const parentWorker = new Worker(
          parentQueueName,
          async () => {
            parentProcessed = true;
          },
          { connection, prefix },
        );
        const parentOutcome = new Promise<string>(resolve => {
          parentWorker.once('completed', () => resolve('completed'));
          parentWorker.once('failed', () => resolve('failed'));
        });
        await parentWorker.waitUntilReady();

        expect(await parentOutcome).toBe('completed');
        expect(parentProcessed).toBe(true);

        await flow.close();
        await parentWorker.close();
        await parentQueue.close();
        await cleanupQueue(parentQueueName);
      });

      describe('when the retried child has not finished yet', () => {
        // Children are moved by hand, so that every transition happens exactly
        // when the test needs it.
        const setup = async (
          childrenOpts: Record<string, any>[],
          parentOpts: Record<string, any> = {},
        ) => {
          const token = 'child-token';
          const parentQueueName = `parent-queue-${randomUUID()}`;
          const parentQueue = new Queue(parentQueueName, {
            connection,
            prefix,
          });
          const flow = new FlowProducer({ connection, prefix });
          const childrenWorker = new Worker(queueName, null, {
            connection,
            prefix,
          });
          const { job: parent, children } = await flow.add({
            name: 'parent-job',
            queueName: parentQueueName,
            data: {},
            opts: parentOpts,
            children: childrenOpts.map(opts => ({
              name: 'child-job',
              data: {},
              queueName,
              opts,
            })),
          });
          const ids = children!.map(child => child.job.id!);
          const active = new Map<string, Job>();
          const start = async (index: number) => {
            while (!active.has(ids[index])) {
              const job = (await childrenWorker.getNextJob(token, {
                block: false,
              })) as Job;
              expect(job).toBeTruthy();
              active.set(job.id!, job);
            }
            return active.get(ids[index])!;
          };
          const take = async (index: number) => {
            const job = await start(index);
            active.delete(ids[index]);
            return job;
          };

          const workers: Worker[] = [];
          const errors: Error[] = [];
          const processed: string[] = [];

          return {
            parent,
            parentQueue,
            parentQueueName,
            errors,
            start,
            fail: async (index: number) =>
              (await take(index)).moveToFailed(new Error('error'), token),
            complete: async (index: number) =>
              (await take(index)).moveToCompleted('ok', token, false),
            retry: async (index: number) =>
              (await queue.getJob(ids[index]))!.retry('failed'),
            deferredFailure: async () =>
              (await parentQueue.getJob(parent.id!))!.deferredFailure,
            dependencies: () => parent.getDependenciesCount(),
            timesProcessed: () =>
              processed.filter(id => id === parent.id).length,
            startParentWorkers: async (count: number) => {
              for (let i = 0; i < count; i++) {
                const worker = new Worker(
                  parentQueueName,
                  async job => {
                    processed.push(job.id!);
                  },
                  { connection, prefix },
                );
                worker.on('error', error => errors.push(error));
                workers.push(worker);
                await worker.waitUntilReady();
              }
            },
            // Once a job added later is completed, and nothing is active, the
            // workers had their chance to pick up the parent.
            drainParentQueue: async () => {
              const job = await parentQueue.add('last', {}, { priority: 100 });
              await vi.waitFor(
                async () => {
                  expect(await job.getState()).toBe('completed');
                  expect(await parentQueue.getActiveCount()).toBe(0);
                },
                { timeout: 5000 },
              );
            },
            close: async () => {
              await Promise.all(workers.map(worker => worker.close()));
              await childrenWorker.close();
              await flow.close();
              await parentQueue.close();
              await cleanupQueue(parentQueueName);
            },
          };
        };

        it.each([
          ['waiting', {}],
          ['prioritized', { priority: 5 }],
          ['delayed', { delay: 100 }],
        ])(
          'should not process a %s parent until the child completes',
          async (state, parentOpts) => {
            const flow = await setup(
              [{ failParentOnFailure: true }],
              parentOpts,
            );

            await flow.fail(0);
            expect(await flow.parent.getState()).toBe(state);

            await flow.retry(0);
            await flow.start(0);
            expect(await flow.parent.getState()).toBe('waiting-children');
            expect(await flow.deferredFailure()).toBeFalsy();
            expect(
              await flow.parentQueue.getJobCountByTypes(
                'wait',
                'prioritized',
                'delayed',
              ),
            ).toBe(0);

            await flow.startParentWorkers(3);
            await flow.drainParentQueue();
            expect(flow.timesProcessed()).toBe(0);
            expect(await flow.parent.getState()).toBe('waiting-children');

            await flow.complete(0);
            await vi.waitFor(
              async () =>
                expect(await flow.parent.getState()).toBe('completed'),
              { timeout: 5000 },
            );
            await flow.drainParentQueue();
            expect(flow.timesProcessed()).toBe(1);
            expect(flow.errors).toEqual([]);

            await flow.close();
          },
        );

        it('should move the parent back to waiting-children using queue.retryJobs', async () => {
          const flow = await setup([
            { failParentOnFailure: true },
            { failParentOnFailure: true },
          ]);

          await flow.fail(0);
          await flow.fail(1);
          await queue.retryJobs({ state: 'failed' });

          expect(await flow.parent.getState()).toBe('waiting-children');
          expect(await flow.deferredFailure()).toBeFalsy();
          expect(await flow.dependencies()).toMatchObject({
            failed: 0,
            unprocessed: 2,
          });

          await flow.complete(0);
          expect(await flow.parent.getState()).toBe('waiting-children');
          await flow.complete(1);
          expect(await flow.parent.getState()).toBe('waiting');

          await flow.close();
        });

        it('should fail the parent again, and enqueue it once, when the child keeps failing', async () => {
          const flow = await setup([{ failParentOnFailure: true }]);

          for (let i = 0; i < 3; i++) {
            await flow.fail(0);
            expect(await flow.parent.getState()).toBe('waiting');
            expect(await flow.deferredFailure()).toBeTruthy();
            expect(await flow.parentQueue.getWaitingCount()).toBe(1);

            await flow.retry(0);
            expect(await flow.parent.getState()).toBe('waiting-children');
            expect(await flow.parentQueue.getWaitingCount()).toBe(0);
          }

          await flow.complete(0);
          expect(await flow.parentQueue.getWaitingCount()).toBe(1);

          await flow.startParentWorkers(1);
          await flow.drainParentQueue();
          expect(flow.timesProcessed()).toBe(1);
          expect(await flow.parent.getState()).toBe('completed');

          await flow.close();
        });

        it.each([
          ['first', [0, 1]],
          ['last', [1, 0]],
        ])(
          'should wait for an ignored child too when the failing child is retried %s',
          async (_, order) => {
            const flow = await setup([
              { failParentOnFailure: true },
              { ignoreDependencyOnFailure: true },
              { removeDependencyOnFailure: true },
            ]);

            await flow.fail(0);
            await flow.fail(1);
            await flow.fail(2);

            for (const index of order) {
              const isFailing = (await flow.dependencies()).failed === 1;
              expect(!!(await flow.deferredFailure())).toBe(isFailing);
              await flow.retry(index);
            }

            expect(await flow.parent.getState()).toBe('waiting-children');
            expect(await flow.deferredFailure()).toBeFalsy();
            expect(await flow.dependencies()).toMatchObject({
              failed: 0,
              ignored: 0,
              unprocessed: 2,
            });

            await flow.complete(0);
            expect(await flow.parent.getState()).toBe('waiting-children');
            await flow.complete(1);
            expect(await flow.parent.getState()).toBe('waiting');

            await flow.close();
          },
        );

        it('should keep the parent released by a failed child with continueParentOnFailure', async () => {
          const flow = await setup([
            { failParentOnFailure: true },
            { continueParentOnFailure: true },
            {},
          ]);

          await flow.fail(0);
          await flow.fail(1);
          await flow.retry(0);

          expect(await flow.deferredFailure()).toBeFalsy();
          expect(await flow.parent.getState()).toBe('waiting');
          expect(await flow.parentQueue.getWaitingCount()).toBe(1);
          expect(await flow.dependencies()).toMatchObject({
            failed: 0,
            ignored: 1,
            unprocessed: 2,
          });

          await flow.close();
        });

        it('should not revive a parent that has already failed', async () => {
          const flow = await setup([{ failParentOnFailure: true }]);

          await flow.fail(0);
          await flow.startParentWorkers(1);
          await vi.waitFor(
            async () => expect(await flow.parent.getState()).toBe('failed'),
            { timeout: 5000 },
          );

          await flow.retry(0);
          expect(await flow.parent.getState()).toBe('failed');
          await flow.complete(0);
          await flow.drainParentQueue();

          expect(await flow.parent.getState()).toBe('failed');
          expect(flow.timesProcessed()).toBe(0);

          await flow.close();
        });

        it('should keep an active parent active and let it wait for the child', async () => {
          // The first child makes the parent start while the second is pending.
          const flow = await setup([
            { continueParentOnFailure: true },
            { failParentOnFailure: true },
          ]);
          const token = 'parent-token';
          const parentWorker = new Worker(flow.parentQueueName, null, {
            connection,
            prefix,
          });

          await flow.fail(0);
          const activeParent = (await parentWorker.getNextJob(token)) as Job;
          expect(activeParent.id).toBe(flow.parent.id);

          await flow.fail(1);
          expect(await flow.deferredFailure()).toBeTruthy();

          await flow.retry(1);
          expect(await flow.parent.getState()).toBe('active');
          expect(await flow.deferredFailure()).toBeFalsy();

          // Still owns the lock
          expect(await activeParent.moveToWaitingChildren(token)).toBe(true);
          expect(await flow.parent.getState()).toBe('waiting-children');

          await flow.complete(1);
          const nextParent = (await parentWorker.getNextJob(token)) as Job;
          expect(nextParent.deferredFailure).toBeFalsy();
          await nextParent.moveToCompleted('ok', token, false);
          expect(await flow.parent.getState()).toBe('completed');

          await parentWorker.close();
          await flow.close();
        });

        it('should keep a deferred failure that was not caused by a child', async () => {
          const flow = await setup([{ failParentOnFailure: true }]);
          const stalledReason = 'job stalled more than allowable limit';

          await flow.fail(0);
          const client = await getRedisClient(flow.parentQueue);
          await client.hset(flow.parentQueue.toKey(flow.parent.id!), {
            defa: stalledReason,
          });
          await flow.retry(0);

          expect(await flow.deferredFailure()).toBe(stalledReason);
          expect(await flow.parent.getState()).toBe('waiting');

          await flow.close();
        });
      });
    });
  });

  describe('when root parent job has deduplication option', () => {
    it('should reject deduplication when root node has children', async () => {
      const flow = new FlowProducer({ connection, prefix });

      await expect(
        flow.add({
          name: 'root',
          queueName,
          opts: {
            deduplication: { id: 'dedup-root-with-children' },
          },
          children: [
            {
              name: 'child',
              queueName,
              data: { foo: 'bar' },
            },
          ],
        }),
      ).rejects.toThrow(
        'Deduplication options cannot be used on flow nodes with children',
      );

      await flow.close();
    });

    it('should reject deduplication on nested nodes with children', async () => {
      const flow = new FlowProducer({ connection, prefix });

      await expect(
        flow.add({
          name: 'root',
          queueName,
          children: [
            {
              name: 'child-parent',
              queueName,
              opts: {
                deduplication: { id: 'dedup-nested-with-children' },
              },
              children: [
                {
                  name: 'grandchild',
                  queueName,
                  data: { foo: 'bar' },
                },
              ],
            },
          ],
        }),
      ).rejects.toThrow(
        'Deduplication options cannot be used on flow nodes with children',
      );

      await flow.close();
    });

    it.each([
      { name: 'id only', deduplication: { id: 'dedup-defaults' } },
      {
        name: 'keepLastIfActive',
        deduplication: { id: 'dedup-defaults', keepLastIfActive: true },
      },
    ])(
      'should reject deduplication from queue default job options on nodes with children ($name)',
      async ({ deduplication }) => {
        const flow = new FlowProducer({ connection, prefix });
        const rootQueueName = `test-${randomUUID()}`;
        const rootQueue = new Queue(rootQueueName, { connection, prefix });

        try {
          for (const nested of [false, true]) {
            const node = {
              name: 'parent',
              queueName,
              children: [{ name: 'child', queueName: rootQueueName, data: {} }],
            };

            await expect(
              flow.add(
                nested
                  ? { name: 'root', queueName: rootQueueName, children: [node] }
                  : node,
                {
                  queuesOptions: {
                    [queueName]: { defaultJobOptions: { deduplication } },
                  },
                },
              ),
            ).rejects.toThrow(
              'Deduplication options cannot be used on flow nodes with children',
            );
          }

          expect(await queue.count()).toBe(0);
          expect(await queue.getWaitingChildrenCount()).toBe(0);
          expect(await rootQueue.count()).toBe(0);
          expect(await rootQueue.getWaitingChildrenCount()).toBe(0);
        } finally {
          await flow.close();
          await rootQueue.close();
          await cleanupQueue(rootQueueName);
        }
      },
    );

    it('should allow a node with children to unset the default deduplication of its queue', async () => {
      const flow = new FlowProducer({ connection, prefix });
      const childQueueName = `test-${randomUUID()}`;

      try {
        const { job } = await flow.add(
          {
            name: 'root',
            queueName,
            opts: { deduplication: undefined },
            children: [{ name: 'child', queueName: childQueueName, data: {} }],
          },
          {
            queuesOptions: {
              [queueName]: {
                defaultJobOptions: { deduplication: { id: 'dedup-defaults' } },
              },
            },
          },
        );

        expect(job.deduplicationId).toBeUndefined();
        expect(await job.getState()).toBe('waiting-children');
      } finally {
        await flow.close();
        await cleanupQueue(childQueueName);
      }
    });

    it('should return deduplicated root job id when flow has no children', async () => {
      const flow = new FlowProducer({ connection, prefix });
      const dedupId = 'dedup-root-without-children';

      const firstTree = await flow.add({
        name: 'root',
        data: { order: 1 },
        queueName,
        opts: {
          deduplication: { id: dedupId },
          delay: 1000,
        },
      });

      const secondTree = await flow.add({
        name: 'root',
        data: { order: 2 },
        queueName,
        opts: {
          deduplication: { id: dedupId },
          delay: 1000,
        },
      });

      expect(secondTree.job.id).toBe(firstTree.job.id);

      const deduplicationJobId = await queue.getDeduplicationJobId(dedupId);
      expect(deduplicationJobId).toBe(firstTree.job.id);

      await flow.close();
    });

    it('should return deduplicated ids from addBulk when roots share deduplication id', async () => {
      const flow = new FlowProducer({ connection, prefix });
      const dedupId = 'dedup-bulk-root';

      const [firstTree, secondTree] = await flow.addBulk([
        {
          name: 'root-1',
          data: { idx: 1 },
          queueName,
          opts: {
            deduplication: { id: dedupId },
            delay: 1000,
          },
        },
        {
          name: 'root-2',
          data: { idx: 2 },
          queueName,
          opts: {
            deduplication: { id: dedupId },
            delay: 1000,
          },
        },
      ]);

      expect(secondTree.job.id).toBe(firstTree.job.id);
      const deduplicationJobId = await queue.getDeduplicationJobId(dedupId);
      expect(deduplicationJobId).toBe(firstTree.job.id);

      await flow.close();
    });

    it('should return same deduplicated id for concurrent add calls', async () => {
      const flow = new FlowProducer({ connection, prefix });
      const dedupId = 'dedup-concurrent-root';
      const numberOfCalls = 8;

      const trees = await Promise.all(
        [...Array(numberOfCalls)].map((_, index) =>
          flow.add({
            name: `root-${index}`,
            data: { index },
            queueName,
            opts: {
              deduplication: { id: dedupId },
              delay: 1000,
            },
          }),
        ),
      );

      const uniqueIds = new Set(trees.map(tree => tree.job.id));
      expect(uniqueIds.size).toBe(1);

      await flow.close();
    });

    it('should not corrupt id mapping for successful jobs when some addBulk commands fail', async () => {
      const flow = new FlowProducer({ connection, prefix });

      const trees = await flow.addBulk([
        {
          name: 'valid-root',
          data: {},
          queueName,
          opts: {
            deduplication: { id: 'dedup-valid-on-partial-failure' },
            delay: 1000,
          },
        },
        {
          name: 'invalid-root',
          data: {},
          queueName,
          opts: {
            parent: {
              id: 'missing-parent',
              queue: `${qualify(queue, queueName)}`,
            },
          },
        },
      ]);

      const [validTree, invalidTree] = trees;
      const validJob = await queue.getJob(validTree.job.id);
      const invalidJob = await queue.getJob(invalidTree.job.id);

      expect(validJob).toBeDefined();
      expect(invalidJob).toBeUndefined();

      await flow.close();
    });
  });

  describe('when child flow node has keepLastIfActive deduplication', () => {
    it('should reject the flow before adding a deferred child', async () => {
      const flow = new FlowProducer({ connection, prefix });

      await expect(
        flow.add({
          name: 'root',
          queueName,
          children: [
            {
              name: 'child',
              queueName,
              opts: {
                deduplication: {
                  id: 'deferred-flow-child',
                  keepLastIfActive: true,
                },
              },
            },
          ],
        }),
      ).rejects.toThrow(
        'keepLastIfActive deduplication cannot be used on flow nodes with a parent',
      );

      await flow.close();
    });
  });

  describe('when add is called with a non-existing parent', () => {
    it('throws an error instead of silently dropping the job', async () => {
      const flow = new FlowProducer({ connection, prefix });
      const missingParentId = `missing-parent-${randomUUID()}`;
      const parentKey = `${qualify(queue, queueName)}:${missingParentId}`;

      await expect(
        flow.add({
          name: 'orphan-child',
          queueName,
          data: { foo: 'bar' },
          opts: {
            parent: {
              id: missingParentId,
              queue: `${qualify(queue, queueName)}`,
            },
            jobId: 'orphan-child-id',
          },
        }),
      ).rejects.toThrow(`Missing key for parent job ${parentKey}. addJob`);

      // The job should NOT have been added to Redis.
      const orphanJob = await queue.getJob('orphan-child-id');
      expect(orphanJob).toBeUndefined();

      await flow.close();
    });
  });
});
