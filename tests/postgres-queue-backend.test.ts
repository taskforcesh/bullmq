import { EventEmitter } from 'node:events';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { PostgresConnection } from '../src/postgres/postgres-connection';
import { PostgresQueueBackend } from '../src/postgres/postgres-queue-backend';

describe('PostgresQueueBackend', () => {
  it('batches lock renewal with the shared SQL command', async () => {
    const backend = Object.create(
      PostgresQueueBackend.prototype,
    ) as PostgresQueueBackend;
    const run = vi.fn().mockResolvedValue({
      rows: [{ id: 'job-2' }, { id: 'job-3' }],
    });

    (backend as any).queueName = 'test-queue';
    (backend as any).run = run;

    const failed = await backend.extendLocks(
      ['job-1', 'job-2', 'job-3'],
      ['token-1', 'token-2', 'token-3'],
      30_000,
    );

    expect(run).toHaveBeenCalledTimes(1);
    expect(run).toHaveBeenCalledWith('extend_locks', [
      'test-queue',
      ['job-1', 'job-2', 'job-3'],
      ['token-1', 'token-2', 'token-3'],
      30_000,
      expect.any(Number),
    ]);
    expect(failed).toEqual(['job-2', 'job-3']);
  });
});

describe('PostgresQueueBackend event reads', () => {
  const notification = { channel: 'bullmq_events', payload: 'test-queue' };
  const row = { id: '42', event: 'completed', data: { jobId: 'job-1' } };
  const result = [
    ['events', [['42', ['event', 'completed', 'jobId', 'job-1']]]],
  ];
  const blockTimeout = 10_000;

  function fixture() {
    const client = Object.assign(new EventEmitter(), {
      query: vi.fn().mockResolvedValue({ rows: [] }),
    });
    const connection = Object.assign(new EventEmitter(), {
      schema: 'bullmq',
      isClosing: false,
      getListenClient: vi.fn().mockResolvedValue(client),
      disconnect: vi.fn(async () => {
        connection.isClosing = true;
      }),
      close: vi.fn(async () => {
        connection.isClosing = true;
      }),
    });
    const backend = new PostgresQueueBackend(
      connection as unknown as PostgresConnection,
      'test-queue',
      {} as any,
    );
    const run = vi.fn().mockResolvedValue({ rows: [] });
    (backend as any).run = run;
    return { backend, client, connection, run };
  }

  beforeEach(() => {
    vi.useFakeTimers();
  });
  afterEach(async () => {
    await vi.runOnlyPendingTimersAsync();
    vi.useRealTimers();
  });

  it('reads an event committed before the notification handler was installed', async () => {
    const { backend, client, run } = fixture();
    run.mockResolvedValueOnce({ rows: [] }).mockResolvedValue({ rows: [row] });
    client.query.mockImplementationOnce(async () => {
      client.emit('notification', notification);
      return { rows: [] };
    });

    const read = backend.readEvents('41', blockTimeout);
    let settled = false;
    void read.then(() => {
      settled = true;
    });
    await vi.advanceTimersByTimeAsync(0);

    expect(settled).toBe(true);
    expect(await read).toEqual(result);
    expect(run.mock.calls).toEqual([
      ['read_events', ['test-queue', '41', 100]],
      ['read_events', ['test-queue', '41', 100]],
    ]);
    expect(client.listenerCount('notification')).toBe(0);
    expect(vi.getTimerCount()).toBe(0);
  });

  it('does not start a wait after disconnect during LISTEN', async () => {
    const { backend, client, run } = fixture();
    let completeListen!: () => void;
    client.query.mockImplementationOnce(
      () =>
        new Promise<void>(resolve => {
          completeListen = resolve;
        }),
    );

    const read = backend.readEvents('41', blockTimeout);
    let settled = false;
    void read.then(() => {
      settled = true;
    });
    await vi.advanceTimersByTimeAsync(0);
    expect(client.query).toHaveBeenCalledTimes(1);
    await backend.disconnect();
    completeListen();
    await vi.advanceTimersByTimeAsync(0);

    expect(settled).toBe(true);
    expect(await read).toBeNull();
    expect(run).toHaveBeenCalledTimes(1);
    expect(client.listenerCount('notification')).toBe(0);
    expect(vi.getTimerCount()).toBe(0);
  });

  it('does not leave an in-flight event wait after close', async () => {
    const { backend, client } = fixture();
    const read = backend.readEvents('41', blockTimeout);
    let settled = false;
    void read.then(() => {
      settled = true;
    });
    await vi.advanceTimersByTimeAsync(0);
    await backend.close();
    await vi.advanceTimersByTimeAsync(0);

    expect(settled).toBe(true);
    expect(await read).toBeNull();
    expect(client.listenerCount('notification')).toBe(0);
    expect(vi.getTimerCount()).toBe(0);
  });

  it('does not start a probe if shutdown begins during handler registration', async () => {
    const { backend, client, connection, run } = fixture();
    client.once('newListener', event => {
      if (event === 'notification') {
        connection.isClosing = true;
      }
    });
    const read = backend.readEvents('41', blockTimeout);
    let settled = false;
    void read.then(() => {
      settled = true;
    });
    await vi.advanceTimersByTimeAsync(0);

    expect(settled).toBe(true);
    expect(await read).toBeNull();
    expect(run).toHaveBeenCalledTimes(1);
    expect(client.listenerCount('notification')).toBe(0);
    expect(vi.getTimerCount()).toBe(0);
  });

  it('keeps the fast path for events already stored', async () => {
    const { backend, connection, run } = fixture();
    run.mockResolvedValueOnce({ rows: [row] });
    expect(await backend.readEvents('41', blockTimeout)).toEqual(result);
    expect(connection.getListenClient).not.toHaveBeenCalled();
    expect(run).toHaveBeenCalledTimes(1);
  });

  it('uses the same cursor for the post-subscription probe, including $', async () => {
    const { backend, run } = fixture();
    run
      .mockResolvedValueOnce({ rows: [{ max: '41' }] })
      .mockResolvedValueOnce({ rows: [] })
      .mockResolvedValueOnce({ rows: [row] });
    const read = backend.readEvents('$', blockTimeout);
    await vi.advanceTimersByTimeAsync(0);
    expect(await read).toEqual(result);
    expect(run.mock.calls).toEqual([
      ['read_events_max', ['test-queue']],
      ['read_events', ['test-queue', '41', 100]],
      ['read_events', ['test-queue', '41', 100]],
    ]);
  });

  it('ignores unrelated notifications and wakes on a matching notification', async () => {
    const { backend, client, run } = fixture();
    const read = backend.readEvents('41', blockTimeout);
    await vi.advanceTimersByTimeAsync(0);
    expect(client.listenerCount('notification')).toBe(1);
    client.emit('notification', { ...notification, payload: 'another-queue' });
    client.emit('notification', { ...notification, channel: 'bullmq_jobs' });
    await vi.advanceTimersByTimeAsync(0);
    expect(run).toHaveBeenCalledTimes(2);
    expect(client.listenerCount('notification')).toBe(1);
    run.mockResolvedValueOnce({ rows: [row] });
    client.emit('notification', notification);
    expect(await read).toEqual(result);
    expect(client.listenerCount('notification')).toBe(0);
    expect(vi.getTimerCount()).toBe(0);
  });

  it('wakes on listener invalidation and subscribes again on the next read', async () => {
    const { backend, client, connection, run } = fixture();
    const read = backend.readEvents('41', blockTimeout);
    await vi.advanceTimersByTimeAsync(0);
    run.mockResolvedValueOnce({ rows: [row] });
    connection.emit('listenerinvalidated');
    expect(await read).toEqual(result);
    expect(client.listenerCount('notification')).toBe(0);
    expect(vi.getTimerCount()).toBe(0);

    const replacement = Object.assign(new EventEmitter(), {
      query: vi.fn().mockResolvedValue({ rows: [] }),
    });
    connection.getListenClient.mockResolvedValueOnce(replacement);
    const next = backend.readEvents('42', blockTimeout);
    await vi.advanceTimersByTimeAsync(0);
    expect(replacement.query).toHaveBeenCalledTimes(1);
    expect(replacement.listenerCount('notification')).toBe(1);
    expect(client.listenerCount('notification')).toBe(0);
    await backend.disconnect();
    expect(await next).toBeNull();
    expect(replacement.listenerCount('notification')).toBe(0);
    expect(vi.getTimerCount()).toBe(0);
  });

  it('returns null on timeout and removes the listener', async () => {
    const { backend, client, run } = fixture();
    const read = backend.readEvents('41', blockTimeout);
    await vi.advanceTimersByTimeAsync(0);
    expect(client.listenerCount('notification')).toBe(1);
    await vi.advanceTimersByTimeAsync(blockTimeout);
    expect(await read).toBeNull();
    expect(run).toHaveBeenCalledTimes(3);
    expect(client.listenerCount('notification')).toBe(0);
    expect(vi.getTimerCount()).toBe(0);
  });

  it('uses only two reads on subsequent empty waits and one for backlog', async () => {
    const { backend, client, run } = fixture();
    const first = backend.readEvents('41', blockTimeout);
    await vi.advanceTimersByTimeAsync(0);
    await vi.advanceTimersByTimeAsync(blockTimeout);
    expect(await first).toBeNull();
    expect(run).toHaveBeenCalledTimes(3);

    run.mockClear();
    const second = backend.readEvents('41', blockTimeout);
    await vi.advanceTimersByTimeAsync(0);
    await vi.advanceTimersByTimeAsync(blockTimeout);
    expect(await second).toBeNull();
    expect(run).toHaveBeenCalledTimes(2);
    expect(client.query).toHaveBeenCalledTimes(1);

    run.mockClear();
    run.mockResolvedValueOnce({ rows: [row] });
    expect(await backend.readEvents('41', blockTimeout)).toEqual(result);
    expect(run).toHaveBeenCalledTimes(1);
    expect(client.listenerCount('notification')).toBe(0);
    expect(vi.getTimerCount()).toBe(0);
  });

  it('does not park on a LISTEN client invalidated during setup', async () => {
    const { backend, client, connection, run } = fixture();
    client.query.mockImplementationOnce(async () => {
      connection.emit('listenerinvalidated');
      return { rows: [] };
    });
    run.mockResolvedValueOnce({ rows: [] }).mockResolvedValue({ rows: [row] });

    const read = backend.readEvents('41', blockTimeout);
    let settled = false;
    void read.then(() => {
      settled = true;
    });
    await vi.advanceTimersByTimeAsync(0);
    expect(settled).toBe(true);
    expect(await read).toEqual(result);
    expect(client.listenerCount('notification')).toBe(0);
    expect(vi.getTimerCount()).toBe(0);

    const replacement = Object.assign(new EventEmitter(), {
      query: vi.fn().mockResolvedValue({ rows: [] }),
    });
    connection.getListenClient.mockResolvedValueOnce(replacement);
    run.mockResolvedValue({ rows: [] });
    const next = backend.readEvents('42', blockTimeout);
    await vi.advanceTimersByTimeAsync(0);
    expect(replacement.query).toHaveBeenCalledTimes(1);
    expect(replacement.listenerCount('notification')).toBe(1);
    await backend.disconnect();
    expect(await next).toBeNull();
    expect(replacement.listenerCount('notification')).toBe(0);
  });

  it('cleans up when the post-subscription read fails', async () => {
    const { backend, client, run } = fixture();
    run
      .mockResolvedValueOnce({ rows: [] })
      .mockRejectedValueOnce(new Error('query failed'));
    const read = backend.readEvents('41', blockTimeout);
    const assertion = expect(read).rejects.toThrow('query failed');
    await vi.advanceTimersByTimeAsync(0);
    await assertion;
    expect(client.listenerCount('notification')).toBe(0);
    expect(vi.getTimerCount()).toBe(0);
  });

  it.each([true, false])(
    'coalesces notifications during the probe (event already read: %s)',
    async hasEvent => {
      const { backend, client, run } = fixture();
      let completeProbe!: (value: { rows: (typeof row)[] }) => void;
      run.mockResolvedValueOnce({ rows: [] }).mockImplementationOnce(
        () =>
          new Promise(resolve => {
            completeProbe = resolve;
          }),
      );
      const read = backend.readEvents('41', blockTimeout);
      await vi.advanceTimersByTimeAsync(0);
      client.emit('notification', notification);
      await vi.advanceTimersByTimeAsync(0);
      expect(run).toHaveBeenCalledTimes(2);

      run.mockResolvedValueOnce({ rows: [row] });
      completeProbe({ rows: hasEvent ? [row] : [] });
      expect(await read).toEqual(result);
      expect(run).toHaveBeenCalledTimes(hasEvent ? 2 : 3);
      expect(client.listenerCount('notification')).toBe(0);
      expect(vi.getTimerCount()).toBe(0);
    },
  );

  it.each(['resolve', 'reject'])(
    'disconnects during a pending probe without a late read or listener (%s)',
    async outcome => {
      const { backend, client, run } = fixture();
      let completeProbe!: (value: { rows: (typeof row)[] }) => void;
      let failProbe!: (error: Error) => void;
      run.mockResolvedValueOnce({ rows: [] }).mockImplementationOnce(
        () =>
          new Promise((resolve, reject) => {
            completeProbe = resolve;
            failProbe = reject;
          }),
      );
      const read = backend.readEvents('41', blockTimeout);
      await vi.advanceTimersByTimeAsync(0);
      await backend.disconnect();
      expect(await read).toBeNull();
      if (outcome === 'resolve') {
        completeProbe({ rows: [row] });
      } else {
        failProbe(new Error('late query failure'));
      }
      await vi.advanceTimersByTimeAsync(0);
      expect(run).toHaveBeenCalledTimes(2);
      expect(client.listenerCount('notification')).toBe(0);
      expect(vi.getTimerCount()).toBe(0);
    },
  );
});
