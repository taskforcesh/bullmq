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

  const waitUntilBlocked = async (
    callerPid: number,
    holderPid: number,
    isSettled: () => boolean,
  ) => {
    const deadline = Date.now() + 5000;
    while (Date.now() < deadline) {
      const { rows } = await pool.query(
        'SELECT $2::int = ANY(pg_blocking_pids($1::int)) AS blocked',
        [callerPid, holderPid],
      );
      if (rows[0].blocked) {
        return;
      }
      if (isSettled()) {
        throw new Error('call finished without waiting for the lock');
      }
      await new Promise(resolve => setTimeout(resolve, 20));
    }
    throw new Error('call never blocked on the lock');
  };

  const backendPid = async (client: PoolClient): Promise<number> =>
    (await client.query('SELECT pg_backend_pid() AS pid')).rows[0].pid;

  for (const name of Object.keys(callSql)) {
    it(`${name} waits for a lock held on the same scheduler`, async () => {
      const holder = await holdLock();
      const caller = await pool.connect();
      let settled = false;
      let call: Promise<unknown> | undefined;
      try {
        const holderPid = await backendPid(holder);
        const callerPid = await backendPid(caller);
        const [text, values] = callSql[name];
        call = caller.query(text, values).finally(() => {
          settled = true;
        });
        // Observe the rejection now so a failure never goes unhandled.
        call.catch(() => undefined);

        await waitUntilBlocked(callerPid, holderPid, () => settled);
        expect(settled).toBe(false);

        await holder.query('COMMIT');
        await call;
        expect(settled).toBe(true);
      } finally {
        // Always end the holder's transaction (a no-op after COMMIT) so the
        // pending call can finish and no connection stays checked out.
        await holder.query('ROLLBACK').catch(() => undefined);
        holder.release();
        await call?.catch(() => undefined);
        caller.release();
      }
    });
  }

  it('removal waits for a replacement job to commit, then deletes it', async () => {
    const removeScheduler = 'replace-me';
    const upserter = await pool.connect();
    const remover = await pool.connect();
    let removal: Promise<{ rows: { removed: number }[] }> | undefined;
    try {
      // A concurrent upsert holds the scheduler lock with its job uncommitted.
      await upserter.query('BEGIN');
      // The job is delayed (next run in the future), which is what removal
      // deletes.
      await upserter.query(
        `SELECT * FROM "${schema}".add_job_scheduler(
           $1, $2, 60000, '{}'::jsonb, '{}'::jsonb, $3::jsonb, '{}'::jsonb, $4, NULL)`,
        [
          queue,
          removeScheduler,
          JSON.stringify({ name: 'tick', every: 60000, startDate: 60000 }),
          0,
        ],
      );
      const upserterPid = await backendPid(upserter);
      const removerPid = await backendPid(remover);

      let settled = false;
      removal = remover
        .query(`SELECT "${schema}".remove_job_scheduler($1, $2) AS removed`, [
          queue,
          removeScheduler,
        ])
        .finally(() => {
          settled = true;
        });
      removal.catch(() => undefined);

      await waitUntilBlocked(removerPid, upserterPid, () => settled);
      await upserter.query('COMMIT');

      // The removal read the scheduler only after the upsert committed, so it
      // finds the scheduler and deletes the job the upsert created.
      const { rows } = await removal;
      expect(rows[0].removed).toBe(0);

      const left = await pool.query(
        `SELECT
           (SELECT count(*)::int FROM "${schema}".scheduler
             WHERE queue = $1 AND scheduler_id = $2) AS schedulers,
           (SELECT count(*)::int FROM "${schema}".job
             WHERE queue = $1 AND scheduler_id = $2) AS jobs`,
        [queue, removeScheduler],
      );
      console.log(
        JSON.stringify(
          (
            await pool.query(
              `SELECT id,state,scheduler_id FROM "${schema}".job WHERE queue=$1`,
              [queue],
            )
          ).rows,
        ),
        JSON.stringify(
          (await pool.query(`SELECT * FROM "${schema}".scheduler`)).rows,
        ),
      );
      expect(left.rows[0]).toEqual({ schedulers: 0, jobs: 0 });
    } finally {
      await upserter.query('ROLLBACK').catch(() => undefined);
      upserter.release();
      await removal?.catch(() => undefined);
      remover.release();
    }
  });

  it('does not wait for the lock of another scheduler', async () => {
    const holder = await holdLock();
    const other = await pool.connect();
    try {
      // Bound the call itself: if schedulers ever shared a lock it would
      // error out here instead of hanging until the suite times out.
      await other.query('SET statement_timeout = 5000');
      const { rows } = await other.query(
        `SELECT "${schema}".remove_job_scheduler($1, $2) AS removed`,
        [queue, 'other'],
      );
      expect(rows[0].removed).toBe(1);
    } finally {
      await holder.query('ROLLBACK').catch(() => undefined);
      holder.release();
      await other.query('RESET statement_timeout').catch(() => undefined);
      other.release();
    }
  });
});
