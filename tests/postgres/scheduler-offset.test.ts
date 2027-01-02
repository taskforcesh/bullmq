import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { randomUUID } from 'node:crypto';
import { Pool } from 'pg';
import { createPostgresBackend, IQueueBackend } from '../../src';
import { getPostgresUrl } from './utils/postgres-url';

describe('PostgreSQL scheduler offset', () => {
  const url = getPostgresUrl();
  const schema = 'bullmq_scheduler_offset_test';
  const queue = `sched-offset-${randomUUID()}`;
  const HOUR = 60 * 60 * 1000;
  // 40 minutes and 300 ms into an hour slot
  const created = 1000 * HOUR + 40 * 60 * 1000 + 300;
  let pool: Pool;
  let backend: IQueueBackend;

  const upsert = (schedulerId: string, opts: object, now: number) =>
    pool.query(
      `SELECT * FROM "${schema}".add_job_scheduler(
         $1, $2, NULL, '{}'::jsonb, '{}'::jsonb, $3::jsonb, '{}'::jsonb, $4, NULL)`,
      [queue, schedulerId, JSON.stringify({ name: 'tick', ...opts }), now],
    );

  const advance = (schedulerId: string, prev: number, now: number) =>
    pool.query(
      `SELECT "${schema}".update_job_scheduler_next_millis(
         $1, $2, NULL, '{}'::jsonb, '{}'::jsonb, $3, $4)`,
      [queue, schedulerId, now, `repeat:${schedulerId}:${prev}`],
    );

  const getNext = async (schedulerId: string) => {
    const { rows } = await pool.query(
      `SELECT next_run_ms::float8 AS next
         FROM "${schema}".scheduler WHERE queue = $1 AND scheduler_id = $2`,
      [queue, schedulerId],
    );
    return rows[0].next;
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

  it('keeps the new interval after a missed iteration when every is reduced', async () => {
    const start = created + 200;
    await upsert('reduced', { every: HOUR }, created);
    await upsert('reduced', { every: 2000 }, start);
    expect(await getNext('reduced')).toBe(start);

    await advance('reduced', start, start + 5000);
    expect(await getNext('reduced')).toBe(created + 6000);
  });

  it('keeps an offset smaller than every after a missed iteration', async () => {
    await upsert('smaller', { every: 2000, offset: 700 }, created);
    const first = await getNext('smaller');

    await advance('smaller', first, first + 5000);
    expect(await getNext('smaller')).toBe(first + 6000);
  });
});
