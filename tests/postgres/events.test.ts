import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { randomUUID } from 'node:crypto';
import { Pool } from 'pg';
import {
  createPostgresBackend,
  Job,
  Queue,
  QueueOptions,
  setDefaultBackendFactory,
} from '../../src';
import { getPostgresUrl } from './utils/postgres-url';

/**
 * Event stream trimming against PostgreSQL, the counterpart of the `maxLen` and
 * `trimEvents` tests in `events.redis.test.ts`. The stream is a table here, so
 * its length is read with SQL instead of `XLEN`.
 */
describe('PostgreSQL event stream trimming', () => {
  const url = getPostgresUrl();
  const schema = 'bullmq_events_test';
  let pool: Pool;

  const newQueue = async (opts: Partial<QueueOptions> = {}) => {
    const queue = new Queue(`events-${randomUUID()}`, {
      connection: {},
      ...opts,
    });
    // Resolves once the queue metadata, which holds `maxLen`, is stored.
    await queue.getVersion();
    return queue;
  };

  const makeJobs = (count: number) =>
    Array.from({ length: count }, () => ({ name: 'test', data: {} }));

  const readStream = async (queue: Queue) => {
    const { rows } = await pool.query<{ event: string; jobId: string }>(
      `SELECT event, data->>'jobId' AS "jobId" FROM "${schema}".event
        WHERE queue = $1 ORDER BY id`,
      [queue.name],
    );
    return rows;
  };

  /** The two events that adding each of these jobs publishes, in order. */
  const eventsOf = (jobs: Job[]) =>
    jobs.flatMap(job => [
      { event: 'added', jobId: job.id },
      { event: 'waiting', jobId: job.id },
    ]);

  beforeAll(async () => {
    pool = new Pool({ connectionString: url });
    await pool.query(`DROP SCHEMA IF EXISTS "${schema}" CASCADE`);
    setDefaultBackendFactory((name, opts, options) =>
      createPostgresBackend(
        name,
        {
          ...opts,
          connection: { connectionString: url, schema, migrate: true },
        },
        options,
      ),
    );
  });

  afterAll(async () => {
    setDefaultBackendFactory(); // reset to the Redis default
    await pool.end();
  });

  // Bulk adds are trimmed by chance below 128 jobs, and always from there up.
  it('trims bulk adds to the newest maxLen events', async () => {
    const queue = await newQueue({ streams: { events: { maxLen: 20 } } });

    try {
      const few = await queue.addBulk(makeJobs(5));
      expect(await readStream(queue)).toEqual(eventsOf(few));

      const many = await queue.addBulk(makeJobs(128));
      expect(await readStream(queue)).toEqual(eventsOf(many.slice(-10)));
    } finally {
      await queue.close();
    }
  });

  it('trims bulk adds to 10000 events when no maxLen is stored', async () => {
    const queue = await newQueue({ skipMetasUpdate: true });

    try {
      const jobs = await queue.addBulk(makeJobs(5005));

      const events = await readStream(queue);
      expect(events).toHaveLength(10000);
      expect(events.slice(0, 2)).toEqual(eventsOf([jobs[5]]));
    } finally {
      await queue.close();
    }
  });

  // Event ids come from one sequence shared by every queue, so the ids of a
  // queue have gaps when others publish in between.
  it('keeps maxLen events after a bulk add when queues share a schema', async () => {
    const queue = await newQueue({ streams: { events: { maxLen: 260 } } });
    const other = await newQueue();

    try {
      const older = await queue.addBulk(makeJobs(5));
      const others = await other.addBulk(makeJobs(50));
      const newer = await queue.addBulk(makeJobs(128));

      expect(await readStream(queue)).toEqual(
        eventsOf([...older.slice(-2), ...newer]),
      );
      expect(await readStream(other)).toEqual(eventsOf(others));
    } finally {
      await queue.close();
      await other.close();
    }
  });

  it('does not wait for a concurrent bulk add that is trimming', async () => {
    const queue = await newQueue({ streams: { events: { maxLen: 20 } } });
    const client = await pool.connect();

    try {
      // The first add creates the id sequence, which others would wait for.
      await queue.addBulk(makeJobs(1));

      // Left open, so this transaction keeps the trim lock of the queue.
      await client.query('BEGIN');
      await client.query(`SELECT "${schema}".add_jobs_bulk($1, $2::jsonb)`, [
        queue.name,
        JSON.stringify(makeJobs(128)),
      ]);
      const jobs = await queue.addBulk(makeJobs(128));
      await client.query('COMMIT');

      // 20 events of the first bulk add, and all 256 of the one that skipped.
      const events = await readStream(queue);
      expect(events).toHaveLength(276);
      expect(events.slice(-256)).toEqual(eventsOf(jobs));

      const last = await queue.addBulk(makeJobs(128));
      expect(await readStream(queue)).toEqual(eventsOf(last.slice(-10)));
    } finally {
      await client.query('ROLLBACK');
      client.release();
      await queue.close();
    }
  });

  it('trims events manually and returns how many were removed', async () => {
    // As for single adds on this backend, 0 turns automatic trimming off.
    const queue = await newQueue({ streams: { events: { maxLen: 0 } } });

    try {
      const jobs = await queue.addBulk(makeJobs(128));
      expect(await readStream(queue)).toEqual(eventsOf(jobs));

      expect(await queue.trimEvents(300)).toBe(0);
      expect(await queue.trimEvents(2)).toBe(254);
      expect(await readStream(queue)).toEqual(eventsOf(jobs.slice(-1)));

      expect(await queue.trimEvents(0)).toBe(2);
      expect(await readStream(queue)).toEqual([]);
    } finally {
      await queue.close();
    }
  });

  it('trims events manually by count when queues share a schema', async () => {
    const queue = await newQueue();
    const other = await newQueue();

    try {
      const older = await queue.addBulk(makeJobs(5));
      const others = await other.addBulk(makeJobs(50));
      const newer = await queue.addBulk(makeJobs(8));

      expect(await queue.trimEvents(20)).toBe(6);
      expect(await readStream(queue)).toEqual(
        eventsOf([...older.slice(-2), ...newer]),
      );
      expect(await readStream(other)).toEqual(eventsOf(others));
    } finally {
      await queue.close();
      await other.close();
    }
  });
});
