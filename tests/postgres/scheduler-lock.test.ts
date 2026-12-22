import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { randomUUID } from 'node:crypto';
import { Pool, PoolClient } from 'pg';
import { createPostgresBackend, IQueueBackend } from '../../src';
import { getPostgresUrl } from './utils/postgres-url';

/**
 * The scheduler functions serialize per scheduler inside the database, so every
 * client port takes part. A lock taken by any other session (here a raw
 * connection, standing in for another port) must hold them back.
 */
describe('PostgreSQL scheduler functions lock', () => {
  const url = getPostgresUrl();
  const schema = 'bullmq_scheduler_lock_test';
  const queue = `sched-lock-${randomUUID()}`;
  const schedulerId = 'sched';
  let pool: Pool;
  let backend: IQueueBackend;

  const callSql: Record<string, [string, unknown[]]> = {
    add: [
      `SELECT * FROM "${schema}".add_job_scheduler(
         $1, $2, NULL, '{}'::jsonb, '{}'::jsonb, $3::jsonb, '{}'::jsonb, $4, NULL)`,
      [queue, schedulerId, JSON.stringify({ name: 'tick', every: 60000 }), 0],
    ],
    update: [
      `SELECT "${schema}".update_job_scheduler_next_millis($1, $2, NULL, '{}'::jsonb, '{}'::jsonb, $3, NULL)`,
      [queue, schedulerId, 0],
    ],
    remove: [
      `SELECT "${schema}".remove_job_scheduler($1, $2)`,
      [queue, schedulerId],
    ],
  };

  const holdLock = async (): Promise<PoolClient> => {
    const client = await pool.connect();
    await client.query('BEGIN');
    await client.query(
      `SELECT pg_advisory_xact_lock(hashtext('bullmq:scheduler:' || $1::text || ':' || $2::text), hashtext($3::text))`,
      [schema, queue, schedulerId],
    );
    return client;
  };

  beforeAll(async () => {
    pool = new Pool({ connectionString: url });
    await pool.query(`DROP SCHEMA IF EXISTS "${schema}" CASCADE`);
    backend = createPostgresBackend(queue, {
      connection: { connectionString: url, schema, migrate: true },
    });
    await backend.waitUntilReady();
  });

  afterAll(async () => {
    await backend.close();
    await pool.query(`DROP SCHEMA IF EXISTS "${schema}" CASCADE`);
    await pool.end();
  });

  for (const name of Object.keys(callSql)) {
    it(`${name} waits for a lock held on the same scheduler`, async () => {
      const holder = await holdLock();
      const [text, values] = callSql[name];
      let done = false;
      const call = pool.query(text, values).finally(() => {
        done = true;
      });

      await new Promise(resolve => setTimeout(resolve, 300));
      expect(done).toBe(false);

      await holder.query('COMMIT');
      holder.release();
      await call;
      expect(done).toBe(true);
    });
  }

  it('does not wait for the lock of another scheduler', async () => {
    const holder = await holdLock();
    try {
      const { rows } = await pool.query(
        `SELECT "${schema}".remove_job_scheduler($1, $2) AS removed`,
        [queue, 'other'],
      );
      expect(rows[0].removed).toBe(1);
    } finally {
      await holder.query('ROLLBACK');
      holder.release();
    }
  });
});
