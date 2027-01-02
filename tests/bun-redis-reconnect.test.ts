/**
 * Hermetic regression tests for Bun adapter reconnect & watchdog recovery
 * after connection failures (#5385).
 *
 * Mock raw client — no Redis or Bun runtime required.
 *
 * Run with: npx vitest run --no-file-parallelism tests/bun-redis-reconnect.test.ts
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  BunRedisRawClient,
  createBunRedisClient,
} from '../src/classes/bun-redis-client';
import { ConnectionClosedError } from '../src/classes/errors/connection-closed-error';
import { RedisConnection } from '../src/classes/redis-connection';
import { RedisQueueBackend } from '../src/classes/redis-queue-backend';

type ConnectBehavior = () => Promise<void>;
type SendHandler = (command: string, args: any[]) => Promise<any>;

class MockBunRaw implements BunRedisRawClient {
  connected = false;
  onconnect: ((...args: any[]) => void) | null = null;
  onclose: ((...args: any[]) => void) | null = null;
  onerror: ((...args: any[]) => void) | null = null;

  constructor(
    private readonly nextConnectBehavior: () => ConnectBehavior,
    private readonly sendHandler: SendHandler = async () => 'PONG',
    private readonly duplicateQueue?: MockBunRaw[],
  ) {}

  async connect(): Promise<void> {
    const behavior = this.nextConnectBehavior();
    await behavior();
    this.connected = true;
    this.onconnect?.();
  }

  close(): void {
    this.connected = false;
  }

  async duplicate(): Promise<this> {
    if (this.duplicateQueue && this.duplicateQueue.length > 0) {
      return this.duplicateQueue.shift()! as unknown as this;
    }
    return new MockBunRaw(
      this.nextConnectBehavior,
      this.sendHandler,
      this.duplicateQueue,
    ) as unknown as this;
  }

  async send<T = any>(command: string, args: any[]): Promise<T> {
    if (!this.connected) {
      throw new Error('Connection is closed.');
    }
    return (await this.sendHandler(command, args)) as T;
  }

  async get(): Promise<string | null> {
    return null;
  }

  async smembers(): Promise<unknown[]> {
    return [];
  }

  async incr(): Promise<number> {
    return 0;
  }
}

describe('bun adapter watchdog & reconnect recovery (#5385)', () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  it('stays closed ("end") and schedules reconnect when connect() fails after disconnect()', async () => {
    let failConnects = false;
    const raw = new MockBunRaw(
      () => async () => {
        if (failConnects) {
          throw new Error('Connection timeout reached after 10000ms');
        }
      },
      undefined,
    );

    const client = createBunRedisClient(raw, { lazyConnect: true });
    await client.connect();
    expect(client.status).toBe('ready');

    // Simulate watchdog teardown (RedisConnection.disconnect(true) calls
    // client.disconnect() with no args) while Redis is still unreachable.
    failConnects = true;
    client.disconnect();
    expect(client.status).toBe('end');

    await expect(client.connect()).rejects.toThrow(
      'Connection timeout reached after 10000ms',
    );

    // Must NOT report 'ready' on a disconnected raw client.
    expect(client.status).toBe('end');
    expect((client as any).raw.connected).toBe(false);

    // Subsequent commands must reject immediately with ConnectionClosedError
    // instead of hitting a stale "ready" path.
    await expect(client.bzpopmin('bull:q:marker', 5)).rejects.toThrow(
      ConnectionClosedError,
    );

    // Redis comes back: auto-reconnect timer brings the client back to ready.
    failConnects = false;
    const readyPromise = new Promise<void>(resolve => {
      client.once('ready', () => resolve());
    });
    await readyPromise;

    expect(client.status).toBe('ready');
    expect((client as any).raw.connected).toBe(true);
    await client.quit();
  });

  it('keeps closed status across multiple failed reconnect retries until Redis recovers', async () => {
    vi.useFakeTimers();

    let connectAttempts = 0;
    const raw = new MockBunRaw(() => async () => {
      connectAttempts++;
      // Succeed on initial connect (#1), fail immediate reconnect (#2) and
      // first backoff retry (#3), then succeed on second backoff retry (#4).
      if (connectAttempts === 2 || connectAttempts === 3) {
        throw new Error('Connection timeout reached after 10000ms');
      }
    });

    const client = createBunRedisClient(raw, { lazyConnect: true });
    await client.connect();
    expect(client.status).toBe('ready');

    client.disconnect();
    await expect(client.connect()).rejects.toThrow(
      'Connection timeout reached after 10000ms',
    );
    expect(client.status).toBe('end');

    // First scheduled reconnect (~1000ms) fails too -> status remains 'end'.
    await vi.advanceTimersByTimeAsync(1000);
    expect(connectAttempts).toBe(3);
    expect(client.status).toBe('end');
    expect((client as any).raw.connected).toBe(false);

    // Second scheduled reconnect (~1000ms floor for exp(2)*100=738) succeeds.
    await vi.advanceTimersByTimeAsync(1000);
    expect(connectAttempts).toBe(4);
    expect(client.status).toBe('ready');
    expect((client as any).raw.connected).toBe(true);

    await client.quit();
  });

  it('recovers via RedisConnection.reconnect() after waitForJob watchdog hits a connect timeout (#5385)', async () => {
    const hangPromise = new Promise<any>(() => {});
    let allowConnect = true;

    const initialRaw = new MockBunRaw(
      () => async () => {},
      async command => {
        if (command === 'BZPOPMIN') {
          return hangPromise;
        }
        return 'PONG';
      },
    );

    const failingReconnectRaw = new MockBunRaw(() => async () => {
      if (!allowConnect) {
        throw new Error('Connection timeout reached after 10000ms');
      }
    });

    const recoveredRaw = new MockBunRaw(
      () => async () => {},
      async command => {
        if (command === 'BZPOPMIN') {
          return ['bull:q:marker', '0', '100'];
        }
        return 'PONG';
      },
    );

    // Override duplicate() sequence: first duplicate fails (during freeze),
    // second succeeds (after Redis comes back).
    const duplicates = [failingReconnectRaw, recoveredRaw];
    initialRaw.duplicate = async () => duplicates.shift()! as any;
    failingReconnectRaw.duplicate = async () => duplicates.shift()! as any;

    const adapter = createBunRedisClient(initialRaw, { lazyConnect: true });
    const connection = new RedisConnection(adapter as any, {
      skipVersionCheck: true,
    });
    connection.on('error', () => {});
    const client = await connection.client;
    expect(client.status).toBe('ready');

    // Freeze Redis before the watchdog reset attempts to reconnect.
    allowConnect = false;

    const fakeBackend = {
      closing: false,
      connection,
      blockingConnection: connection,
      reconnectBlocking: () => connection.reconnect(),
      queue: {
        blockingClient: Promise.resolve(client),
        keys: { marker: 'bull:q:marker' },
      },
    };

    // Short timeout so watchdog fires quickly (~1.05s), calling
    // resetBlockedConnection -> disconnect(true) -> reconnect() -> connect(),
    // which rejects with Bun's timeout and is swallowed by waitForJob.
    const waitResult = await (
      RedisQueueBackend.prototype.waitForJob as (
        this: unknown,
        blockTimeout: number,
      ) => Promise<unknown>
    ).call(fakeBackend, 0.05);

    expect(waitResult).toBe(null);
    // Critical #5385 assertion: client must NOT report 'ready' on a dead raw.
    expect(client.status).toBe('end');

    // Next waitForJob call hits bzpopmin -> ConnectionClosedError -> Worker calls
    // reconnectBlocking(). Now Redis is back, so reconnect() must reconnect
    // rather than short-circuiting on a bogus 'ready' status.
    await expect(client.bzpopmin('bull:q:marker', 5)).rejects.toThrow(
      ConnectionClosedError,
    );

    allowConnect = true;
    await connection.reconnect();
    expect(client.status).toBe('ready');
    expect(await client.bzpopmin('bull:q:marker', 5)).toEqual([
      'bull:q:marker',
      '0',
      '100',
    ]);

    await connection.close();
  });

  it('does not leak reconnect timers or reopen after quit() during an in-flight connect()', async () => {
    vi.useFakeTimers();

    let rejectConnect!: (err: Error) => void;
    let connectCalls = 0;

    const raw = new MockBunRaw(() => () => {
      connectCalls++;
      return new Promise<void>((_, reject) => {
        rejectConnect = reject;
      });
    });

    const client = createBunRedisClient(raw, { lazyConnect: true });
    const pendingConnect = client.connect();
    await client.quit();

    rejectConnect(new Error('Connection timeout reached after 10000ms'));
    await expect(pendingConnect).rejects.toThrow();

    expect(client.status).toBe('end');
    await vi.advanceTimersByTimeAsync(5000);
    // Must not schedule background reconnect after quit().
    expect(connectCalls).toBe(1);
    expect(client.status).toBe('end');
  });

  it('can reopen via connect() if disconnect() happened while an eager duplicate connect was pending', async () => {
    let shouldHangDup = false;
    let releaseFirst!: () => void;

    const raw = new MockBunRaw(() => async () => {
      if (shouldHangDup) {
        await new Promise<void>(resolve => {
          releaseFirst = resolve;
        });
      }
    });

    const primary = createBunRedisClient(raw);
    await primary.connect();

    shouldHangDup = true;
    const dup = primary.duplicate();
    // Yield once so constructor's eager connect() starts materialization/connect.
    await Promise.resolve();
    dup.disconnect();
    expect(dup.status).toBe('end');

    shouldHangDup = false;
    await dup.connect();
    expect(dup.status).toBe('ready');

    releaseFirst?.();
    await primary.quit();
    await dup.quit();
  });

  it('clears ready status on disconnect(true) even if the subsequent connect rejects', async () => {
    vi.useFakeTimers();

    let failReconnect = false;
    const raw = new MockBunRaw(() => async () => {
      if (failReconnect) {
        throw new Error('Connection refused');
      }
    });

    const client = createBunRedisClient(raw, { lazyConnect: true });
    await client.connect();
    expect(client.status).toBe('ready');

    failReconnect = true;
    client.disconnect(true);
    expect(client.status).toBe('end');

    await vi.advanceTimersByTimeAsync(1000);
    expect(client.status).toBe('end');

    failReconnect = false;
    await vi.advanceTimersByTimeAsync(1000);
    expect(client.status).toBe('ready');
    await client.quit();
  });

  it('shares a single duplicate() when connect() is called concurrently after disconnect()', async () => {
    let duplicateCalls = 0;
    let connectCalls = 0;

    const raw = new MockBunRaw(() => async () => {
      connectCalls++;
    });
    const origDuplicate = raw.duplicate.bind(raw);
    raw.duplicate = async () => {
      duplicateCalls++;
      await Promise.resolve();
      return origDuplicate();
    };

    const client = createBunRedisClient(raw, { lazyConnect: true });
    await client.connect();
    duplicateCalls = 0;
    connectCalls = 0;

    client.disconnect();
    await Promise.all([client.connect(), client.connect()]);

    expect(duplicateCalls).toBe(1);
    expect(connectCalls).toBe(1);
    expect(client.status).toBe('ready');
    await client.quit();
  });

  it('shares in-flight materialization when disconnect(true) retries before duplicate() resolves', async () => {
    vi.useFakeTimers();

    const primaryRaw = new MockBunRaw(() => async () => {});
    let releaseDup!: (raw: MockBunRaw) => void;
    let duplicateCalls = 0;

    primaryRaw.duplicate = () => {
      duplicateCalls++;
      return new Promise(resolve => {
        releaseDup = resolve as (raw: MockBunRaw) => void;
      });
    };

    const primary = createBunRedisClient(primaryRaw, { lazyConnect: true });
    await primary.connect();

    const dup = primary.duplicate();
    await Promise.resolve();
    dup.disconnect(true);

    await vi.advanceTimersByTimeAsync(1000);
    expect(duplicateCalls).toBe(1);

    const dupRaw = new MockBunRaw(() => async () => {});
    releaseDup(dupRaw);
    await vi.advanceTimersByTimeAsync(0);
    await Promise.resolve();

    expect(dup.status).toBe('ready');
    await primary.quit();
    await dup.quit();
  });

  it('ignores superseded _scheduleReconnect() rejection after disconnect(true)', async () => {
    vi.useFakeTimers();

    let rejectFirstRetry!: (err: Error) => void;
    let attempt = 0;
    const raw = new MockBunRaw(() => () => {
      attempt++;
      if (attempt === 2) {
        return new Promise<void>((_, reject) => {
          rejectFirstRetry = reject;
        });
      }
      return Promise.resolve();
    });

    const client = createBunRedisClient(raw, { lazyConnect: true });
    await client.connect();
    expect(client.status).toBe('ready');

    client.disconnect(true);
    await vi.advanceTimersByTimeAsync(1000);
    expect(attempt).toBe(2);

    // Supersede attempt 2 with a fresh disconnect(true) before attempt 2 rejects.
    client.disconnect(true);
    rejectFirstRetry(new Error('superseded failure'));
    await Promise.resolve();
    await Promise.resolve();

    await vi.advanceTimersByTimeAsync(1000);
    expect(attempt).toBe(3);
    expect(client.status).toBe('ready');
    await client.quit();
  });

  it('converts synchronous connect() throws into promise rejections and allows retries', async () => {
    let throwSync = true;
    const raw = new MockBunRaw(() => async () => {});
    raw.connect = () => {
      if (throwSync) {
        throw new Error('sync connect failure');
      }
      raw.connected = true;
      raw.onconnect?.();
      return Promise.resolve();
    };

    const client = createBunRedisClient(raw, { lazyConnect: true });
    await expect(client.connect()).rejects.toThrow('sync connect failure');
    expect(client.status).toBe('end');

    throwSync = false;
    await client.connect();
    expect(client.status).toBe('ready');
    await client.quit();
  });

  it('does not close the replacement socket when a stale connect() settles late', async () => {
    let resolveStale!: () => void;
    let isFirst = true;

    const initialRaw = new MockBunRaw(() => () => {
      if (isFirst) {
        isFirst = false;
        return new Promise<void>(resolve => {
          resolveStale = resolve;
        });
      }
      return Promise.resolve();
    });

    const client = createBunRedisClient(initialRaw, { lazyConnect: true });
    const staleAttempt = client.connect();

    client.disconnect();
    await client.connect();
    const replacementRaw = (client as any).raw as MockBunRaw;
    expect(client.status).toBe('ready');
    expect(replacementRaw).not.toBe(initialRaw);
    expect(replacementRaw.connected).toBe(true);

    // Resolving the stale initial connect must only detach/close initialRaw.
    resolveStale();
    await expect(staleAttempt).rejects.toThrow(ConnectionClosedError);
    await new Promise(resolve => setImmediate(resolve));

    expect(initialRaw.connected).toBe(false);
    expect(replacementRaw.connected).toBe(true);
    expect(client.status).toBe('ready');
    const send = vi.spyOn(replacementRaw, 'send');
    await client.info();
    expect(send).toHaveBeenCalledWith('INFO', []);
    await client.quit();
  });

  it('handles already-connected duplicate clients whose connect() emits no new onconnect', async () => {
    const initialRaw = new MockBunRaw(() => async () => {});
    initialRaw.duplicate = async () => {
      const preConnected = new MockBunRaw(() => async () => {});
      preConnected.connected = true;
      preConnected.connect = async () => {
        // Already connected; emits no onconnect callback.
      };
      return preConnected as any;
    };

    const client = createBunRedisClient(initialRaw, { lazyConnect: true });
    await client.connect();
    expect(client.status).toBe('ready');

    client.disconnect();
    await client.connect();
    expect(client.status).toBe('ready');
    await client.quit();
  });

  it('schedules retries after an initial eager connection failure', async () => {
    vi.useFakeTimers();

    let failInitial = true;
    const raw = new MockBunRaw(() => async () => {
      if (failInitial) {
        throw new Error('ECONNREFUSED');
      }
    });

    const client = createBunRedisClient(raw);
    await vi.advanceTimersByTimeAsync(0);
    await Promise.resolve();
    expect(client.status).toBe('end');

    failInitial = false;
    await vi.advanceTimersByTimeAsync(1000);
    expect(client.status).toBe('ready');
    await client.quit();
  });

  it('disposes late-materialized raw clients if quit() ran while rawFactory was pending', async () => {
    const primaryRaw = new MockBunRaw(() => async () => {});
    let releaseMat!: (raw: MockBunRaw) => void;

    primaryRaw.duplicate = () =>
      new Promise(resolve => {
        releaseMat = resolve as (raw: MockBunRaw) => void;
      });

    const primary = createBunRedisClient(primaryRaw, { lazyConnect: true });
    await primary.connect();

    const dup = primary.duplicate();
    const pending = dup.connect();
    await dup.quit();

    // A new connect must not adopt the duplicate invalidated by quit().
    await expect(dup.connect()).rejects.toBeInstanceOf(ConnectionClosedError);

    const lateRaw = new MockBunRaw(() => async () => {});
    lateRaw.connected = true;
    const closeSpy = vi.spyOn(lateRaw, 'close');

    releaseMat(lateRaw);
    await expect(pending).rejects.toBeInstanceOf(ConnectionClosedError);
    await new Promise(resolve => setImmediate(resolve));

    expect((dup as any).raw).toBeUndefined();
    expect(closeSpy).toHaveBeenCalledTimes(1);
    expect(lateRaw.connected).toBe(false);
    expect(dup.status).toBe('end');

    await dup.quit();
    expect(closeSpy).toHaveBeenCalledTimes(1);
    await primary.quit();
  });

  it('retries an eager duplicate when the initial raw factory rejects', async () => {
    vi.useFakeTimers();
    const raw = new MockBunRaw(() => async () => {});
    const primary = createBunRedisClient(raw, { lazyConnect: true });
    await primary.connect();
    const duplicate = vi
      .spyOn(raw, 'duplicate')
      .mockRejectedValueOnce(new Error('ECONNREFUSED'));
    const client = primary.duplicate();
    await vi.advanceTimersByTimeAsync(0);
    expect(client.status).toBe('end');
    await vi.advanceTimersByTimeAsync(1000);
    expect(duplicate).toHaveBeenCalledTimes(2);
    expect(client.status).toBe('ready');
    await client.quit();
    await primary.quit();
  });

  it('ignores stale CLIENT SETNAME completions after disconnect', async () => {
    vi.useFakeTimers();
    let finish!: () => void;
    const named = new MockBunRaw(
      () => async () => {},
      () =>
        new Promise<void>(resolve => {
          finish = resolve;
        }),
    );
    const raw = new MockBunRaw(() => async () => {}, undefined, [named]);
    const primary = createBunRedisClient(raw, { lazyConnect: true });
    await primary.connect();
    const client = primary.duplicate({ connectionName: 'worker' });
    const ready = vi.fn();
    client.on('ready', ready);
    await vi.advanceTimersByTimeAsync(0);
    expect(ready).not.toHaveBeenCalled();
    client.disconnect();
    finish();
    await vi.advanceTimersByTimeAsync(0);
    expect(ready).not.toHaveBeenCalled();
    expect(client.status).toBe('end');
    await client.quit();
    await primary.quit();
  });
});
