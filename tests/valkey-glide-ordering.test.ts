import { randomUUID } from 'node:crypto';
import { describe, expect, it } from 'vitest';
import { Queue, Worker, createValkeyGlideClient } from '../src/classes';
import { IRedisClient } from '../src/interfaces';

const glide = (() => {
  try {
    return require('@valkey/valkey-glide');
  } catch {
    return undefined;
  }
})();
// Optional real-server audit, separate from the adapter-independent tests.
const port = Number(process.env.GLIDE_ORDERING_PORT);
const host = process.env.REDIS_HOST || '127.0.0.1';
const count = Number(process.env.GLIDE_ORDERING_COUNT) || 900;

describe.skipIf(!glide || !port)('Valkey Glide ordering contract', () => {
  for (const adapter of ['ioredis', 'glide'] as const) {
    for (const useWorkerThreads of [false, true]) {
      it(`${adapter}: sandbox writes precede completion (threads=${useWorkerThreads})`, async () => {
        const Redis = require('ioredis');
        const connection =
          adapter === 'glide'
            ? createValkeyGlideClient(
                await glide.GlideClient.createClient({
                  addresses: [{ host, port }],
                  databaseId: 15,
                  requestTimeout: 10000,
                }),
              )
            : new Redis({ host, port, db: 15, maxRetriesPerRequest: null });
        const queue = new Queue(`sandbox-order-${randomUUID()}`, {
          connection,
        });
        const errors: Error[] = [];
        const worker = new Worker(
          queue.name,
          `${__dirname}/fixtures/fixture_processor_ordered_updates.js`,
          { connection, useWorkerThreads },
        );
        worker.on('error', err => errors.push(err));
        try {
          const completed = new Promise<any>((resolve, reject) => {
            worker.once('completed', resolve);
            worker.once('failed', (_job, err) => reject(err));
          });
          const job = await queue.add('job', {});
          const finished = await completed;
          expect(finished.progress).toBe(99);
          expect(finished.data).toEqual({ i: 99 });
          const saved = await queue.getJob(job.id);
          expect(saved.progress).toBe(99);
          expect(saved.data).toEqual({ i: 99 });
          expect((await queue.getJobLogs(job.id)).logs).toEqual(
            Array.from({ length: 100 }, (_, i) => String(i)),
          );
          const removed = new Promise<any>((resolve, reject) => {
            worker.once('completed', resolve);
            worker.once('failed', (_job, err) => reject(err));
          });
          const autoRemoved = await queue.add(
            'job',
            {},
            { removeOnComplete: true },
          );
          await removed;
          expect(await queue.getJob(autoRemoved.id)).toBeUndefined();
          expect(errors).toEqual([]);
        } finally {
          await worker.close();
          await queue.obliterate({ force: true });
          await queue.close();
          await connection.quit();
        }
      }, 60000);
    }
    for (const discipline of ['fifo', 'lifo', 'priority'] as const) {
      for (const mode of ['concurrent', 'bulk', 'awaited'] as const) {
        it(`${adapter}/${discipline}: ${mode} adds preserve all jobs and server insertion order`, async () => {
          let connection: IRedisClient | any;
          if (adapter === 'glide') {
            connection = createValkeyGlideClient(
              await glide.GlideClient.createClient({
                addresses: [{ host, port }],
                databaseId: 15,
                requestTimeout: 10000,
              }),
            );
          } else {
            const Redis = require('ioredis');
            connection = new Redis({
              host,
              port,
              db: 15,
              maxRetriesPerRequest: null,
            });
          }
          const queue = new Queue(`ordering-${randomUUID()}`, {
            connection,
            defaultJobOptions: {
              lifo: discipline === 'lifo',
              priority: discipline === 'priority' ? 1 : undefined,
            },
          });
          try {
            await queue.waitUntilReady();
            // Warm scripts and metadata before measuring invocation order.
            await queue.addBulk([]);
            const data = Array.from({ length: count }, (_, i) => ({
              name: 'job',
              data: { i },
            }));
            if (mode === 'concurrent') {
              await Promise.all(data.map(job => queue.add(job.name, job.data)));
            } else if (mode === 'bulk') {
              await queue.addBulk(data);
            } else {
              for (const job of data) {
                await queue.add(job.name, job.data);
              }
            }
            const jobs =
              discipline === 'priority'
                ? await queue.getPrioritized(0, -1)
                : await queue.getWaiting(0, -1);
            const expected = data.map((_, i) => i);
            if (discipline === 'lifo') {
              expected.reverse();
            }
            expect(jobs).toHaveLength(count);
            expect(new Set(jobs.map(job => job.data.i)).size).toBe(count);
            expect(jobs.map(job => Number(job.id))).toEqual(
              expected.map(i => i + 1),
            );
            const displaced = jobs.filter(
              (job, i) => job.data.i !== expected[i],
            ).length;
            console.log(
              JSON.stringify({ adapter, discipline, mode, count, displaced }),
            );
            if (mode !== 'concurrent') {
              expect(displaced).toBe(0);
            }
          } finally {
            await queue.obliterate({ force: true });
            await queue.close();
            await connection.quit();
          }
        }, 120000);
      }
    }
  }
});
