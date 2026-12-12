import { describe, expect, it } from 'vitest';
import {
  BunRedisRawClient,
  createBunRedisClient,
} from '../src/classes/bun-redis-client';
import { ConnectionClosedError } from '../src/classes/errors';
import { isNotConnectionError } from '../src/utils';

// Error Bun's RedisClient rejects queued commands with once it gives up
// reconnecting (maxRetries exhausted).
const giveUpError = () =>
  Object.assign(new Error('Max reconnection attempts reached'), {
    name: 'RedisError',
    code: 'ERR_REDIS_CONNECTION_CLOSED',
  });

const rejectionOf = (promise: Promise<unknown>): Promise<Error> =>
  promise.then(
    () => {
      throw new Error('expected the promise to reject');
    },
    (err: Error) => err,
  );

function createRaw(send: (command: string) => Promise<any>): BunRedisRawClient {
  return {
    connected: true,
    connect: async () => {},
    close: () => {},
    send: (command: string) => send(command),
    get: async () => null,
    smembers: async () => [],
    incr: async () => 1,
  };
}

describe('Bun adapter connection errors', () => {
  it('maps the give-up error from a command to ConnectionClosedError', async () => {
    const client = createBunRedisClient(
      createRaw(() => Promise.reject(giveUpError())),
      { lazyConnect: true },
    );

    const err = await rejectionOf(client.hget('key', 'field'));

    expect(err).toBeInstanceOf(ConnectionClosedError);
    expect(err.message).toBe('Max reconnection attempts reached');
    expect(isNotConnectionError(err)).toBe(false);
  });

  it('maps the give-up error from EXEC to ConnectionClosedError', async () => {
    const client = createBunRedisClient(
      createRaw(command =>
        command === 'EXEC'
          ? Promise.reject(giveUpError())
          : Promise.resolve('OK'),
      ),
      { lazyConnect: true },
    );

    const err = await rejectionOf(
      client.multi().hset('key', { field: 'value' }).exec(),
    );

    expect(err).toBeInstanceOf(ConnectionClosedError);
    expect(isNotConnectionError(err)).toBe(false);
  });

  it('keeps other EXEC errors as they are', async () => {
    const replyError = Object.assign(new Error('EXECABORT'), {
      name: 'RedisError',
      code: 'ERR_REDIS_EXECABORT',
    });
    const client = createBunRedisClient(
      createRaw(command =>
        command === 'EXEC' ? Promise.reject(replyError) : Promise.resolve('OK'),
      ),
      { lazyConnect: true },
    );

    const err = await rejectionOf(
      client.multi().hset('key', { field: 'value' }).exec(),
    );

    expect(err).toBe(replyError);
  });
});
