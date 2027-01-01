import { EventEmitter } from 'node:events';
import { describe, expect, it, vi } from 'vitest';
import { PostgresConnection } from '../src/postgres/postgres-connection';
import { PostgresQueueBackend } from '../src/postgres/postgres-queue-backend';
import { PostgresRelayBackend } from '../src/postgres/postgres-relay-backend';

/**
 * DB-independent unit tests for the dedicated `LISTEN` client recovery path
 * (the latent risk uncovered while delegating `maximumBlockTimeout`).
 *
 * A `LISTEN` subscription lives on one specific connection. If that connection
 * drops silently, the memoized client is dead and every re-`LISTEN` on it is
 * lost — so a worker could stop receiving NOTIFYs until its next poll. With the
 * Postgres `maximumBlockTimeout` now up to an hour, that window is far too long,
 * so a dropped LISTEN client must be detected (keepAlive) and rebuilt.
 *
 * These drive the logic with fakes (no `pg`, no database).
 */

class FakeStandaloneClient extends EventEmitter {
  connect = vi.fn().mockResolvedValue(undefined);
  query = vi.fn().mockResolvedValue({ rows: [] });
  end = vi.fn().mockResolvedValue(undefined);

  constructor(public readonly config: any) {
    super();
  }
}

/**
 * Builds a `PostgresConnection` instance wired to a fake `pg` module so the
 * standalone `LISTEN` client path can be exercised without a real database.
 */
function makeStandaloneConnection(): {
  connection: PostgresConnection;
  createdClients: FakeStandaloneClient[];
} {
  const connection = Object.create(
    PostgresConnection.prototype,
  ) as PostgresConnection;
  EventEmitter.call(connection);

  const createdClients: FakeStandaloneClient[] = [];
  const anyConn = connection as any;
  class ClientCtor extends FakeStandaloneClient {
    constructor(config: any) {
      super(config);
      createdClients.push(this);
    }
  }
  anyConn.pgModule = { Client: ClientCtor };
  anyConn.listenClientConfig = { connectionString: 'postgres://fake/db' };
  anyConn.listenClientPromise = undefined;
  anyConn.listenClient = undefined;
  anyConn.listenClientIsStandalone = false;
  anyConn.closing = undefined;

  return { connection, createdClients };
}

/**
 * Builds a `PostgresConnection` wired to a fake user-supplied `pg.Pool`, whose
 * checked-out client exposes (or not) an underlying socket.
 */
function makePooledConnection({ withSocket = true } = {}): {
  connection: PostgresConnection;
  socket: { setKeepAlive: ReturnType<typeof vi.fn> };
  client: { release: ReturnType<typeof vi.fn> };
} {
  const connection = Object.create(
    PostgresConnection.prototype,
  ) as PostgresConnection;
  EventEmitter.call(connection);

  const socket = { setKeepAlive: vi.fn() };
  class FakePoolClient extends EventEmitter {
    query = vi.fn().mockResolvedValue({ rows: [] });
    release = vi.fn();
    connection = withSocket ? { stream: socket } : undefined;
  }
  const client = new FakePoolClient();

  const anyConn = connection as any;
  anyConn.pgModule = undefined;
  anyConn.listenClientConfig = undefined;
  anyConn.listenClientPromise = undefined;
  anyConn.listenClient = undefined;
  anyConn.listenClientIsStandalone = false;
  anyConn.listenClientKeepAlive = false;
  anyConn.closing = undefined;
  anyConn.pool = { connect: async () => client };

  return { connection, socket, client };
}

describe('PostgresConnection LISTEN client recovery', () => {
  it('enables TCP keepAlive on the dedicated standalone LISTEN client', async () => {
    const { connection, createdClients } = makeStandaloneConnection();

    await connection.getListenClient();

    expect(createdClients).toHaveLength(1);
    expect(createdClients[0].config).toMatchObject({ keepAlive: true });
    expect(connection.hasListenClientKeepAlive).toBe(true);
  });

  it('enables TCP keepAlive on a client checked out of a user-supplied pool', async () => {
    const { connection, socket } = makePooledConnection();

    await connection.getListenClient();

    expect(socket.setKeepAlive).toHaveBeenCalledWith(true, expect.any(Number));
    expect(connection.hasListenClientKeepAlive).toBe(true);
  });

  it('destroys the pooled LISTEN client on close', async () => {
    const { connection, client } = makePooledConnection();

    await connection.getListenClient();
    await connection.close();

    expect(client.release).toHaveBeenCalledWith(true);
  });

  it('reports no keepalive when a pooled client socket cannot be adjusted', async () => {
    const { connection } = makePooledConnection({ withSocket: false });

    await connection.getListenClient();

    // The backend must then fall back to a conservative block timeout.
    expect(connection.hasListenClientKeepAlive).toBe(false);
  });

  it('re-applies the LISTEN client name after the client is rebuilt', async () => {
    const { connection, createdClients } = makeStandaloneConnection();

    await connection.setListenClientName('worker-name');
    const first = await connection.getListenClient();
    first.emit('error', new Error('drop'));

    const second = (await connection.getListenClient()) as FakeStandaloneClient;
    expect(createdClients).toHaveLength(2);
    expect(second.query).toHaveBeenCalledWith(
      `SELECT set_config('application_name', $1, false)`,
      ['worker-name'],
    );
  });

  it('invalidates the memoized client and rebuilds it after a fatal error', async () => {
    const { connection, createdClients } = makeStandaloneConnection();

    const first = await connection.getListenClient();
    expect(createdClients).toHaveLength(1);

    // The dedicated connection drops (surfaced as a socket 'error').
    first.emit('error', new Error('connection terminated unexpectedly'));

    // The broken standalone client is torn down...
    expect(
      (first as unknown as FakeStandaloneClient).end,
    ).toHaveBeenCalledTimes(1);

    // ...and the next request establishes a brand new client.
    const second = await connection.getListenClient();
    expect(createdClients).toHaveLength(2);
    expect(second).not.toBe(first);
  });

  it('emits "listenerinvalidated" when the LISTEN client dies', async () => {
    const { connection } = makeStandaloneConnection();
    const onInvalidated = vi.fn();
    connection.on('listenerinvalidated', onInvalidated);

    const client = await connection.getListenClient();
    client.emit('error', new Error('boom'));

    expect(onInvalidated).toHaveBeenCalledTimes(1);
  });

  it('ignores a stale error from an already-replaced client', async () => {
    const { connection, createdClients } = makeStandaloneConnection();

    const first = await connection.getListenClient();
    first.emit('error', new Error('first drop'));
    const second = await connection.getListenClient();
    expect(createdClients).toHaveLength(2);

    const onInvalidated = vi.fn();
    connection.on('listenerinvalidated', onInvalidated);

    // A late error from the already-discarded first client must not touch the
    // current (second) client's memo.
    first.emit('error', new Error('late duplicate drop'));

    expect(onInvalidated).not.toHaveBeenCalled();
    const third = await connection.getListenClient();
    expect(third).toBe(second);
    expect(createdClients).toHaveLength(2);
  });

  it('does not invalidate while the connection is closing', async () => {
    const { connection, createdClients } = makeStandaloneConnection();

    const client = await connection.getListenClient();
    (connection as any).closing = Promise.resolve();

    const onInvalidated = vi.fn();
    connection.on('listenerinvalidated', onInvalidated);

    client.emit('error', new Error('drop during close'));

    expect(onInvalidated).not.toHaveBeenCalled();
    // The in-flight close() owns teardown, so the error handler must not end it.
    expect(
      (client as unknown as FakeStandaloneClient).end,
    ).not.toHaveBeenCalled();
  });

  it('does not memoize a failed connect, so the next call establishes a fresh client', async () => {
    const { connection, createdClients } = makeStandaloneConnection();
    const anyConn = connection as any;
    const Client = anyConn.pgModule.Client;
    anyConn.pgModule = {
      Client: class extends Client {
        constructor(config: any) {
          super(config);
          if (createdClients.length === 1) {
            // Postgres is not accepting connections yet (e.g. mid-restart).
            this.connect.mockRejectedValue(new Error('connect ECONNREFUSED'));
          }
        }
      },
    };

    await expect(connection.getListenClient()).rejects.toThrow(
      'connect ECONNREFUSED',
    );

    const client = await connection.getListenClient();
    expect(createdClients).toHaveLength(2);
    expect(client).toBe(createdClients[1]);
  });

  it('does not memoize a failed checkout from a user-supplied pool', async () => {
    const { connection } = makePooledConnection();
    const anyConn = connection as any;
    const connect = vi
      .fn()
      .mockRejectedValueOnce(new Error('connect ECONNREFUSED'))
      .mockImplementation(anyConn.pool.connect);
    anyConn.pool.connect = connect;

    await expect(connection.getListenClient()).rejects.toThrow(
      'connect ECONNREFUSED',
    );

    await expect(connection.getListenClient()).resolves.toBeDefined();
    expect(connect).toHaveBeenCalledTimes(2);
  });

  it('shares one in-flight connect between concurrent callers, even when it fails', async () => {
    const { connection } = makePooledConnection();
    const anyConn = connection as any;
    const connect = vi
      .fn()
      .mockRejectedValue(new Error('connect ECONNREFUSED'));
    anyConn.pool.connect = connect;

    const results = await Promise.allSettled([
      connection.getListenClient(),
      connection.getListenClient(),
    ]);

    expect(results.map(result => result.status)).toEqual([
      'rejected',
      'rejected',
    ]);
    expect(connect).toHaveBeenCalledTimes(1);
  });
});

describe('PostgresRelayBackend LISTEN client recovery', () => {
  it('retries LISTEN when the client is invalidated during identity lookup', async () => {
    const backend = new PostgresRelayBackend({
      connection: { connectionString: 'postgres://fake/db' },
      namespace: 'test',
      nodeId: 'node',
    });
    const connection = (backend as any).connection as PostgresConnection;
    const firstClient = new EventEmitter() as any;
    const replacementClient = new EventEmitter() as any;
    let invalidated = false;
    let listenClient = firstClient;
    firstClient.query = vi
      .fn()
      .mockImplementation(() =>
        invalidated
          ? Promise.reject(new Error('listener invalidated'))
          : Promise.resolve({ rows: [] }),
      );
    replacementClient.query = vi.fn().mockResolvedValue({ rows: [] });

    vi.spyOn(connection, 'waitUntilReady').mockResolvedValue();
    vi.spyOn(connection, 'getListenClient').mockImplementation(
      async () => listenClient,
    );
    vi.spyOn(connection, 'setListenClientName').mockResolvedValue();
    vi.spyOn(backend as any, 'getConnectionIdentity').mockImplementation(
      async () => {
        if (!invalidated) {
          invalidated = true;
          listenClient = replacementClient;
          connection.emit('listenerinvalidated');
        }
        return { database: 'db', schema: 'public' };
      },
    );

    try {
      await expect((backend as any).ensureListening()).rejects.toThrow(
        'listener invalidated',
      );
      expect((backend as any).listening).toBe(false);

      await expect((backend as any).ensureListening()).resolves.toBe(
        replacementClient,
      );
      expect(replacementClient.query).toHaveBeenCalledTimes(1);
      expect((backend as any).listening).toBe(true);
    } finally {
      await backend.close();
    }
  });
});

describe('PostgresQueueBackend LISTEN client recovery', () => {
  it('re-subscribes and wakes the blocking wait when the LISTEN client is invalidated', () => {
    const connection = new EventEmitter() as unknown as PostgresConnection;
    (connection as any).schema = 'bullmq';

    const backend = new PostgresQueueBackend(
      connection,
      'test-queue',
      {} as any,
      true,
    );

    const anyBackend = backend as any;
    anyBackend.listening = true;
    anyBackend.listeningEvents = true;
    const cancelWait = vi.fn();
    const cancelEventWait = vi.fn();
    anyBackend.cancelWait = cancelWait;
    anyBackend.cancelEventWait = cancelEventWait;

    connection.emit('listenerinvalidated');

    // Flags reset so the next ensureListening/ensureListeningEvents re-issues
    // LISTEN on the freshly rebuilt client...
    expect(anyBackend.listening).toBe(false);
    expect(anyBackend.listeningEvents).toBe(false);
    // ...and any in-flight wait (parked on the dead client) is woken so the
    // worker loop re-enters waitForJob/readEvents.
    expect(cancelWait).toHaveBeenCalledTimes(1);
    expect(cancelEventWait).toHaveBeenCalledTimes(1);
  });

  it('caps maximumBlockTimeout when the LISTEN connection has no keepalive', () => {
    const connection = new EventEmitter() as unknown as PostgresConnection;
    (connection as any).schema = 'bullmq';
    (connection as any).listenClientKeepAlive = true;
    Object.defineProperty(connection, 'hasListenClientKeepAlive', {
      get() {
        return (this as any).listenClientKeepAlive;
      },
    });

    const backend = new PostgresQueueBackend(
      connection,
      'test-queue',
      {} as any,
      true,
    );

    expect(backend.maximumBlockTimeout).toBe(3600);

    // Without keepalive a silent drop could go unnoticed for the whole block,
    // so the ceiling falls back to the conservative Redis-like 10s.
    (connection as any).listenClientKeepAlive = false;
    expect(backend.maximumBlockTimeout).toBe(10);
  });

  it('re-probes events after attaching listener so missed NOTIFY wakes readEvents', async () => {
    const connection = new EventEmitter() as unknown as PostgresConnection;
    const fakeClient = new EventEmitter() as any;
    fakeClient.query = vi.fn().mockResolvedValue({ rows: [] });
    let resolveListen!: (client: any) => void;
    (connection as any).schema = 'bullmq';
    (connection as any).isClosing = false;
    (connection as any).getListenClient = vi.fn(
      () =>
        new Promise(resolve => {
          resolveListen = resolve;
        }),
    );

    const backend = new PostgresQueueBackend(
      connection,
      'test-queue',
      {} as any,
      true,
    );
    const anyBackend = backend as any;
    let eventRows: any[] = [];
    anyBackend.run = vi.fn(async (cmd: string) => {
      if (cmd === 'read_events') {
        return { rows: eventRows };
      }
      return { rows: [] };
    });

    const readPromise = backend.readEvents('0', 10000);
    await vi.waitFor(() => {
      expect((connection as any).getListenClient).toHaveBeenCalledTimes(1);
    });

    // Event is committed while ensureListeningEvents is still in flight; its
    // NOTIFY fires before client.on('notification') is attached.
    eventRows = [{ id: '1', event: 'completed', data: { jobId: '42' } }];
    resolveListen(fakeClient);

    const outcome = await Promise.race([
      readPromise,
      new Promise(resolve => setTimeout(() => resolve('TIMED_OUT'), 200)),
    ]);

    expect(outcome).not.toBe('TIMED_OUT');
    expect(outcome).toEqual([
      ['events', [['1', ['event', 'completed', 'jobId', '42']]]],
    ]);
    // Clean up any dangling wait if the test failed
    anyBackend.cancelEventWait?.();
  });

  it('does not hang on close when disconnect runs while ensureListeningEvents is in flight', async () => {
    const connection = new EventEmitter() as unknown as PostgresConnection;
    const fakeClient = new EventEmitter() as any;
    fakeClient.query = vi.fn().mockResolvedValue({ rows: [] });
    let resolveListen!: (client: any) => void;
    (connection as any).schema = 'bullmq';
    (connection as any).isClosing = false;
    (connection as any).disconnect = vi.fn().mockResolvedValue(undefined);
    (connection as any).getListenClient = vi.fn(
      () =>
        new Promise(resolve => {
          resolveListen = resolve;
        }),
    );

    const backend = new PostgresQueueBackend(
      connection,
      'test-queue',
      {} as any,
      true,
    );
    const anyBackend = backend as any;
    anyBackend.run = vi.fn(async () => ({ rows: [] }));

    const readPromise = backend.readEvents('0', 10000);
    await vi.waitFor(() => {
      expect((connection as any).getListenClient).toHaveBeenCalledTimes(1);
    });

    // Close starts while ensureListeningEvents is still awaiting.
    (connection as any).isClosing = true;
    await backend.disconnect();
    resolveListen(fakeClient);

    const outcome = await Promise.race([
      readPromise,
      new Promise(resolve => setTimeout(() => resolve('TIMED_OUT'), 200)),
    ]);

    expect(outcome).toBeNull();
    anyBackend.cancelEventWait?.();
  });
});
