import { EventEmitter } from 'node:events';
import { describe, it, expect } from 'vitest';
import {
  createNodeRedisClient,
  type NodeRedisCommandArgument,
  type NodeRedisRawTransaction,
} from '../src/classes/node-redis-client';

class FakeMultiErrorReply extends Error {
  constructor(
    public replies: unknown[],
    public errorIndexes: number[],
  ) {
    super(
      `${errorIndexes.length} commands failed, see .replies and .errorIndexes for more information`,
    );
  }
}

interface RecordedMultiCall {
  type: 'hScan' | 'eval' | 'evalSha';
  args: unknown[];
}

interface FakeRawClientOptions {
  supportTxEval?: boolean;
  isReady?: boolean;
}

function createFakeRawClient(
  execHandlers: Array<
    (calls: RecordedMultiCall[]) => Promise<unknown[] | null>
  >,
  opts: FakeRawClientOptions = {},
) {
  const { supportTxEval = true, isReady = true } = opts;
  const emitter = new EventEmitter();
  const scriptLoadCalls: string[] = [];
  const multiBatches: RecordedMultiCall[][] = [];

  const raw = Object.assign(emitter, {
    isReady,
    isOpen: isReady,
    connect: async () => {},
    destroy: () => {},
    quit: async () => 'OK',
    duplicate: () => raw,
    scriptLoad: async (lua: string) => {
      scriptLoadCalls.push(lua);
      return 'sha';
    },
    evalSha: async () => 'ok',
    eval: async () => 'ok',
    multi(): NodeRedisRawTransaction {
      const calls: RecordedMultiCall[] = [];
      multiBatches.push(calls);

      const tx: NodeRedisRawTransaction = {
        hGetAll: () => tx,
        hSet: () => tx,
        hScan: (
          key: string,
          cursor: string,
          options?: Record<string, unknown>,
        ) => {
          calls.push({ type: 'hScan', args: [key, cursor, options] });
          return tx;
        },
        sMembers: () => tx,
        sScan: () => tx,
        zRange: () => tx,
        lRange: () => tx,
        lLen: () => tx,
        del: () => tx,
        evalSha: (
          sha: string,
          options: { keys: string[]; arguments: NodeRedisCommandArgument[] },
        ) => {
          calls.push({ type: 'evalSha', args: [sha, options] });
          return tx;
        },
        exec: async () => {
          const handler = execHandlers.shift();
          if (!handler) {
            throw new Error('Unexpected multi().exec() call');
          }
          return handler(calls);
        },
      };

      if (supportTxEval) {
        tx.eval = (
          lua: string,
          options: { keys: string[]; arguments: NodeRedisCommandArgument[] },
        ) => {
          calls.push({ type: 'eval', args: [lua, options] });
          return tx;
        };
      }

      return tx;
    },
  });

  return { raw, scriptLoadCalls, multiBatches };
}

describe('createNodeRedisClient transaction NOSCRIPT recovery', () => {
  it('retries only NOSCRIPT commands via eval/evalSha and preserves earlier replies and transformers', async () => {
    const noScriptErr = new Error(
      'NOSCRIPT No matching script. Please use EVAL.',
    );
    const { raw, multiBatches } = createFakeRawClient([
      async () => {
        throw new FakeMultiErrorReply(
          [
            { cursor: 0, entries: [{ field: 'f1', value: 'v1' }] },
            'already-succeeded',
            noScriptErr,
            noScriptErr,
          ],
          [2, 3],
        );
      },
      async () => ['retried-1', 'retried-2'],
    ]);

    const client = createNodeRedisClient(raw);
    client.defineCommand('scriptA', { numberOfKeys: 1, lua: 'return "A"' });
    client.defineCommand('scriptB', { numberOfKeys: 1, lua: 'return "B"' });
    // Let defineCommand preloads settle so both scripts are marked loaded
    await Promise.resolve();

    const tx = client.pipeline();
    tx.hscan('hash:key', 0);
    tx.runCommand('scriptA', ['k1']);
    tx.runCommand('scriptB', ['k2', 'arg1']);
    tx.runCommand('scriptB', ['k3', 'arg2']);

    const results = await tx.exec();
    expect(results).toEqual([
      [null, ['0', ['f1', 'v1']]],
      [null, 'already-succeeded'],
      [null, 'retried-1'],
      [null, 'retried-2'],
    ]);

    // First batch used evalSha for all scripts
    expect(multiBatches).toHaveLength(2);
    expect(multiBatches[0].map(c => c.type)).toEqual([
      'hScan',
      'evalSha',
      'evalSha',
      'evalSha',
    ]);
    // Retry batch ran ONLY the two missing scriptB invocations: eval once, then evalSha
    expect(multiBatches[1].map(c => c.type)).toEqual(['eval', 'evalSha']);
    expect(multiBatches[1][0].args[0]).toBe('return "B"');
  });

  it('falls back to scriptLoad + evalSha when raw transaction does not support eval()', async () => {
    const noScriptErr = new Error(
      'NOSCRIPT No matching script. Please use EVAL.',
    );
    const { raw, scriptLoadCalls, multiBatches } = createFakeRawClient(
      [
        async () => {
          throw new FakeMultiErrorReply([noScriptErr, noScriptErr], [0, 1]);
        },
        async () => ['ok-1', 'ok-2'],
      ],
      { supportTxEval: false },
    );

    const client = createNodeRedisClient(raw);
    client.defineCommand('scriptX', { numberOfKeys: 1, lua: 'return "X"' });
    await Promise.resolve();
    scriptLoadCalls.length = 0;

    const tx = client.pipeline();
    tx.runCommand('scriptX', ['k1']);
    tx.runCommand('scriptX', ['k2']);

    const results = await tx.exec();
    expect(results).toEqual([
      [null, 'ok-1'],
      [null, 'ok-2'],
    ]);
    // scriptLoad called once for the unique missing script
    expect(scriptLoadCalls).toEqual(['return "X"']);
    expect(multiBatches[1].map(c => c.type)).toEqual(['evalSha', 'evalSha']);
  });

  it('rethrows MultiErrorReply unchanged when no command failed with NOSCRIPT', async () => {
    const wrongTypeErr = new Error(
      'WRONGTYPE Operation against a key holding the wrong kind of value',
    );
    const multiErr = new FakeMultiErrorReply([wrongTypeErr], [0]);
    const { raw, multiBatches } = createFakeRawClient([
      async () => {
        throw multiErr;
      },
    ]);

    const client = createNodeRedisClient(raw);
    client.defineCommand('scriptA', { numberOfKeys: 1, lua: 'return "A"' });
    await Promise.resolve();

    const tx = client.multi();
    tx.runCommand('scriptA', ['k1']);

    await expect(tx.exec()).rejects.toBe(multiErr);
    expect(multiBatches).toHaveLength(1);
  });

  it('preserves non-NOSCRIPT command errors alongside recovered NOSCRIPT commands', async () => {
    const wrongTypeErr = new Error(
      'WRONGTYPE Operation against a key holding the wrong kind of value',
    );
    const noScriptErr = new Error(
      'NOSCRIPT No matching script. Please use EVAL.',
    );
    const { raw } = createFakeRawClient([
      async () => {
        throw new FakeMultiErrorReply([wrongTypeErr, noScriptErr], [0, 1]);
      },
      async () => ['recovered'],
    ]);

    const client = createNodeRedisClient(raw);
    client.defineCommand('scriptA', { numberOfKeys: 1, lua: 'return "A"' });
    client.defineCommand('scriptB', { numberOfKeys: 1, lua: 'return "B"' });
    await Promise.resolve();

    const tx = client.multi();
    tx.runCommand('scriptA', ['k1']);
    tx.runCommand('scriptB', ['k2']);

    const results = await tx.exec();
    expect(results).toEqual([
      [wrongTypeErr, null],
      [null, 'recovered'],
    ]);
  });

  it('clears cached script state on reconnect so the next transaction uses eval proactively', async () => {
    const { raw, multiBatches } = createFakeRawClient([
      async () => ['first'],
      async () => ['after-reconnect-1', 'after-reconnect-2'],
    ]);

    const client = createNodeRedisClient(raw);
    client.defineCommand('scriptA', { numberOfKeys: 1, lua: 'return "A"' });
    await Promise.resolve();

    // Before reconnect: script is known to be cached, uses evalSha
    const tx1 = client.pipeline();
    tx1.runCommand('scriptA', ['k1']);
    expect(await tx1.exec()).toEqual([[null, 'first']]);
    expect(multiBatches[0].map(c => c.type)).toEqual(['evalSha']);

    // Simulate server restart / reconnect
    raw.emit('reconnecting');
    raw.emit('ready');

    // After reconnect: first call uses eval to reload atomically, second uses evalSha
    const tx2 = client.pipeline();
    tx2.runCommand('scriptA', ['k2']);
    tx2.runCommand('scriptA', ['k3']);
    expect(await tx2.exec()).toEqual([
      [null, 'after-reconnect-1'],
      [null, 'after-reconnect-2'],
    ]);
    expect(multiBatches[1].map(c => c.type)).toEqual(['eval', 'evalSha']);
  });
});
