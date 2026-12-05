import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { randomUUID } from 'node:crypto';
import { Pool } from 'pg';
import { createPostgresBackend, withBackend } from '../../src';
import { getPostgresUrl } from './utils/postgres-url';

/**
 * Two instances upserting the same job scheduler at the same moment (several
 * processes starting together). `add_job_scheduler` reads the scheduler row
 * before writing it; without serialization both upserts read "no scheduler"
 * and each enqueue a first iteration. For an `every` scheduler the first
 * iteration is due at the caller's `now`, so when the two `now` differ the two
 * jobs get different ids (`repeat:<id>:<millis>`) and both are kept.
 *
 * A SHARE lock on the scheduler table makes the race certain: both upserts get
 * past their read and block on their write until the lock is released.
 */
describe('PostgreSQL job scheduler upsert', () => {
  const url = getPostgresUrl();
  // Dedicated schema so this file is isolated from the other suites.
  const schema = 'bullmq_scheduler_race_test';
  const connection = { connectionString: url, schema, migrate: true };
  const { Queue } = withBackend(createPostgresBackend);
  let pool: Pool;

  beforeAll(async () => {
    pool = new Pool({ connectionString: url });
    await pool.query(`DROP SCHEMA IF EXISTS "${schema}" CASCADE`);
  });

  afterAll(async () => {
    await pool.end();
  });

  /**
   * Sessions waiting on `pid`, directly or behind another waiter (an upsert
   * serialized behind one that waits on `pid`).
   */
  const blockedBehind = async (pid: number): Promise<number> => {
    const { rows } = await pool.query<{ count: number }>(
      `WITH RECURSIVE blocked(pid) AS (
         SELECT a.pid FROM pg_stat_activity a
          WHERE $1 = ANY(pg_blocking_pids(a.pid))
         UNION
         SELECT a.pid FROM pg_stat_activity a
           JOIN blocked b ON b.pid = ANY(pg_blocking_pids(a.pid))
       )
       SELECT count(*)::int AS count FROM blocked`,
      [pid],
    );
    return rows[0].count;
  };

  it('enqueues a single first iteration when two instances create the same scheduler at once', async () => {
    const queueName = `race-${randomUUID()}`;
    // One queue per "instance", each with its own backend and pool.
    const first = new Queue(queueName, { connection });
    await first.waitUntilReady();
    const second = new Queue(queueName, { connection });
    await second.waitUntilReady();

    const holder = await pool.connect();
    try {
      const { rows } = await holder.query<{ pid: number }>(
        'SELECT pg_backend_pid() AS pid',
      );
      await holder.query('BEGIN');
      await holder.query(`LOCK TABLE "${schema}".scheduler IN SHARE MODE`);

      const template = { name: 'tick', data: {} };
      const upserts = [
        first.upsertJobScheduler('every-minute', { every: 60_000 }, template),
      ];
      // A few milliseconds apart, so the two upserts see different `now`.
      await new Promise(resolve => setTimeout(resolve, 5));
      upserts.push(
        second.upsertJobScheduler('every-minute', { every: 60_000 }, template),
      );

      // Both upserts blocked: on the table lock, or (serialized) one on the
      // table lock and the other on the first one.
      const deadline = Date.now() + 5_000;
      while ((await blockedBehind(rows[0].pid)) < 2) {
        if (Date.now() > deadline) {
          throw new Error('the two upserts never both blocked');
        }
        await new Promise(resolve => setTimeout(resolve, 10));
      }

      await holder.query('COMMIT');
      await Promise.all(upserts);

      expect(await first.getJobSchedulers()).toHaveLength(1);
      expect(
        await first.getJobCountByTypes('delayed', 'waiting', 'prioritized'),
      ).toBe(1);
    } finally {
      // Destroyed rather than released: ends the lock's transaction on failure.
      holder.release(true);
      await first.obliterate({ force: true });
      await first.close();
      await second.close();
    }
  });
});
