import { randomUUID } from 'node:crypto';
import { Pool } from 'pg';
import { expect, it, vi } from 'vitest';
import { createPostgresBackend, withBackend } from '../../src';
import { PgListenClient, PgNotification } from '../../src/postgres/pg-types';
import { getPostgresUrl } from './utils/postgres-url';

async function within<T>(promise: Promise<T>, message: string): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    return await Promise.race([
      promise,
      new Promise<never>((_, reject) => {
        timer = setTimeout(() => reject(new Error(message)), 2_000);
      }),
    ]);
  } finally {
    clearTimeout(timer);
  }
}

it('delivers an event notified before the read installs its handler', async () => {
  const schema = `event_read_${randomUUID().replace(/-/g, '')}`;
  const connection = {
    connectionString: getPostgresUrl(),
    schema,
    migrate: true,
  };
  const qname = 'race';
  const bound = withBackend(createPostgresBackend);
  const producer = new bound.QueueEventsProducer(qname, { connection });
  const events = new bound.QueueEvents(qname, {
    connection,
    autorun: false,
    lastEventId: '0',
    blockingTimeout: 10_000,
  });
  const backend = events.getBackend();
  const original = (backend as any).ensureListeningEvents.bind(backend);
  const errors: Error[] = [];
  events.on('error', error => errors.push(error));
  let running: Promise<void> | undefined;
  try {
    await producer.waitUntilReady();
    await events.waitUntilReady();
    // Use the real LISTEN socket. Hold the return until PostgreSQL itself
    // delivers NOTIFY, so the event reader cannot have installed its handler.
    vi.spyOn(backend as any, 'ensureListeningEvents').mockImplementationOnce(
      async () => {
        const client: PgListenClient = await original();
        const notified = new Promise<void>(resolve => {
          const onNotify = (msg: PgNotification) => {
            if (msg.channel === 'bullmq_events' && msg.payload === qname) {
              client.removeListener('notification', onNotify);
              resolve();
            }
          };
          client.on('notification', onNotify);
        });
        await producer.publishEvent({
          eventName: 'custom',
          value: 'committed',
        });
        await within(notified, 'PostgreSQL did not deliver NOTIFY');
        return client;
      },
    );

    const delivered = new Promise<unknown>(resolve => {
      events.on('custom' as any, (args: unknown) => resolve(args));
    });
    running = events.run().catch(error => {
      errors.push(error);
    });
    // Allow a generous bound for CI, still far below the blocking timeout.
    expect(await within(delivered, 'missed notification')).toEqual({
      value: 'committed',
    });
    // The consumer starts its next read using the delivered event ID.
    // Wait for it to block before closing, rather than racing setup.
    await vi.waitFor(() =>
      expect((backend as any).cancelEventWait).toBeTypeOf('function'),
    );
    expect(errors).toEqual([]);
  } finally {
    vi.restoreAllMocks();
    await events.close();
    await running;
    await producer.close();
    const pool = new Pool({ connectionString: getPostgresUrl() });
    try {
      await pool.query(`DROP SCHEMA IF EXISTS "${schema}" CASCADE`);
    } finally {
      await pool.end();
    }
  }
});

it('finishes the QueueEvents loop when close races with LISTEN setup', async () => {
  const schema = `event_close_${randomUUID().replace(/-/g, '')}`;
  const connection = {
    connectionString: getPostgresUrl(),
    schema,
    migrate: true,
  };
  const { QueueEvents } = withBackend(createPostgresBackend);
  const events = new QueueEvents('race', {
    connection,
    autorun: false,
    lastEventId: '0',
    blockingTimeout: 10_000,
  });
  const backend = events.getBackend();
  const original = (backend as any).ensureListeningEvents.bind(backend);
  let listening!: () => void;
  const acquired = new Promise<void>(resolve => {
    listening = resolve;
  });
  let release!: () => void;
  const gate = new Promise<void>(resolve => {
    release = resolve;
  });
  let running: Promise<void> | undefined;
  try {
    await events.waitUntilReady();
    vi.spyOn(backend as any, 'ensureListeningEvents').mockImplementationOnce(
      async () => {
        const client = await original();
        listening();
        await gate;
        return client;
      },
    );
    running = events.run();
    await within(acquired, 'LISTEN setup did not start');
    await events.close();
    release();
    await within(running, 'QueueEvents loop did not stop');
  } finally {
    release();
    vi.restoreAllMocks();
    await events.close();
    // If the regression is present, release its orphaned timer so the
    // test does not have to wait for the full blocking timeout.
    (backend as any).cancelEventWait?.();
    await running;
    const pool = new Pool({ connectionString: getPostgresUrl() });
    try {
      await pool.query(`DROP SCHEMA IF EXISTS "${schema}" CASCADE`);
    } finally {
      await pool.end();
    }
  }
});
