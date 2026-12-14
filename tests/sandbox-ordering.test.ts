import { EventEmitter } from 'node:events';
import { describe, expect, it } from 'vitest';
import sandbox from '../src/classes/sandbox';
import { ChildCommand, ParentCommand } from '../src/enums';
import { ChildPool } from '../src/classes/child-pool';
import { Job } from '../src/classes/job';

function fixture() {
  const child = Object.assign(new EventEmitter(), {
    exitCode: null,
    signalCode: null,
    send(message: { cmd: ChildCommand }) {
      if (message.cmd === ChildCommand.Start) {
        started();
      }
    },
  });
  let started: () => void;
  const ready = new Promise<void>(resolve => {
    started = resolve;
  });
  let released = false;
  const pool = {
    retain: async () => child,
    release: () => {
      released = true;
    },
  } as unknown as ChildPool;
  return { child, pool, ready, released: () => released };
}

const flush = () => new Promise(resolve => setImmediate(resolve));

describe('sandbox IPC ordering', () => {
  it('finishes progress, logs and data writes before resolving completion', async () => {
    const { child, pool, ready, released } = fixture();
    const writes: string[] = [];
    let release: () => void;
    const gate = new Promise<void>(resolve => {
      release = resolve;
    });
    const job = {
      asJSONSandbox: () => ({}),
      updateProgress: async (value: number) => {
        if (value === 1) {
          await gate;
        }
        writes.push(`progress:${value}`);
      },
      log: async (value: string) => {
        writes.push(`log:${value}`);
      },
      updateData: async () => {
        writes.push('data');
      },
    } as unknown as Job;
    let completed = false;
    const processing = sandbox(
      'processor',
      pool,
    )(job).then(value => {
      completed = true;
      return value;
    });
    await ready;
    child.emit('message', { cmd: ParentCommand.Progress, value: 1 });
    child.emit('message', { cmd: ParentCommand.Progress, value: 2 });
    child.emit('message', { cmd: ParentCommand.Log, value: 'last' });
    child.emit('message', { cmd: ParentCommand.Update, value: {} });
    child.emit('message', { cmd: ParentCommand.Completed, value: 'done' });
    await flush();
    expect(completed).toBe(false);
    expect(released()).toBe(false);
    expect(writes).toEqual([]);
    release();
    expect(await processing).toBe('done');
    expect(writes).toEqual(['progress:1', 'progress:2', 'log:last', 'data']);
    expect(released()).toBe(true);
    expect(child.listenerCount('message')).toBe(0);
  });

  it('lets a child fail a timed out read and discards its late reply', async () => {
    const { child, pool, ready, released } = fixture();
    let release: (value: object) => void;
    const gate = new Promise<object>(resolve => {
      release = resolve;
    });
    let reading = false;
    const job = {
      asJSONSandbox: () => ({}),
      getDependencies: async () => {
        reading = true;
        return gate;
      },
    } as unknown as Job;
    const replies: unknown[] = [];
    const send = child.send.bind(child);
    child.send = message => {
      if (message.cmd !== ChildCommand.Start) {
        replies.push(message);
      }
      send(message);
    };
    const processing = sandbox('processor', pool)(job);
    const failed = expect(processing).rejects.toThrow('read timed out');
    await ready;
    child.emit('message', {
      cmd: ParentCommand.GetDependencies,
      requestId: 'read',
    });
    await flush();
    expect(reading).toBe(true);
    child.emit('message', {
      cmd: ParentCommand.Failed,
      value: { message: 'read timed out' },
    });
    await failed;
    expect(released()).toBe(true);
    release({});
    await flush();
    expect(replies).toEqual([]);
  });

  it('rejects a failed write before handling later completion or writes', async () => {
    const { child, pool, ready, released } = fixture();
    const failure = new Error('write failed');
    let rejectWrite: (error: Error) => void;
    let logged = false;
    const job = {
      asJSONSandbox: () => ({}),
      updateProgress: () =>
        new Promise((_resolve, reject) => {
          rejectWrite = reject;
        }),
      log: async () => {
        logged = true;
      },
    } as unknown as Job;
    const processing = sandbox('processor', pool)(job);
    const rejected = expect(processing).rejects.toBe(failure);
    await ready;
    child.emit('message', { cmd: ParentCommand.Progress, value: 1 });
    child.emit('message', { cmd: ParentCommand.Completed, value: 'done' });
    child.emit('message', { cmd: ParentCommand.Log, value: 'too late' });
    await flush();
    rejectWrite(failure);
    await rejected;
    await flush();
    expect(logged).toBe(false);
    expect(released()).toBe(true);
  });
});
