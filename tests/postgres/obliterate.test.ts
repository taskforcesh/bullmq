import {
  afterAll,
  afterEach,
  beforeAll,
  describe,
  expect,
  it,
  vi,
} from 'vitest';
import { randomUUID } from 'node:crypto';
import { Pool, PoolClient } from 'pg';
import {
  createPostgresBackend,
  FlowProducer,
  Queue,
  setDefaultBackendFactory,
  Worker,
} from '../../src';
import { getPostgresUrl } from './utils/postgres-url';

describe('PostgreSQL obliterate flow dependencies', () => {
  const schema = 'bullmq_obliterate_flow_test';
  const url = getPostgresUrl();
  let pool: Pool;
  let resources: { close(): Promise<void> }[] = [];
  let sessions: PoolClient[] = [];
  let queries: Promise<unknown>[] = [];

  async function session() {
    const client = await pool.connect();
    sessions.push(client);
    await client.query(`SET search_path TO "${schema}"`);
    await client.query("SET statement_timeout TO '5s'");
    const { rows } = await client.query<{ pid: number }>(
      'SELECT pg_backend_pid() AS pid',
    );
    return { client, pid: rows[0].pid };
  }

  function start(client: PoolClient, sql: string, args: unknown[] = []) {
    const query = client.query(sql, args);
    // Keep concurrent errors observable without unhandled rejections while
    // the test is inspecting lock waits. The caller still awaits the original.
    queries.push(query.catch((): void => undefined));
    return query;
  }

  async function blocked(pid: number, by?: number) {
    await vi.waitFor(
      async () => {
        const { rows } = await pool.query<{ blockers: number[] }>(
          'SELECT pg_blocking_pids($1) AS blockers',
          [pid],
        );
        if (by === undefined) {
          expect(rows[0].blockers.length).toBeGreaterThan(0);
        } else {
          expect(rows[0].blockers).toContain(by);
        }
      },
      { timeout: 2000 },
    );
  }

  function queue() {
    const q = new Queue(`flow-${randomUUID()}`, { connection: {} });
    resources.push(q);
    return q;
  }

  function flow() {
    const f = new FlowProducer({ connection: {} });
    resources.push(f);
    return f;
  }

  function worker(name: string) {
    const w = new Worker<unknown, unknown>(name, async () => 'done', {
      connection: {},
      autorun: false,
    });
    resources.push(w);
    return w;
  }

  async function dependencies(parentQueue: string, parentId: string) {
    const { rows } = await pool.query(
      `SELECT j.pending_deps,
        (SELECT count(*)::int FROM "${schema}".job_dependency d
          WHERE d.parent_queue = j.queue AND d.parent_id = j.id
            AND d.status = 'pending') AS pending_rows
       FROM "${schema}".job j WHERE j.queue = $1 AND j.id = $2`,
      [parentQueue, parentId],
    );
    return rows[0];
  }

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

  afterEach(async () => {
    // Release deliberate blockers even when an assertion fails. Query-level
    // timeouts bound a broken lock protocol, rather than hanging the suite.
    await Promise.all(sessions.map(client => client.query('ROLLBACK')));
    await Promise.all(resources.map(resource => resource.close()));
    await Promise.all(queries);
    sessions.forEach(client => client.release());
    sessions = [];
    queries = [];
    resources = [];
  });

  afterAll(async () => {
    setDefaultBackendFactory();
    await pool.query(`DROP SCHEMA IF EXISTS "${schema}" CASCADE`);
    await pool.end();
  });

  it.each([
    { children: 1, count: 1 },
    { children: 1, count: 100 },
    { children: 3, count: 1 },
    { children: 3, count: 100 },
  ])('releases a parent in another queue (%j)', async ({ children, count }) => {
    const parent = queue();
    const child = queue();
    const tree = await flow().add({
      name: 'parent',
      queueName: parent.name,
      children: Array.from({ length: children }, () => ({
        name: 'child',
        queueName: child.name,
      })),
    });
    await child.obliterate({ count });
    expect(await tree.job.getState()).toBe('waiting');
    expect(await dependencies(parent.name, tree.job.id!)).toEqual({
      pending_deps: 0,
      pending_rows: 0,
    });
    const { rows } = await pool.query(
      `SELECT event FROM "${schema}".event WHERE queue = $1 ORDER BY id`,
      [parent.name],
    );
    // Hard removal does not add a parent lifecycle event on Redis either.
    expect(rows.map(row => row.event)).toEqual(['added', 'waiting-children']);
    const next = await worker(parent.name).getNextJob('parent-token');
    expect(next?.id).toBe(tree.job.id);
  });

  it('keeps surviving children and only releases after the last queue is removed', async () => {
    const parent = queue();
    const first = queue();
    const second = queue();
    const tree = await flow().add({
      name: 'parent',
      queueName: parent.name,
      children: [first, second].map(q => ({
        name: 'child',
        queueName: q.name,
      })),
    });
    await first.obliterate();
    expect(await tree.job.getState()).toBe('waiting-children');
    expect(await dependencies(parent.name, tree.job.id!)).toEqual({
      pending_deps: 1,
      pending_rows: 1,
    });
    await second.obliterate();
    expect(await tree.job.getState()).toBe('waiting');
    expect(await dependencies(parent.name, tree.job.id!)).toEqual({
      pending_deps: 0,
      pending_rows: 0,
    });
  });

  it('leaves a released parent paused until its own queue resumes', async () => {
    const parent = queue();
    const child = queue();
    const tree = await flow().add({
      name: 'parent',
      queueName: parent.name,
      children: [{ name: 'child', queueName: child.name }],
    });
    await parent.pause();
    await child.obliterate();
    const w = worker(parent.name);
    expect(await w.getNextJob('paused', { block: false })).toBeUndefined();
    await parent.resume();
    expect((await w.getNextJob('resumed'))?.id).toBe(tree.job.id);
  });

  it('wakes an idle parent worker after releasing the last dependency', async () => {
    const parent = queue();
    const child = queue();
    const tree = await flow().add({
      name: 'parent',
      queueName: parent.name,
      children: [{ name: 'child', queueName: child.name }],
    });
    const w = worker(parent.name);
    let completed: string | undefined;
    const drained = new Promise<void>(resolve => w.once('drained', resolve));
    w.once('completed', job => {
      completed = job.id;
    });
    const running = w.run();
    queries.push(running.catch((): void => undefined));
    try {
      await drained;
      await child.obliterate();
      await vi.waitFor(() => expect(completed).toBe(tree.job.id), {
        timeout: 2000,
      });
    } finally {
      await w.close();
      await running;
    }
  });

  it("updates every affected parent while retaining another queue's dependencies", async () => {
    const parents = [queue(), queue(), queue()];
    const removed = queue();
    const survivor = queue();
    const f = flow();
    const trees = [];
    for (const parent of parents) {
      trees.push(
        await f.add({
          name: 'parent',
          queueName: parent.name,
          children: [removed, removed, survivor].map(q => ({
            name: 'child',
            queueName: q.name,
          })),
        }),
      );
    }
    await removed.obliterate({ count: 2 });
    for (let i = 0; i < trees.length; i++) {
      expect(await trees[i].job.getState()).toBe('waiting-children');
      expect(await dependencies(parents[i].name, trees[i].job.id!)).toEqual({
        pending_deps: 1,
        pending_rows: 1,
      });
    }
  });

  it('preserves processed child results when removing the remaining pending child', async () => {
    const parent = queue();
    const child = queue();
    const tree = await flow().add({
      name: 'parent',
      queueName: parent.name,
      children: [0, 1].map(() => ({ name: 'child', queueName: child.name })),
    });
    const completed = await worker(child.name).getNextJob('child-token');
    await completed!.moveToCompleted({ answer: 42 }, 'child-token', false);
    const values = await tree.job.getChildrenValues();
    expect(Object.values(values)).toEqual([{ answer: 42 }]);
    await child.obliterate({ count: 1 });
    expect(await tree.job.getChildrenValues()).toEqual(values);
    expect(await tree.job.getState()).toBe('waiting');
    expect(await dependencies(parent.name, tree.job.id!)).toEqual({
      pending_deps: 0,
      pending_rows: 0,
    });
  });

  it('deletes same-queue ancestors and releases their external parent across batches', async () => {
    const parent = queue();
    const child = queue();
    const tree = await flow().add({
      name: 'grandparent',
      queueName: parent.name,
      children: [
        {
          name: 'parent',
          queueName: child.name,
          opts: { jobId: 'z-parent' },
          children: [
            {
              name: 'child',
              queueName: child.name,
              opts: { jobId: 'a-child' },
            },
          ],
        },
      ],
    });
    await child.obliterate({ count: 1 });
    expect(await child.getJob('z-parent')).toBeUndefined();
    expect(await child.getJob('a-child')).toBeUndefined();
    expect(await tree.job.getState()).toBe('waiting');
    expect(await dependencies(parent.name, tree.job.id!)).toEqual({
      pending_deps: 0,
      pending_rows: 0,
    });
  });

  it('does not detach active children unless force is requested', async () => {
    const parent = queue();
    const child = queue();
    const tree = await flow().add({
      name: 'parent',
      queueName: parent.name,
      children: [{ name: 'child', queueName: child.name }],
    });
    await worker(child.name).getNextJob('active-token');
    await expect(child.obliterate()).rejects.toThrow('active jobs');
    expect(await dependencies(parent.name, tree.job.id!)).toEqual({
      pending_deps: 1,
      pending_rows: 1,
    });
    await child.obliterate({ force: true });
    expect(await tree.job.getState()).toBe('waiting');
  });

  it.each([false, true])(
    'serializes with a sibling finishing first (failure: %s)',
    async fail => {
      const parent = queue();
      const removed = queue();
      const sibling = queue();
      const tree = await flow().add({
        name: 'parent',
        queueName: parent.name,
        children: [
          { name: 'removed', queueName: removed.name },
          {
            name: 'sibling',
            queueName: sibling.name,
            opts: { ignoreDependencyOnFailure: true },
          },
        ],
      });
      const active = await worker(sibling.name).getNextJob('token');
      await removed.pause();
      const finish = await session();
      const deletion = await session();
      await finish.client.query('BEGIN');
      if (fail) {
        await finish.client.query(
          `SELECT move_to_failed($1, $2, 'token', 'failure', '[]'::jsonb,
             $3, false, NULL, NULL)`,
          [sibling.name, active!.id, Date.now()],
        );
      } else {
        await finish.client.query(
          `SELECT move_to_completed($1, $2, 'token', '{"ok":true}'::jsonb,
             $3, false, NULL, NULL)`,
          [sibling.name, active!.id, Date.now()],
        );
      }
      const deleting = start(
        deletion.client,
        'SELECT obliterate($1, 100, false) AS cursor',
        [removed.name],
      );
      await blocked(deletion.pid, finish.pid);
      await finish.client.query('COMMIT');
      expect((await deleting).rows[0].cursor).toBe(0);
      expect(await tree.job.getState()).toBe('waiting');
      expect(await dependencies(parent.name, tree.job.id!)).toEqual({
        pending_deps: 0,
        pending_rows: 0,
      });
    },
  );

  it('blocks a sibling finalizer before job locks when deletion starts first', async () => {
    const parent = queue();
    const removed = queue();
    const sibling = queue();
    const tree = await flow().add({
      name: 'parent',
      queueName: parent.name,
      children: [
        { name: 'removed', queueName: removed.name },
        { name: 'sibling', queueName: sibling.name },
      ],
    });
    const active = await worker(sibling.name).getNextJob('token');
    await removed.add('dedup-gate', {}, { deduplication: { id: 'gate' } });
    await removed.pause();
    const gate = await session();
    const deletion = await session();
    const finish = await session();
    await gate.client.query('BEGIN');
    await gate.client.query(
      "SELECT dedup_id FROM dedup WHERE queue = $1 AND dedup_id = 'gate' FOR UPDATE",
      [removed.name],
    );
    const deleting = start(
      deletion.client,
      'SELECT obliterate($1, 100, false) AS cursor',
      [removed.name],
    );
    await blocked(deletion.pid, gate.pid);
    const finishing = start(
      finish.client,
      `SELECT move_to_completed($1, $2, 'token', '{}'::jsonb,
         $3, false, NULL, NULL)`,
      [sibling.name, active!.id, Date.now()],
    );
    await blocked(finish.pid, deletion.pid);
    await gate.client.query(
      'SELECT id FROM job WHERE queue = $1 AND id = $2 FOR UPDATE NOWAIT',
      [sibling.name, active!.id],
    );
    await gate.client.query('COMMIT');
    await Promise.all([deleting, finishing]);
    expect(await tree.job.getState()).toBe('waiting');
    expect(await dependencies(parent.name, tree.job.id!)).toEqual({
      pending_deps: 0,
      pending_rows: 0,
    });
  });

  it('serializes two child queue deletions sharing a parent without double release', async () => {
    const parent = queue();
    const first = queue();
    const second = queue();
    const tree = await flow().add({
      name: 'parent',
      queueName: parent.name,
      children: [first, second].map(q => ({
        name: 'child',
        queueName: q.name,
      })),
    });
    await Promise.all([first.pause(), second.pause()]);
    const gate = await session();
    const a = await session();
    const b = await session();
    await gate.client.query('BEGIN');
    await gate.client.query(
      "SELECT pg_advisory_xact_lock_shared(hashtext('bullmq:finalization'), hashtext($1))",
      [parent.name],
    );
    const deletingA = start(a.client, 'SELECT obliterate($1, 100, false)', [
      first.name,
    ]);
    const deletingB = start(b.client, 'SELECT obliterate($1, 100, false)', [
      second.name,
    ]);
    await blocked(a.pid);
    await blocked(b.pid);
    await gate.client.query('COMMIT');
    await Promise.all([deletingA, deletingB]);
    expect(await tree.job.getState()).toBe('waiting');
    expect(await dependencies(parent.name, tree.job.id!)).toEqual({
      pending_deps: 0,
      pending_rows: 0,
    });
    const { rows: before } = await pool.query(
      `SELECT seq FROM "${schema}".job WHERE queue = $1`,
      [parent.name],
    );
    await first.obliterate();
    await second.obliterate();
    const { rows: after } = await pool.query(
      `SELECT seq FROM "${schema}".job WHERE queue = $1`,
      [parent.name],
    );
    expect(after).toEqual(before);
  });

  it('orders locks for concurrent deletions with parent links in both directions', async () => {
    const aQueue = queue();
    const bQueue = queue();
    const f = flow();
    await f.add({
      name: 'a-parent',
      queueName: aQueue.name,
      children: [{ name: 'b-child', queueName: bQueue.name }],
    });
    await f.add({
      name: 'b-parent',
      queueName: bQueue.name,
      children: [{ name: 'a-child', queueName: aQueue.name }],
    });
    await Promise.all([aQueue.pause(), bQueue.pause()]);
    const gate = await session();
    const a = await session();
    const b = await session();
    const { rows } = await pool.query<{ key: number }>(
      'SELECT LEAST(hashtext($1), hashtext($2)) AS key',
      [aQueue.name, bQueue.name],
    );
    await gate.client.query('BEGIN');
    await gate.client.query(
      "SELECT pg_advisory_xact_lock(hashtext('bullmq:finalization'), $1)",
      [rows[0].key],
    );
    const deletingA = start(a.client, 'SELECT obliterate($1, 100, false)', [
      aQueue.name,
    ]);
    const deletingB = start(b.client, 'SELECT obliterate($1, 100, false)', [
      bQueue.name,
    ]);
    await blocked(a.pid);
    await blocked(b.pid);
    await gate.client.query('COMMIT');
    await Promise.all([deletingA, deletingB]);
    const { rows: counts } = await pool.query(
      `SELECT (SELECT count(*)::int FROM "${schema}".job WHERE queue = ANY($1)) AS jobs,
        (SELECT count(*)::int FROM "${schema}".job_dependency WHERE parent_queue = ANY($1)) AS deps`,
      [[aQueue.name, bQueue.name]],
    );
    expect(counts[0]).toEqual({ jobs: 0, deps: 0 });
  });

  it('retries queue discovery when a producer adds a new parent while deletion waits', async () => {
    const names = [queue(), queue()];
    await Promise.all(names.map(q => q.waitUntilReady()));
    const { rows } = await pool.query<{ queue: string }>(
      'SELECT unnest($1::text[]) AS queue ORDER BY hashtext(unnest($1::text[]))',
      [names.map(q => q.name)],
    );
    const parent = names.find(q => q.name === rows[0].queue)!;
    const child = names.find(q => q !== parent)!;
    await child.pause();
    const producer = await session();
    const deletion = await session();
    const parentGate = await session();
    await producer.client.query('BEGIN');
    await producer.client.query(
      "SELECT pg_advisory_xact_lock_shared(hashtext('bullmq:finalization'), hashtext($1))",
      [child.name],
    );
    const deleting = start(
      deletion.client,
      'SELECT obliterate($1, 100, false) AS cursor',
      [child.name],
    );
    await blocked(deletion.pid, producer.pid);
    await producer.client.query('SELECT * FROM add_flow($1::jsonb)', [
      JSON.stringify([
        {
          queue: parent.name,
          id: 'parent',
          name: 'parent',
          addToWaitingChildren: true,
        },
        {
          queue: child.name,
          id: 'child',
          name: 'child',
          parentQueue: parent.name,
          parentId: 'parent',
          parentKey: `${parent.name}:parent`,
        },
      ]),
    ]);
    await parentGate.client.query('BEGIN');
    const lockingParent = start(
      parentGate.client,
      "SELECT pg_advisory_xact_lock(hashtext('bullmq:finalization'), hashtext($1))",
      [parent.name],
    );
    await blocked(parentGate.pid, producer.pid);
    await producer.client.query('COMMIT');
    await lockingParent;
    await blocked(deletion.pid, parentGate.pid);
    // Retry must release the old higher queue key before waiting for the new
    // lower parent key. Otherwise a producer can deadlock with this operation.
    const { rows: lock } = await pool.query<{ available: boolean }>(
      "SELECT pg_try_advisory_xact_lock(hashtext('bullmq:finalization'), hashtext($1)) AS available",
      [child.name],
    );
    expect(lock[0].available).toBe(true);
    await parentGate.client.query('COMMIT');
    expect((await deleting).rows[0].cursor).toBe(0);
    expect(await parent.getJobState('parent')).toBe('waiting');
    expect(await dependencies(parent.name, 'parent')).toEqual({
      pending_deps: 0,
      pending_rows: 0,
    });
  });
});
