import { pathToFileURL } from 'node:url';
import { default as IORedis } from 'ioredis';
import { after } from './utils/lodash';
import { EventEmitter } from 'node:events';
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

import {
  Child,
  FlowProducer,
  Job,
  Queue,
  QueueEvents,
  UNRECOVERABLE_ERROR,
  Worker,
} from '../src/classes';
import sandbox from '../src/classes/sandbox';
import { ChildCommand, ParentCommand } from '../src/enums';

import {
  delay,
  errorToJSON,
  randomUUID,
  removeAllQueueData,
} from '../src/utils';
import { existsSync, unlinkSync, writeFileSync } from 'node:fs';
const { stdout, stderr } = require('test-console');

describe('Sandboxed process using child processes', () => {
  sandboxProcessTests();

  describe('custom cases', () => {
    const redisHost = process.env.REDIS_HOST || 'localhost';
    const prefix = process.env.BULLMQ_TEST_PREFIX || 'bull';
    let queue: Queue;
    let queueEvents: QueueEvents;
    let queueName: string;

    let connection: IORedis;
    beforeAll(async () => {
      connection = new IORedis(redisHost, { maxRetriesPerRequest: null });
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
      await removeAllQueueData(new IORedis(), queueName);
    });

    afterAll(async function () {
      await connection.quit();
    });

    it('should handle non-BullMQ messages during child initialization', async function () {
      const mainFile =
        __dirname + '/fixtures/fixture_main_non_bullmq_messages.js';
      const processFile = __dirname + '/fixtures/fixture_processor_simple.js';

      const child = new Child(mainFile, processFile, {
        useWorkerThreads: false,
      });

      // This should complete successfully even though non-BullMQ messages
      // are sent before the InitCompleted message
      await child.init();

      expect(child.exitCode).to.be.null;
      expect(child.killed).to.be.false;

      await child.kill();
    });

    it('should allow to pass workerForkOptions', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads: false,
        workerForkOptions: {
          serialization: 'advanced',
        },
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job, value: any) => {
          try {
            expect(job.returnvalue).toEqual(42);
            expect(job.data).toEqual({ foo: 'bar' });
            expect(value).toEqual(42);
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].free[processFile]).toHaveLength(1);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('test', { foo: 'bar' });

      await completing;

      await worker.close();
    });

    it('should allow to pass workerForkOptions with timeout', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor.js';

      // Note that this timeout will not kill the child process immediately, but
      // will wait for the child process to resolve all its promises before killing it.
      // Therefore the job will not be "cancelled" but will be completed.
      const workerForkOptions = {
        timeout: 1000,
      } as any;
      const worker = new Worker(queueName, processFile, {
        autorun: false,
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads: false,
        workerForkOptions,
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job, error) => {
          try {
            const retainedChild = Object.values(
              worker['childPool'].retained,
            )[0];
            expect(retainedChild).toBeUndefined();
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await delay(500);

      await queue.add('test', { foo: 'bar' });

      worker.run();

      await delay(600);

      await completing;

      await worker.close();
    });
  });
});

describe('Sandboxed process using worker threads', () => {
  sandboxProcessTests({ useWorkerThreads: true });

  describe('custom cases', () => {
    const redisHost = process.env.REDIS_HOST || 'localhost';
    const prefix = process.env.BULLMQ_TEST_PREFIX || 'bull';
    let queue: Queue;
    let queueEvents: QueueEvents;
    let queueName: string;

    let connection: IORedis;
    beforeAll(async () => {
      connection = new IORedis(redisHost, { maxRetriesPerRequest: null });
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
      await removeAllQueueData(new IORedis(), queueName);
    });

    afterAll(async function () {
      await connection.quit();
    });

    it('should allow to pass workerThreadsOptions', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads: true,
        workerThreadsOptions: {
          resourceLimits: {
            maxOldGenerationSizeMb: 20,
          },
        },
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job, value: any) => {
          try {
            expect(job.returnvalue).toEqual(42);
            expect(job.data).toEqual({ foo: 'bar' });
            expect(value).toEqual(42);
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].free[processFile]).toHaveLength(1);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('test', { foo: 'bar' });

      await completing;

      await worker.close();
    });
  });
});

describe('Sandbox error message handling', () => {
  // A child that refuses a Start (e.g. 'cannot start a not idling child
  // process') reports the reason via ParentCommand.Error, whose payload is
  // carried under the `err` key — unlike ParentCommand.Failed which uses
  // `value`. The sandbox message handler must read from either key so the
  // reason is never lost as an empty-message error. This guards the
  // `msg.value ?? msg.err` fix independently of the child lifecycle, since the
  // refusal path is otherwise hard to reach once init-failed children exit.
  it('preserves error message when child reports via ParentCommand.Error', async () => {
    const reason = 'cannot start a not idling child process';

    const fakeChild: any = new EventEmitter();
    fakeChild.exitCode = null;
    fakeChild.signalCode = null;
    fakeChild.processFile = 'fake-process-file';
    fakeChild.pid = 1;
    fakeChild.send = () => {
      // Simulate the child refusing the Start command and reporting the reason
      // under `err` (ParentCommand.Error), not `value` (ParentCommand.Failed).
      queueMicrotask(() => {
        fakeChild.emit('message', {
          cmd: ParentCommand.Error,
          err: errorToJSON(new Error(reason)),
        });
      });
    };

    const fakeChildPool: any = {
      retain: async () => fakeChild,
      release: () => {},
    };

    const processFn = sandbox('fake-process-file', fakeChildPool);
    const fakeJob: any = { asJSONSandbox: () => ({}) };

    await expect(processFn(fakeJob)).rejects.toThrow(reason);
  });
});

function sandboxProcessTests(
  { useWorkerThreads } = { useWorkerThreads: false },
) {
  describe('sandboxed process', () => {
    const redisHost = process.env.REDIS_HOST || 'localhost';
    const prefix = process.env.BULLMQ_TEST_PREFIX || 'bull';
    let queue: Queue;
    let queueEvents: QueueEvents;
    let queueName: string;

    let connection: IORedis;

    // Backend-agnostic qualified queue name: `bull:<name>` on Redis, bare
    // `<name>` on PostgreSQL. Derived from the child queue's own qualifiedName
    // so job/parent key assertions hold on any backend.
    const qualify = (name: string): string =>
      `${queue.qualifiedName.slice(
        0,
        queue.qualifiedName.length - queue.name.length,
      )}${name}`;

    beforeAll(async () => {
      connection = new IORedis(redisHost, { maxRetriesPerRequest: null });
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
      await removeAllQueueData(new IORedis(), queueName);
    });

    afterAll(async function () {
      await connection.quit();
    });

    it('should process and complete', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job, value: any) => {
          try {
            expect(job.returnvalue).toEqual(42);
            expect(job.data).toEqual({ foo: 'bar' });
            expect(value).toEqual(42);
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].free[processFile]).toHaveLength(1);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('test', { foo: 'bar' });

      await completing;

      await worker.close();
    });

    it('should process and complete when passing a URL', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor.js';
      const processUrl = pathToFileURL(processFile);

      const worker = new Worker(queueName, processUrl, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job, value: any) => {
          try {
            expect(job.returnvalue).toEqual(42);
            expect(job.data).toEqual({ foo: 'bar' });
            expect(value).toEqual(42);
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].free[processUrl.href]).toHaveLength(1);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('test', { foo: 'bar' });

      await completing;

      await worker.close();
    });

    it('should process and complete using esbuild compiled processor', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor_esbuild.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job, value: any) => {
          try {
            expect(job.returnvalue).toEqual(42);
            expect(job.data).toEqual({ foo: 'bar' });
            expect(value).toEqual(42);
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].free[processFile]).toHaveLength(1);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('test', { foo: 'bar' });

      await completing;

      await worker.close();
    });

    describe('when processor has more than 2 params', () => {
      it('should ignore extra params, process and complete', async () => {
        const processFile =
          __dirname + '/fixtures/fixture_processor_with_extra_param.js';

        const worker = new Worker(queueName, processFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const completing = new Promise<void>((resolve, reject) => {
          worker.on('completed', async (job: Job, value: any) => {
            try {
              expect(job.data).toEqual({ foo: 'bar' });
              expect(value).toEqual(42);
              expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
              expect(worker['childPool'].free[processFile]).toHaveLength(1);
              resolve();
            } catch (err) {
              reject(err);
            }
          });
        });

        await queue.add('test', { foo: 'bar' });

        await completing;

        await worker.close();
      });
    });

    describe('when processor file is .cjs (CommonJS)', () => {
      it('processes and completes', async () => {
        const processFile = __dirname + '/fixtures/fixture_processor.cjs';
        const worker = new Worker(queueName, processFile, {
          autorun: false,
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const completing = new Promise<void>((resolve, reject) => {
          worker.on('completed', async (job: Job, value: any) => {
            try {
              expect(job.data).toEqual({ foo: 'bar' });
              expect(value).toEqual(42);
              expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
              expect(worker['childPool'].free[processFile]).toHaveLength(1);
              resolve();
            } catch (err) {
              reject(err);
            }
          });
        });

        worker.run();

        await queue.add('foobar', { foo: 'bar' });

        await completing;
        await worker.close();
      });
    });

    describe('when processor file is .mjs (ESM)', () => {
      it('processes and completes', async () => {
        const processFile = __dirname + '/fixtures/fixture_processor.mjs';
        const worker = new Worker(queueName, processFile, {
          autorun: false,
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const completing = new Promise<void>((resolve, reject) => {
          worker.on('completed', async (job: Job, value: any) => {
            try {
              expect(job.data).toEqual({ foo: 'bar' });
              expect(value).toEqual(42);
              expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
              expect(worker['childPool'].free[processFile]).toHaveLength(1);
              resolve();
            } catch (err) {
              reject(err);
            }
          });
        });

        worker.run();

        await queue.add('foobar', { foo: 'bar' });

        await completing;
        await worker.close();
      });
    });

    describe('when there is an output from stdout', () => {
      it('uses the parent stdout', async () => {
        const processFile = __dirname + '/fixtures/fixture_processor_stdout.js';

        const worker = new Worker(queueName, processFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const completing = new Promise<void>(resolve => {
          worker.on('completed', async (job: Job, value: any) => {
            expect(job.data).toEqual({ foo: 'bar' });
            expect(value).toEqual(1);
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].free[processFile]).toHaveLength(1);
            resolve();
          });
        });
        const inspect = stdout.inspect();

        await queue.add('test', { foo: 'bar' });

        let output = '';
        inspect.on('data', (chunk: string) => {
          output += chunk;
        });

        await completing;
        inspect.restore();

        expect(output).toBe('message\n');

        await worker.close();
      });
    });

    describe('when there is an output from stderr', () => {
      it('uses the parent stderr', async () => {
        const processFile = __dirname + '/fixtures/fixture_processor_stderr.js';

        const worker = new Worker(queueName, processFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const completing = new Promise<void>(resolve => {
          worker.on('completed', async (job: Job, value: any) => {
            expect(job.data).toEqual({ foo: 'bar' });
            expect(value).toEqual(1);
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].free[processFile]).toHaveLength(1);
            resolve();
          });
        });
        const inspect = stderr.inspect();

        await queue.add('test', { foo: 'bar' });

        let output = '';
        inspect.on('data', (chunk: string) => {
          output += chunk;
        });

        await completing;
        inspect.restore();

        expect(output).toBe('error message\n');

        await worker.close();
      });
    });

    describe('when processor throws UnrecoverableError', () => {
      it('moves job to failed', async () => {
        // TODO: Move timeout to test options: { timeout: 6000 }

        const processFile =
          __dirname + '/fixtures/fixture_processor_unrecoverable.js';

        const worker = new Worker(queueName, processFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        await worker.waitUntilReady();

        const start = Date.now();
        const job = await queue.add(
          'test',
          { foo: 'bar' },
          {
            attempts: 5,
            backoff: 1000,
          },
        );

        await new Promise<void>((resolve, reject) => {
          worker.on(
            'failed',
            after(2, (job: Job, error) => {
              try {
                const elapse = Date.now() - start;
                expect(error.name).toEqual('UnrecoverableError');
                expect(error.message).toEqual(UNRECOVERABLE_ERROR);
                expect(elapse).toBeGreaterThan(1000);
                expect(job.attemptsMade).toEqual(2);
                resolve();
              } catch (err) {
                reject(err);
              }
            }),
          );
        });

        const state = await job.getState();

        expect(state).toBe('failed');

        await worker.close();
      });
    });

    it('should process with named processor', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor.js';
      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job, value: any) => {
          try {
            expect(job.data).toEqual({ foo: 'bar' });
            expect(value).toEqual(42);
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].free[processFile]).toHaveLength(1);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('foobar', { foo: 'bar' });

      await completing;
      await worker.close();
    });

    it('should process with concurrent processors', async () => {
      // TODO: Move timeout to test options: { timeout: 10000 }

      await Promise.all([
        queue.add('test', { foo: 'bar1' }),
        queue.add('test', { foo: 'bar2' }),
        queue.add('test', { foo: 'bar3' }),
        queue.add('test', { foo: 'bar4' }),
      ]);

      const processFile = __dirname + '/fixtures/fixture_processor_slow.js';
      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        concurrency: 4,
        drainDelay: 1,
        useWorkerThreads,
      });

      const completing = new Promise<void>((resolve, reject) => {
        const after4 = after(4, () => {
          expect(worker['childPool'].getAllFree().length).toEqual(4);
          resolve();
        });

        worker.on('completed', async (job: Job, value: any) => {
          try {
            expect(value).toEqual(42);
            expect(
              Object.keys(worker['childPool'].retained).length +
                worker['childPool'].getAllFree().length,
            ).toEqual(4);
            after4();
          } catch (err) {
            reject(err);
          }
        });
      });

      await completing;
      await worker.close();
    });

    it('should reuse process with single processors', async () => {
      // TODO: Move timeout to test options: { timeout: 20000 }

      const processFile = __dirname + '/fixtures/fixture_processor_slow.js';
      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        concurrency: 1,
        drainDelay: 1,
        useWorkerThreads,
      });

      await Promise.all([
        queue.add('1', { foo: 'bar1' }),
        queue.add('2', { foo: 'bar2' }),
        queue.add('3', { foo: 'bar3' }),
        queue.add('4', { foo: 'bar4' }),
      ]);

      const completing = new Promise<void>((resolve, reject) => {
        const after4 = after(4, async () => {
          expect(worker['childPool'].getAllFree().length).toEqual(1);
          resolve();
        });

        worker.on('completed', async (job: Job, value: any) => {
          try {
            expect(value).toEqual(42);
            expect(
              Object.keys(worker['childPool'].retained).length +
                worker['childPool'].getAllFree().length,
            ).toEqual(1);
            await after4();
          } catch (err) {
            reject(err);
          }
        });
      });

      await completing;
      await worker.close();
    });

    it('should process and update progress', async () => {
      const processFile =
        __dirname + '/fixtures/fixture_processor_update_progress.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const progresses: any[] = [];

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job, value: any) => {
          try {
            expect(job.data).toEqual({ foo: 'bar' });
            expect(value).toEqual(100);
            expect(job.progress).toEqual(100);
            expect(progresses).toEqual([10, 27, 78, 100]);
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].getAllFree()).toHaveLength(1);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      worker.on('progress', (job, progress) => {
        progresses.push(progress);
      });

      await queue.add('test', { foo: 'bar' });

      await completing;
      await worker.close();
    });

    it('should process and update data', async () => {
      const processFile =
        __dirname + '/fixtures/fixture_processor_update_data.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job, value: any) => {
          try {
            expect(job.data).toEqual({ foo: 'baz' });
            expect(value).toEqual('result');
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].getAllFree()).toHaveLength(1);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('test', { bar: 'foo' });

      await completing;
      await worker.close();
    });

    it('should process steps and complete', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor_steps.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job) => {
          try {
            expect(job.data).toEqual({
              step: 'FINISH',
              extraDataSecondStep: 'second data',
              extraDataFinishedStep: 'finish data',
            });
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('test', { step: 'INITIAL' });

      await completing;

      await worker.close();
    });

    it('can get children values by calling getChildrenValues', async () => {
      const childJobId = 'child-job-id';
      const childProcessFile =
        __dirname + '/fixtures/fixture_processor_get_children_values_child.js';
      const parentProcessFile =
        __dirname + '/fixtures/fixture_processor_get_children_values.js';
      const parentQueueName = `parent-queue-${randomUUID()}`;

      const parentWorker = new Worker(parentQueueName, parentProcessFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const childWorker = new Worker(queueName, childProcessFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const parentCompleting = new Promise<void>((resolve, reject) => {
        parentWorker.on('completed', async (job: Job, value: any) => {
          try {
            expect(value).toEqual({
              [`${qualify(queueName)}:${childJobId}`]: { childResult: 'bar' },
            });
            resolve();
          } catch (err) {
            await parentWorker.close();
            reject(err);
          }
        });

        parentWorker.on('failed', async (_, error: Error) => {
          await parentWorker.close();
          reject(error);
        });
      });

      const flow = new FlowProducer({ connection, prefix });
      await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        opts: { jobId: 'job-id' },
        children: [
          { name: 'child-job', queueName, opts: { jobId: childJobId } },
        ],
      });

      await parentCompleting;
      await parentWorker.close();
      await childWorker.close();
      await flow.close();
      await removeAllQueueData(new IORedis(redisHost), parentQueueName);
    });

    it('will fail job if calling getChildrenValues is too slow', async () => {
      // Mockup Job.getChildrenValues to be slow
      const getChildrenValues = Job.prototype.getChildrenValues;
      Job.prototype.getChildrenValues = async function () {
        await delay(50000);
        return getChildrenValues.call(this);
      };

      const childJobId = 'child-job-id';
      const childProcessFile =
        __dirname + '/fixtures/fixture_processor_get_children_values_child.js';
      const parentProcessFile =
        __dirname + '/fixtures/fixture_processor_get_children_values.js';
      const parentQueueName = `parent-queue-${randomUUID()}`;

      const parentWorker = new Worker(parentQueueName, parentProcessFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const childWorker = new Worker(queueName, childProcessFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const parentFailing = new Promise<void>((resolve, reject) => {
        parentWorker.on('failed', async (_, error: Error) => {
          try {
            expect(error.message).toEqual(
              'TimeoutError: getChildrenValues timed out in (500ms)',
            );
            resolve();
          } catch (err) {
            await parentWorker.close();
            reject(err);
          }
        });
      });

      const flow = new FlowProducer({ connection, prefix });
      await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        opts: { jobId: 'job-id' },
        children: [
          { name: 'child-job', queueName, opts: { jobId: childJobId } },
        ],
      });

      await parentFailing;
      await parentWorker.close();
      await childWorker.close();
      await flow.close();

      // Restore Job.getChildrenValues
      Job.prototype.getChildrenValues = getChildrenValues;
      await removeAllQueueData(new IORedis(redisHost), parentQueueName);
    });

    it('can get children failures by calling getIgnoredChildrenFailures', async () => {
      const childJobId = 'child-job-id';
      const childProcessFile =
        __dirname +
        '/fixtures/fixture_processor_get_children_failures_child.js';
      const parentProcessFile =
        __dirname + '/fixtures/fixture_processor_get_children_failures.js';
      const parentQueueName = `parent-queue-${randomUUID()}`;

      const parentWorker = new Worker(parentQueueName, parentProcessFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const childWorker = new Worker(queueName, childProcessFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const parentCompleting = new Promise<void>((resolve, reject) => {
        parentWorker.on('completed', async (job: Job, value: any) => {
          try {
            expect(value).toEqual({
              [`${qualify(queueName)}:${childJobId}`]: 'child error',
            });
            resolve();
          } catch (err) {
            await parentWorker.close();
            reject(err);
          }
        });

        parentWorker.on('failed', async (_, error: Error) => {
          await parentWorker.close();
          reject(error);
        });
      });

      const flow = new FlowProducer({ connection, prefix });
      await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        opts: { jobId: 'job-id' },
        children: [
          {
            name: 'child-job',
            queueName,
            opts: { jobId: childJobId, ignoreDependencyOnFailure: true },
          },
        ],
      });

      await parentCompleting;
      await parentWorker.close();
      await childWorker.close();
      await flow.close();
      await removeAllQueueData(new IORedis(redisHost), parentQueueName);
    });

    it('can get dependencies count by calling getDependenciesCount', async () => {
      const childJobId = 'child-job-id';
      const childProcessFile =
        __dirname +
        '/fixtures/fixture_processor_get_dependencies_count_child.js';
      const parentProcessFile =
        __dirname + '/fixtures/fixture_processor_get_dependencies_count.js';
      const parentQueueName = `parent-queue-${randomUUID()}`;

      const parentWorker = new Worker(parentQueueName, parentProcessFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const childWorker = new Worker(queueName, childProcessFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const parentCompleting = new Promise<void>((resolve, reject) => {
        parentWorker.on('completed', async (job: Job, value: any) => {
          try {
            expect(value).toHaveProperty('processed');
            resolve();
          } catch (err) {
            await parentWorker.close();
            reject(err);
          }
        });

        parentWorker.on('failed', async (_, error: Error) => {
          await parentWorker.close();
          reject(error);
        });
      });

      const flow = new FlowProducer({ connection, prefix });
      await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        opts: { jobId: 'job-id' },
        children: [
          { name: 'child-job', queueName, opts: { jobId: childJobId } },
        ],
      });

      await parentCompleting;
      await parentWorker.close();
      await childWorker.close();
      await flow.close();
      await removeAllQueueData(new IORedis(redisHost), parentQueueName);
    });

    it('will fail job if calling getDependenciesCount is too slow', async () => {
      const originalGetDependenciesCount = Job.prototype.getDependenciesCount;
      try {
        Job.prototype.getDependenciesCount = async function () {
          await delay(50000);
          return originalGetDependenciesCount.call(this);
        };

        const childJobId = 'child-job-id';
        const childProcessFile =
          __dirname +
          '/fixtures/fixture_processor_get_dependencies_count_child.js';
        const parentProcessFile =
          __dirname + '/fixtures/fixture_processor_get_dependencies_count.js';
        const parentQueueName = `parent-queue-${randomUUID()}`;

        const parentWorker = new Worker(parentQueueName, parentProcessFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const childWorker = new Worker(queueName, childProcessFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const parentFailing = new Promise<void>((resolve, reject) => {
          parentWorker.on('failed', async (_, error: Error) => {
            try {
              expect(error.message).toEqual(
                'TimeoutError: getDependenciesCount timed out in (500ms)',
              );
              resolve();
            } catch (err) {
              await parentWorker.close();
              reject(err);
            }
          });

          parentWorker.on('completed', async () => {
            await parentWorker.close();
            reject(
              new Error(
                'Expected parent job to fail with timeout, but it completed',
              ),
            );
          });
        });

        const flow = new FlowProducer({ connection, prefix });
        await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          opts: { jobId: 'job-id' },
          children: [
            { name: 'child-job', queueName, opts: { jobId: childJobId } },
          ],
        });

        await parentFailing;
        await parentWorker.close();
        await childWorker.close();
        await flow.close();
        await removeAllQueueData(new IORedis(redisHost), parentQueueName);
      } finally {
        Job.prototype.getDependenciesCount = originalGetDependenciesCount;
      }
    });

    it('can get dependencies by calling getDependencies', async () => {
      const childJobId = 'child-job-id';
      const childProcessFile =
        __dirname + '/fixtures/fixture_processor_get_dependencies_child.js';
      const parentProcessFile =
        __dirname + '/fixtures/fixture_processor_get_dependencies.js';
      const parentQueueName = `parent-queue-${randomUUID()}`;

      const parentWorker = new Worker(parentQueueName, parentProcessFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const childWorker = new Worker(queueName, childProcessFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const parentCompleting = new Promise<void>((resolve, reject) => {
        parentWorker.on('completed', async (job: Job, value: any) => {
          try {
            expect(value).toHaveProperty('processed');
            resolve();
          } catch (err) {
            await parentWorker.close();
            reject(err);
          }
        });

        parentWorker.on('failed', async (_, error: Error) => {
          await parentWorker.close();
          reject(error);
        });
      });

      const flow = new FlowProducer({ connection, prefix });
      await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        opts: { jobId: 'job-id' },
        children: [
          { name: 'child-job', queueName, opts: { jobId: childJobId } },
        ],
      });

      await parentCompleting;
      await parentWorker.close();
      await childWorker.close();
      await flow.close();
      await removeAllQueueData(new IORedis(redisHost), parentQueueName);
    });

    it('will fail job if calling getDependencies is too slow', async () => {
      const originalGetDependencies = Job.prototype.getDependencies;
      try {
        Job.prototype.getDependencies = async function () {
          await delay(50000);
          return originalGetDependencies.call(this);
        };

        const childJobId = 'child-job-id';
        const childProcessFile =
          __dirname + '/fixtures/fixture_processor_get_dependencies_child.js';
        const parentProcessFile =
          __dirname + '/fixtures/fixture_processor_get_dependencies.js';
        const parentQueueName = `parent-queue-${randomUUID()}`;

        const parentWorker = new Worker(parentQueueName, parentProcessFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const childWorker = new Worker(queueName, childProcessFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const parentFailing = new Promise<void>((resolve, reject) => {
          parentWorker.on('failed', async (_, error: Error) => {
            try {
              expect(error.message).toEqual(
                'TimeoutError: getDependencies timed out in (500ms)',
              );
              resolve();
            } catch (err) {
              await parentWorker.close();
              reject(err);
            }
          });

          parentWorker.on('completed', async () => {
            await parentWorker.close();
            reject(
              new Error(
                'Expected parent job to fail with timeout, but it completed',
              ),
            );
          });
        });

        const flow = new FlowProducer({ connection, prefix });
        await flow.add({
          name: 'parent-job',
          queueName: parentQueueName,
          opts: { jobId: 'job-id' },
          children: [
            { name: 'child-job', queueName, opts: { jobId: childJobId } },
          ],
        });

        await parentFailing;
        await parentWorker.close();
        await childWorker.close();
        await flow.close();
        await removeAllQueueData(new IORedis(redisHost), parentQueueName);
      } finally {
        Job.prototype.getDependencies = originalGetDependencies;
      }
    });

    it('should process and move to delayed', async () => {
      const processFile =
        __dirname + '/fixtures/fixture_processor_move_to_delayed.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const delaying = new Promise<void>((resolve, reject) => {
        queueEvents.on('delayed', async ({ delay }) => {
          try {
            expect(Number(delay)).to.be.lessThanOrEqual(Date.now() + 2500);
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(1);
            expect(worker['childPool'].getAllFree()).toHaveLength(0);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job) => {
          expect(job.data.bar).toBe('foo');
          resolve();
        });
      });

      const job = await queue.add('test', { bar: 'foo' });

      await delaying;

      const state = await queue.getJobState(job.id!);

      expect(state).toBe('delayed');

      await completing;
      await worker.close();
    });

    it('should process and move to wait', async () => {
      const processFile =
        __dirname + '/fixtures/fixture_processor_move_to_wait.js';

      const worker = new Worker(queueName, processFile, {
        autorun: false,
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const waiting = new Promise<void>((resolve, reject) => {
        queueEvents.on('waiting', async ({ prev }) => {
          try {
            if (prev) {
              expect(prev).toBe('active');
              expect(Object.keys(worker['childPool'].retained)).toHaveLength(1);
              expect(worker['childPool'].getAllFree()).toHaveLength(0);
              resolve();
            }
          } catch (err) {
            console.log(err);
            reject(err);
          }
        });
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job) => {
          expect(job.data.bar).toBe('foo');
          resolve();
        });
      });

      await queue.add('test', { bar: 'foo' });

      worker.run();

      await waiting;

      await completing;
      await worker.close();
    });

    // This fixture's child process spawns its own raw Redis-backed Queue to add
    // the child job (see fixture_processor_move_to_wait_for_children.js), so it
    // is inherently Redis-specific. The moveToWaitingChildren step flow itself
    // is covered backend-agnostically by the flow suite.
    const itUnlessPostgres =
      process.env.BULLMQ_TEST_BACKEND === 'postgres' ? it.skip : it;
    itUnlessPostgres(
      'should process and move to wait for children',
      async () => {
        const processFile =
          __dirname +
          '/fixtures/fixture_processor_move_to_wait_for_children.js';

        const childQueueName = `test-${randomUUID()}`;

        const parentWorker = new Worker(queueName, processFile, {
          autorun: false,
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const childWorker = new Worker(
          childQueueName,
          () => {
            return delay(250);
          },
          {
            autorun: false,
            connection,
            prefix,
            drainDelay: 1,
          },
        );
        const childQueue = new Queue(childQueueName, { connection, prefix });

        const waitingParent = new Promise<void>((resolve, reject) => {
          queueEvents.on('waiting-children', async ({ jobId }) => {
            try {
              if (jobId) {
                expect(jobId).toBe('parent-job-id');
                resolve();
              }
            } catch (err) {
              console.log(err);
              reject(err);
            }
          });
        });

        const completingParent = new Promise<void>((resolve, reject) => {
          parentWorker.on('completed', async (job: Job) => {
            expect(job.data.queueName).toBe(childQueueName);
            expect(job.data.step).toBe('finish');
            expect(job.returnvalue).toBe('finished');
            resolve();
          });
        });

        const completingChild = new Promise<void>((resolve, reject) => {
          childWorker.on('completed', async (job: Job) => {
            expect(job.data.foo).toBe('bar');
            resolve();
          });
        });

        await queue.add(
          'test',
          { redisHost, queueName: childQueueName },
          { jobId: 'parent-job-id' },
        );

        parentWorker.run();
        childWorker.run();

        await waitingParent;
        await completingChild;
        await completingParent;
        await parentWorker.close();
        await childWorker.close();
        await childQueue.close();
        await removeAllQueueData(new IORedis(redisHost), childQueueName);
      },
    );

    describe('when env variables are provided', () => {
      it('shares env variables', async () => {
        const processFile = __dirname + '/fixtures/fixture_processor_env.js';

        const worker = new Worker(queueName, processFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        process.env.variable = 'variable';

        const completing = new Promise<void>((resolve, reject) => {
          worker.on('completed', async (job: Job, value: any) => {
            try {
              expect(job.data).toEqual({ foo: 'bar' });
              expect(value).toEqual('variable');
              expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
              expect(worker['childPool'].getAllFree()).toHaveLength(1);
              resolve();
            } catch (err) {
              reject(err);
            }
          });
        });

        await queue.add('test', { foo: 'bar' });

        await completing;
        process.env.variable = undefined;
        await worker.close();
      });
    });

    it('includes queueName', async () => {
      const processFile =
        __dirname + '/fixtures/fixture_processor_queueName.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job, value: any) => {
          try {
            expect(job.data).toEqual({ foo: 'bar' });
            expect(value).toEqual(queueName);
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].free[processFile]).toHaveLength(1);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('test', { foo: 'bar' });

      await completing;

      await worker.close();
    });

    it('includes parent', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor_parent.js';
      const parentQueueName = `parent-queue-${randomUUID()}`;

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async (job: Job, value: any) => {
          try {
            expect(job.data).toEqual({ foo: 'bar' });
            expect(value).toEqual({
              id: 'job-id',
              queueKey: qualify(parentQueueName),
            });
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].free[processFile]).toHaveLength(1);
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      const flow = new FlowProducer({ connection, prefix });
      await flow.add({
        name: 'parent-job',
        queueName: parentQueueName,
        data: {},
        opts: { jobId: 'job-id' },
        children: [{ name: 'child-job', data: { foo: 'bar' }, queueName }],
      });

      await completing;

      await worker.close();
      await flow.close();
      await removeAllQueueData(new IORedis(redisHost), parentQueueName);
    });

    it('should process and fail', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor_fail.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const failing = new Promise<void>((resolve, reject) => {
        worker.on('failed', async (job, err) => {
          try {
            expect(job.data).eql({ foo: 'bar' });
            expect(job.failedReason).eql('Manually failed processor');
            expect(err.message).eql('Manually failed processor');
            expect(err.stack).include('fixture_processor_fail.js');
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].getAllFree()).toHaveLength(1);

            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('test', { foo: 'bar' });

      await failing;

      await worker.close();
    });

    it('should process and fail when circular reference', async () => {
      const processFile =
        __dirname +
        '/fixtures/fixture_processor_fail_with_circular_reference.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const failing = new Promise<void>((resolve, reject) => {
        worker.on('failed', async (job, err) => {
          try {
            expect(job.data).eql({ foo: 'bar' });
            expect(job.failedReason).eql('error');
            expect(err.message).eql('error');
            expect(err.stack).include(
              'fixture_processor_fail_with_circular_reference.js',
            );
            expect(err.reference).toBe('[Circular]');
            expect(err.custom).toEqual({ ref: '[Circular]' });
            expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
            expect(worker['childPool'].getAllFree()).toHaveLength(1);

            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('test', { foo: 'bar' });

      await failing;

      await worker.close();
    });

    it('should error if processor file is missing', async () => {
      let worker;
      let didThrow = false;
      try {
        const missingProcessFile = __dirname + '/fixtures/missing_processor.js';
        worker = new Worker(queueName, missingProcessFile, {
          connection,
          prefix,
          useWorkerThreads,
        });
      } catch (err) {
        didThrow = true;
      }

      worker && (await worker.close());

      if (!didThrow) {
        throw new Error('did not throw error');
      }
    });

    it('should error if processor file passed as URL is missing', async () => {
      let worker;
      let didThrow = false;
      try {
        const missingProcessFile = __dirname + '/fixtures/missing_processor.js';
        const missingProcessUrl = pathToFileURL(missingProcessFile);
        worker = new Worker(queueName, missingProcessUrl, {
          connection,
          prefix,
          useWorkerThreads,
        });
      } catch (err) {
        didThrow = true;
      }

      worker && (await worker.close());

      if (!didThrow) {
        throw new Error('did not throw error');
      }
    });

    it('should fail if the process crashes', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor_crash.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const job = await queue.add('test', {});

      await expect(job.waitUntilFinished(queueEvents)).rejects.toThrow('boom!');

      await worker.close();
    });

    it('should fail if the process exits 0', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor_crash.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const job = await queue.add('test', { exitCode: 0 });

      await expect(job.waitUntilFinished(queueEvents)).rejects.toThrow(
        'Unexpected exit code: 0 signal: null',
      );

      await worker.close();
    });

    it('should fail if the process exits non-0', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor_crash.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const job = await queue.add('test', { exitCode: 1 });

      await expect(job.waitUntilFinished(queueEvents)).rejects.toThrow(
        'Unexpected exit code: 1 signal: null',
      );

      await worker.close();

      const failedJobs = await queue.getFailed();
      expect(failedJobs).toHaveLength(1);
      expect(failedJobs[0].failedReason).toBe(
        'Unexpected exit code: 1 signal: null',
      );
    });

    it('should fail if wrapping with ttl pattern', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor_ttl.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const job = await queue.add('test', { exitCode: 1 });

      await expect(job.waitUntilFinished(queueEvents)).rejects.toThrow(
        'Unexpected exit code: 10 signal: null',
      );

      await worker.close();

      const failedJobs = await queue.getFailed();
      expect(failedJobs).toHaveLength(1);
      expect(failedJobs[0].failedReason).toBe(
        'Unexpected exit code: 10 signal: null',
      );

      expect(failedJobs[0].progress).toBe(50);
    });

    it('should fail if the process file is broken', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor_broken.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const failing = new Promise<void>((resolve, reject) => {
        worker.on('failed', async (job, error) => {
          try {
            expect(error.message).toBe('Broken file processor');
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('test', { exitCode: 1 });

      await failing;
      await worker.close();
    });

    describe('when a child fails to initialize once (transient error)', () => {
      it('does not reuse the broken child and recovers on the next job', async () => {
        const processFile =
          __dirname + '/fixtures/fixture_processor_fail_init_once.js';
        const flagFile = __dirname + '/fixtures/fail-init-once.flag';

        // Arm the transient failure: the first import of the processor file
        // will throw and then remove this flag.
        writeFileSync(flagFile, '1');

        const worker = new Worker(queueName, processFile, {
          connection,
          prefix,
          concurrency: 1,
          drainDelay: 1,
          useWorkerThreads,
        });

        try {
          await worker.waitUntilReady();

          // First job: the child fails during init with the transient error.
          const failedReason = await new Promise<string>((resolve, reject) => {
            worker.once('failed', (_job, error) => {
              try {
                resolve(error.message);
              } catch (err) {
                reject(err);
              }
            });
            queue.add('test', { i: 0 }, { attempts: 1 }).catch(reject);
          });

          expect(failedReason).toBe('transient module load failure');

          // The broken child must not be released back into the free pool.
          expect(worker['childPool'].getAllFree()).toHaveLength(0);

          // Second job: a fresh child is forked and processes the job normally.
          const completedValue = await new Promise<any>((resolve, reject) => {
            worker.once('completed', (_job, value) => resolve(value));
            worker.once('failed', (_job, error) =>
              reject(
                new Error(
                  `expected job to complete but it failed with: "${error.message}"`,
                ),
              ),
            );
            queue.add('test', { i: 1 }, { attempts: 1 }).catch(reject);
          });

          expect(completedValue).toBe('ok');
        } finally {
          if (existsSync(flagFile)) {
            unlinkSync(flagFile);
          }
          await worker.close();
        }
      });
    });

    describe('when child process a job and its killed direcly after completing', () => {
      it('should process the next job in a new child process', async () => {
        const processFile = __dirname + '/fixtures/fixture_processor.js';
        const worker = new Worker(queueName, processFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        let counter = 0;
        let completing;
        const completing2 = new Promise<void>((resolve2, reject2) => {
          completing = new Promise<void>((resolve, reject) => {
            worker.on('completed', async (job: Job, value: any) => {
              try {
                expect(job.data).toEqual({ foo: 'bar' });
                expect(value).toEqual(42);
                expect(Object.keys(worker['childPool'].retained)).toHaveLength(
                  0,
                );
                expect(worker['childPool'].free[processFile]).toHaveLength(1);
                if (counter == 0) {
                  counter++;
                  resolve();
                } else {
                  resolve2();
                }
              } catch (err) {
                if (counter == 0) {
                  return reject(err);
                }
                reject2(err);
              }
            });
          });
        });

        await queue.add('foobar', { foo: 'bar' });

        await completing;

        const child1 = worker['childPool'].free[processFile][0];

        await child1.kill('SIGTERM');

        await queue.add('foobar', { foo: 'bar' });

        await completing2;

        const child2 = worker['childPool'].free[processFile][0];

        expect(child1).not.toBe(child2);

        await worker.close();
      });
    });

    describe('when child process a job and its killed with SIGKILL while processing', () => {
      it('should fail with an unexpected error', async () => {
        const processFile = __dirname + '/fixtures/fixture_processor.js';

        const worker = new Worker(queueName, processFile, {
          autorun: false,
          connection,
          prefix,
          drainDelay: 1,
        });

        const started = new Promise<void>((resolve, reject) => {
          worker.on('active', async (job, prev) => {
            expect(prev).toBe('waiting');
            resolve();
          });
        });

        const failing = new Promise<void>((resolve, reject) => {
          worker.on('failed', async (job, error) => {
            try {
              expect([
                'Unexpected exit code: null signal: SIGKILL',
                'Unexpected exit code: 0 signal: null',
              ]).toContain(error.message);
              resolve();
            } catch (err) {
              reject(err);
            }
          });
        });

        await queue.add('test', { foo: 'bar' });

        worker.run();

        await started;

        // Need some time to create the child job and start processing
        await delay(250);

        const retainedChild = Object.values(worker['childPool'].retained)[0];
        await retainedChild.kill('SIGKILL');

        await failing;

        await worker.close();
      });
    });

    describe('when function is not exported', () => {
      it('throws an error', async () => {
        const processFile =
          __dirname + '/fixtures/fixture_processor_missing_function.js';

        const worker = new Worker(queueName, processFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const job = await queue.add('test', {});

        await expect(job.waitUntilFinished(queueEvents)).rejects.toThrow(
          'No function is exported in processor file',
        );

        await worker.close();
      });
    });

    it('should release exited process', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor_exit.js';

      const worker = new Worker(queueName, processFile, {
        connection,
        prefix,
        drainDelay: 1,
        useWorkerThreads,
      });

      const completing = new Promise<void>((resolve, reject) => {
        worker.on('completed', async job => {
          try {
            expect(job!.returnvalue).toBeUndefined();
            resolve();
          } catch (err) {
            reject(err);
          }
        });
      });

      await queue.add('test', { foo: 'bar' });

      await completing;

      await delay(200);

      expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
      expect(worker['childPool'].getAllFree()).toHaveLength(0);

      await worker.close();
    });

    it('should allow the job to complete and then exit on worker close', async () => {
      // TODO: Move timeout to test options: { timeout: 15000 }
      const processFile = __dirname + '/fixtures/fixture_processor_slow.js';
      const worker = new Worker(queueName, processFile, {
        autorun: false,
        connection,
        prefix,
        useWorkerThreads,
      });

      // acquire and release a child here so we know it has it's full termination handler setup
      const initializedChild = await worker['childPool'].retain(
        processFile,
        () => {},
      );
      await worker['childPool'].release(initializedChild);

      // await this After we've added the job
      const onJobActive = new Promise<void>(resolve => {
        worker.on('active', async (job, prev) => {
          expect(prev).toBe('waiting');
          await delay(100);
          resolve();
        });
      });

      const jobAdd = queue.add('foo', {});

      worker.run();

      await onJobActive;

      expect(Object.keys(worker['childPool'].retained)).toHaveLength(1);
      expect(worker['childPool'].getAllFree()).toHaveLength(0);
      const child = Object.values(worker['childPool'].retained)[0] as Child;

      expect(child).toBe(initializedChild);
      expect(child.exitCode).toBe(null);
      expect(child.killed).toBe(false);

      // at this point the job should be active and running on the child
      // trigger a close while we know it's doing work
      await worker.close();

      // ensure the child did get cleaned up
      expect(!!child.killed).toEqual(true);
      expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
      expect(worker['childPool'].getAllFree()).toHaveLength(0);

      const job = await jobAdd;
      // check that the job did finish successfully
      const jobResult = await job.waitUntilFinished(queueEvents);
      expect(jobResult).toBe(42);
    });

    it('should allow the job to complete when force closing the worker', async () => {
      const processFile = __dirname + '/fixtures/fixture_processor_slow.js';
      const worker = new Worker(queueName, processFile, {
        autorun: false,
        connection,
        prefix,
        useWorkerThreads,
      });

      // acquire and release a child here so the job starts on it right away
      const initializedChild = await worker['childPool'].retain(processFile);
      await worker['childPool'].release(initializedChild);

      const onJobActive = new Promise<void>(resolve => {
        worker.once('active', async () => {
          await delay(100);
          resolve();
        });
      });

      const job = await queue.add('foo', {});

      worker.run();

      await onJobActive;

      // The child is stopped gracefully on close(true), so the job still
      // finishes, whether it runs in a process or in a worker thread.
      await worker.close(true);

      expect(!!initializedChild.killed).toEqual(true);

      const jobResult = await job.waitUntilFinished(queueEvents);
      expect(jobResult).toBe(42);
    });

    it('should kill initializing children and leave no orphans on worker force close', async () => {
      const processFile =
        __dirname + '/fixtures/fixture_processor_slow_init.js';
      const worker = new Worker(queueName, processFile, {
        autorun: false,
        connection,
        prefix,
        concurrency: 2,
        useWorkerThreads,
      });
      worker.on('error', () => {});

      const origSend = Child.prototype.send;
      const initializingChildren: Child[] = [];
      let resolveBothStarted!: () => void;
      const bothStarted = new Promise<void>(resolve => {
        resolveBothStarted = resolve;
      });

      const sendSpy = vi
        .spyOn(Child.prototype, 'send')
        .mockImplementation(function (this: Child, msg: any) {
          if (msg?.cmd === ChildCommand.Init) {
            initializingChildren.push(this);
            if (initializingChildren.length === 2) {
              resolveBothStarted();
            }
          }
          return origSend.call(this, msg);
        });

      try {
        for (let i = 0; i < 4; i++) {
          await queue.add('job', { i });
        }

        worker.run();

        await bothStarted;
        await delay(100);

        expect(worker['childPool']['initializing'].size).toBe(2);
        expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);

        const pids = initializingChildren
          .map(c => c.childProcess?.pid)
          .filter((pid): pid is number => typeof pid === 'number');

        await worker.close(true);

        // Wait past the 1000ms module-load window to verify no delayed completion
        // registers an orphaned child back into the pool.
        await delay(1050);

        expect(Object.keys(worker['childPool'].retained)).toHaveLength(0);
        expect(worker['childPool'].getAllFree()).toHaveLength(0);
        expect(worker['childPool']['initializing'].size).toBe(0);

        for (const child of initializingChildren) {
          expect(child.killed).toBe(true);
          expect(child.hasProcessExited()).toBe(true);
        }

        if (!useWorkerThreads) {
          expect(pids).toHaveLength(2);
          for (const pid of pids) {
            expect(() => process.kill(pid, 0)).toThrow();
          }
        }
      } finally {
        sendSpy.mockRestore();
        await worker.close(true);
      }
    });

    it.each([
      { force: true, boundary: 'job FIFO' },
      { force: true, boundary: 'sandbox acquisition' },
      { force: false, boundary: 'job FIFO' },
    ])(
      'should settle a job gated at $boundary on close(force=$force)',
      async ({ force, boundary }) => {
        const processFile = __dirname + '/fixtures/fixture_processor_bar.js';
        const worker = new Worker(queueName, processFile, {
          autorun: false,
          connection,
          prefix,
          useWorkerThreads,
        });
        const pool = worker['childPool'];
        const onError = vi.fn();
        worker.on('error', onError);

        let signalJobBlocked!: () => void;
        const jobBlocked = new Promise<void>(resolve => {
          signalJobBlocked = resolve;
        });
        let releaseJob!: () => void;
        const resumeJob = new Promise<void>(resolve => {
          releaseJob = resolve;
        });

        if (boundary === 'job FIFO') {
          worker.once('active', () => {
            const fifo = worker['mainLoopQueue'];
            const fetch = fifo.fetch.bind(fifo);
            vi.spyOn(fifo, 'fetch').mockImplementationOnce(async () => {
              signalJobBlocked();
              await resumeJob;
              return fetch();
            });
          });
        } else {
          const retain = pool.retain.bind(pool);
          vi.spyOn(pool, 'retain').mockImplementationOnce(async file => {
            signalJobBlocked();
            await resumeJob;
            return retain(file);
          });
        }

        const job = await queue.add('job', {});
        const init = vi.spyOn(Child.prototype, 'init');
        const run = worker.run();
        try {
          await jobBlocked;
          if (boundary === 'job FIFO') {
            expect(worker['mainLoopQueue'].numQueued()).toBe(1);
          }

          const closing = worker.close(force);
          if (force) {
            // Force close must settle while the main loop is still gated.
            await closing;
            expect(worker.isRunning()).toBe(true);
          }
          releaseJob();
          await Promise.all([closing, run]);

          expect(init).toHaveBeenCalledTimes(force ? 0 : 1);
          expect(pool.retained).toEqual({});
          expect(pool.getAllFree()).toHaveLength(0);
          expect(pool['initializing'].size).toBe(0);
          expect(onError).not.toHaveBeenCalled();
          if (!force) {
            expect(await job.getState()).toBe('completed');
          }
        } finally {
          releaseJob();
          await worker.close(true);
          await run;
          await pool.clean();
          init.mockRestore();
        }
      },
    );

    describe('when cancelling a sandboxed job', () => {
      it('should cancel a running job and fail it', async () => {
        const processFile = __dirname + '/fixtures/fixture_processor_cancel.js';

        const worker = new Worker(queueName, processFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const waitingOnActive = new Promise<void>(resolve => {
          worker.on('active', () => resolve());
        });

        const job = await queue.add('test', { foo: 'bar' });

        await waitingOnActive;

        await delay(50);

        // Cancel the job - should return true for sandboxed processors
        const cancelled = worker.cancelJob(job.id!);
        expect(cancelled).toBe(true);

        // Wait for the job to fail
        await new Promise<void>((resolve, reject) => {
          worker.on('failed', (failedJob, err) => {
            try {
              expect(failedJob!.id).toBe(job.id);
              resolve();
            } catch (e) {
              reject(e);
            }
          });
        });

        await worker.close();
      });

      it('should cancel a running job with a custom reason', async () => {
        const processFile = __dirname + '/fixtures/fixture_processor_cancel.js';

        const customReason = 'Custom cancellation reason';

        const worker = new Worker(queueName, processFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const waitingOnActive = new Promise<void>(resolve => {
          worker.on('active', () => resolve());
        });

        const job = await queue.add('test', { foo: 'bar' });

        await waitingOnActive;

        await delay(50);

        const cancelled = worker.cancelJob(job.id!, customReason);
        expect(cancelled).toBe(true);

        await new Promise<void>((resolve, reject) => {
          worker.on('failed', (failedJob, err) => {
            try {
              expect(failedJob!.id).toBe(job.id);
              expect(err.message).toBe(customReason);
              resolve();
            } catch (e) {
              reject(e);
            }
          });
        });

        await worker.close();
      });

      it('should return false when cancelling a non-existent job', async () => {
        const processFile = __dirname + '/fixtures/fixture_processor.js';

        const worker = new Worker(queueName, processFile, {
          connection,
          prefix,
          drainDelay: 1,
          useWorkerThreads,
        });

        const result = worker.cancelJob('non-existent-job-id');
        expect(result).toBe(false);

        await worker.close();
      });

      it('should cancel all running jobs with cancelAllJobs', async () => {
        const processFile = __dirname + '/fixtures/fixture_processor_cancel.js';

        const worker = new Worker(queueName, processFile, {
          connection,
          prefix,
          concurrency: 2,
          drainDelay: 1,
          useWorkerThreads,
        });

        let activeCount = 0;
        const allActive = new Promise<void>(resolve => {
          worker.on('active', () => {
            activeCount++;
            if (activeCount >= 2) {
              resolve();
            }
          });
        });

        await queue.add('test1', { foo: 'bar1' });
        await queue.add('test2', { foo: 'bar2' });

        await allActive;

        await delay(50);

        // Cancel all jobs
        worker.cancelAllJobs('Cancelling all');

        let failedCount = 0;
        await new Promise<void>(resolve => {
          worker.on('failed', () => {
            failedCount++;
            if (failedCount >= 2) {
              resolve();
            }
          });
        });

        expect(failedCount).toBe(2);

        await worker.close();
      });
    });
  });
}
