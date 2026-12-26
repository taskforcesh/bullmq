import { AddressInfo, createServer, Server, Socket, connect } from 'node:net';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { ConnectionClosedError, createValkeyGlideClient } from '../src/classes';
import { IRedisClient } from '../src/interfaces';

// @valkey/valkey-glide is an optional peer dependency that is only installed
// for the Valkey Glide test run, so skip these tests when it is unavailable.
const glide = (() => {
  try {
    return require('@valkey/valkey-glide');
  } catch {
    return undefined;
  }
})();

const redisHost = process.env.REDIS_HOST || 'localhost';
const redisPort = Number(process.env.REDIS_PORT) || 6379;

// Round trip added by the proxy. Large enough that serialized commands would
// clearly take longer than concurrent ones, small enough to keep tests quick.
const RTT_MS = 100;
const COMMANDS = 10;

/**
 * TCP proxy that delays every chunk by half the round trip in each direction.
 */
async function startLatencyProxy(): Promise<{ port: number; close(): void }> {
  const sockets = new Set<Socket>();
  const relay = (from: Socket, to: Socket) =>
    from.on('data', chunk => {
      setTimeout(() => to.write(chunk), RTT_MS / 2);
    });

  const server: Server = createServer(client => {
    const upstream = connect(redisPort, redisHost);
    sockets.add(client).add(upstream);
    relay(client, upstream);
    relay(upstream, client);
    const end = () => {
      client.destroy();
      upstream.destroy();
    };
    client.on('error', end).on('close', end);
    upstream.on('error', end).on('close', end);
  });

  await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));

  return {
    port: (server.address() as AddressInfo).port,
    close() {
      for (const socket of sockets) {
        socket.destroy();
      }
      server.close();
    },
  };
}

describe.skipIf(!glide)('Valkey Glide adapter multiplexing', () => {
  let proxy: { port: number; close(): void };
  let client: IRedisClient;

  beforeEach(async () => {
    proxy = await startLatencyProxy();
    client = createValkeyGlideClient(
      glide.GlideClient.createClient({
        addresses: [{ host: '127.0.0.1', port: proxy.port }],
        requestTimeout: 10 * RTT_MS,
      }),
    );
    await client.connect();
  });

  afterEach(async () => {
    client.disconnect();
    // Let the adapter close the raw client before the proxy goes away.
    await new Promise(resolve => setTimeout(resolve, RTT_MS));
    proxy.close();
  });

  // CLIENT INFO is connection-scoped, so these tests touch no keys.
  it('has concurrent commands in flight at the same time', async () => {
    const start = Date.now();
    const replies = await Promise.all(
      Array.from({ length: COMMANDS }, () => client.clientInfo()),
    );
    const elapsed = Date.now() - start;

    expect(replies.every(reply => reply.includes('id='))).toBe(true);
    // Serialized, the commands would take COMMANDS round trips.
    expect(elapsed).toBeGreaterThanOrEqual(RTT_MS - 10);
    expect(elapsed).toBeLessThan((COMMANDS / 2) * RTT_MS);
  });

  it("stays within Glide's in-flight request limit", async () => {
    const limited = createValkeyGlideClient(
      glide.GlideClient.createClient({
        addresses: [{ host: '127.0.0.1', port: proxy.port }],
        requestTimeout: 10 * RTT_MS,
        inflightRequestsLimit: 4,
      }),
    );
    try {
      // Glide would reject the requests beyond the limit with "Reached
      // maximum inflight requests" if the adapter handed them all over.
      const replies = await Promise.all(
        Array.from({ length: 5 * COMMANDS }, () => limited.clientInfo()),
      );
      expect(replies.every(reply => reply.includes('id='))).toBe(true);
    } finally {
      limited.disconnect();
    }
  });

  it('lets in-flight commands finish when disconnected, then reconnects', async () => {
    const pending = Array.from({ length: COMMANDS }, () => client.clientInfo());
    // Make sure the commands have been handed to Glide.
    await new Promise(resolve => setImmediate(resolve));

    client.disconnect();
    expect(client.status).toBe('end');
    await expect(client.clientInfo()).rejects.toBeInstanceOf(
      ConnectionClosedError,
    );

    const replies = await Promise.all(pending);
    expect(replies.every(reply => reply.includes('id='))).toBe(true);

    await client.connect();
    expect(client.status).toBe('ready');
    await expect(client.clientInfo()).resolves.toContain('id=');
  });
});
