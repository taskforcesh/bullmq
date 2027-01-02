import { randomUUID } from 'node:crypto';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import {
  ConnectionClosedError,
  createValkeyGlideClient,
  Queue,
  Relay,
  Worker,
} from '../src/classes';
import { IRedisClient } from '../src/interfaces';

const glide = (() => {
  try {
    return require('@valkey/valkey-glide');
  } catch {
    return undefined;
  }
})();
const port = Number(process.env.GLIDE_CLUSTER_PORT);
const delay = (ms: number) => new Promise(resolve => setTimeout(resolve, ms));

// Opt in with GLIDE_CLUSTER_PORT pointing to a real cluster seed. Each test
// uses unique keys. SCRIPT FLUSH requires an isolated test cluster.
describe.skipIf(!glide || !port)('Valkey Glide cluster multiplexing', () => {
  let client: IRedisClient;
  let raw: any;
  let tag: string;
  const duplicates: IRedisClient[] = [];
  beforeEach(async () => {
    raw = await glide.GlideClusterClient.createClient({
      addresses: [{ host: '127.0.0.1', port }],
      inflightRequestsLimit: 4,
      requestTimeout: 5000,
    });
    client = createValkeyGlideClient(raw);
    await client.connect();
    tag = randomUUID();
  });
  afterEach(async () => {
    for (const duplicate of duplicates.splice(0)) {
      await duplicate.quit();
    }
    await client.quit();
  });

  it('queues excess concurrent requests across slots and reconnects after close', async () => {
    const keys = Array.from({ length: 120 }, (_, i) => `multiplex-${tag}-${i}`);
    await Promise.all(keys.map((key, i) => client.set(key, String(i))));
    expect(await Promise.all(keys.map(key => client.get(key)))).toEqual(
      keys.map((_, i) => String(i)),
    );
    const customCommand = raw.customCommand.bind(raw);
    let release: () => void;
    let started: () => void;
    const gate = new Promise<void>(resolve => {
      release = resolve;
    });
    const admitted = new Promise<void>(resolve => {
      started = resolve;
    });
    raw.customCommand = async (...args: any[]) => {
      const reply = await customCommand(...args);
      started();
      await gate;
      return reply;
    };
    const pending = client.get(keys[0]);
    await admitted;
    client.disconnect();
    await expect(client.get(keys[0])).rejects.toBeInstanceOf(
      ConnectionClosedError,
    );
    const reconnected = client.connect();
    release();
    expect(await pending).toBe('0');
    await reconnected;
    expect(await client.get(keys[0])).toBe('0');
    await Promise.all(keys.map(key => client.del(key)));
  });

  it('loads scripts on every owner and recovers from NOSCRIPT', async () => {
    client.defineCommand('owner', {
      numberOfKeys: 1,
      lua: 'return redis.call("INCR", KEYS[1])',
    });
    const keys = Array.from({ length: 30 }, (_, i) => `script-${tag}-${i}`);
    expect(
      await Promise.all(keys.map(key => client.runCommand('owner', [key]))),
    ).toEqual(keys.map(() => 1));
    // These are isolated test cluster nodes. Flush all of them to force EVAL.
    await raw.customCommand(['SCRIPT', 'FLUSH'], { route: 'allPrimaries' });
    expect(
      await Promise.all(keys.map(key => client.runCommand('owner', [key]))),
    ).toEqual(keys.map(() => 2));
    await Promise.all(keys.map(key => client.del(key)));
  });

  it('executes atomic batches alongside commands on other slots', async () => {
    const key = `{${tag}}:batch`;
    const batch = client.multi().hset(key, { value: '1' }).hgetall(key);
    const [result] = await Promise.all([
      batch.exec(),
      client.set(`other-${tag}`, 'other'),
    ]);
    expect(result).toEqual([
      [null, 1],
      [null, { value: '1' }],
    ]);
    await client.del(key);
    await client.del(`other-${tag}`);
  });

  for (const kind of ['BZPOPMIN', 'XREAD'] as const) {
    it(`interrupts a duplicated ${kind} without losing the next notification`, async () => {
      const duplicate = client.duplicate({ connectionName: `block-${tag}` });
      duplicates.push(duplicate);
      await duplicate.connect();
      const key = `{${tag}}:${kind}`;
      const blocked =
        kind === 'BZPOPMIN'
          ? duplicate.bzpopmin(key, 0)
          : duplicate.xread([{ key, id: '$' }], { BLOCK: 0 });
      const rejected = expect(blocked).rejects.toBeInstanceOf(
        ConnectionClosedError,
      );
      await expect
        .poll(async () => {
          const lists = await raw.customCommand(['CLIENT', 'LIST'], {
            route: 'allPrimaries',
            decoder: 1,
          });
          return lists.some((entry: any) =>
            String(entry.value)
              .split('\n')
              .some(
                (line: string) =>
                  line.includes(`name=block-${tag} `) &&
                  line.includes('flags=b'),
              ),
          );
        })
        .toBe(true);
      await duplicate.quit();
      await rejected;
      // A stale blocked BZPOPMIN must not consume work after close.
      if (kind === 'BZPOPMIN') {
        await client.zadd(key, 1, 'notification');
        expect(await client.zrange(key, 0, -1)).toEqual(['notification']);
      }
      await client.del(key);
    });
  }

  it('removes a blocked relay connection on close', async () => {
    const namespace = `multiplex-${tag}`;
    const relay = new Relay({ connection: client, namespace });
    const other = new Relay({ connection: client, namespace });
    try {
      await relay.waitUntilReady();
      await other.waitUntilReady();
      await expect
        .poll(async () => (await other.getNodeConnections(relay.nodeId)).length)
        .toBeGreaterThan(0);
      await delay(100);
      await relay.close();
      await expect
        .poll(
          async () => (await other.getNodeConnections(relay.nodeId)).length,
          { timeout: 2000 },
        )
        .toBe(0);
    } finally {
      await relay.close();
      await other.close();
    }
  });

  it('adds and processes 3000 jobs with concurrency without losing states', async () => {
    const name = `{workload-${tag}}`;
    const queue = new Queue(name, { connection: client });
    const seen = new Set<string>();
    const errors: Error[] = [];
    const worker = new Worker(
      name,
      async job => {
        expect(seen.has(job.id)).toBe(false);
        seen.add(job.id);
        await job.updateProgress(100);
        return job.data.i;
      },
      { connection: client, concurrency: 20 },
    );
    worker.on('error', err => errors.push(err));
    try {
      for (let start = 0; start < 3000; start += 100) {
        await Promise.all(
          Array.from({ length: 100 }, (_, offset) =>
            queue.add('job', { i: start + offset }),
          ),
        );
      }
      await expect
        .poll(() => queue.getCompletedCount(), { timeout: 60000 })
        .toBe(3000);
      expect(seen.size).toBe(3000);
      expect(errors).toEqual([]);
      expect(
        await queue.getJobCounts('wait', 'active', 'failed', 'delayed'),
      ).toEqual({ wait: 0, active: 0, failed: 0, delayed: 0 });
      const jobs = await queue.getCompleted(0, -1);
      expect(jobs).toHaveLength(3000);
      expect(
        jobs.every(
          job => job.progress === 100 && job.returnvalue === job.data.i,
        ),
      ).toBe(true);
    } finally {
      await worker.close();
      await queue.obliterate({ force: true });
      await queue.close();
    }
  }, 90000);
});
