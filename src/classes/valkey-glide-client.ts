import { createHash } from 'node:crypto';
import { EventEmitter } from 'node:events';
import { Readable } from 'node:stream';
import { IRedisClient, IRedisTransaction } from '../interfaces/redis-client';
import { ConnectionClosedError } from './errors/connection-closed-error';

interface LuaScript {
  sha: string;
  lua: string;
  numberOfKeys: number;
}

type GlideArg = string | Buffer;
type GlideCommandOptions = {
  decoder?: number;
  route?:
    | 'randomNode'
    | 'allNodes'
    | 'allPrimaries'
    | { type: 'routeByAddress'; host: string };
};

const GLIDE_STRING_DECODER = 1;

// Glide rejects requests beyond `inflightRequestsLimit` (default 1000) with
// "Reached maximum inflight requests".
const GLIDE_DEFAULT_INFLIGHT_REQUESTS_LIMIT = 1000;

// Returned when a queued transaction must use the manual MULTI/EXEC fallback.
const MANUAL_TRANSACTION = Symbol('manualTransaction');

type GlideRecordEntry<T = unknown> = {
  key: string | Buffer;
  value: T;
};

interface ValkeyGlideRawClient {
  customCommand(args: GlideArg[], options?: GlideCommandOptions): Promise<any>;
  exec?(
    batch: ValkeyGlideBatch,
    raiseOnError: boolean,
    options?: GlideCommandOptions,
  ): Promise<any[] | null>;
  close(): void;
  constructor?: {
    createClient?: (
      options: Record<string, any>,
    ) => Promise<ValkeyGlideRawClient>;
    name?: string;
  };
  config?: Record<string, any>;
  options?: Record<string, any>;
}

interface ValkeyGlideBatch {
  customCommand(args: GlideArg[]): void;
}

function createCompatibilityBatch(): ValkeyGlideBatch & {
  commands: GlideArg[][];
} {
  return {
    commands: [],
    customCommand(args: GlideArg[]) {
      this.commands.push(args);
    },
  };
}

function createGlideBatch(isAtomic: boolean): ValkeyGlideBatch | null {
  try {
    const { Batch } = require('@valkey/valkey-glide') as {
      Batch?: new (isAtomic: boolean) => ValkeyGlideBatch;
    };

    return typeof Batch === 'function' ? new Batch(isAtomic) : null;
  } catch {
    return null;
  }
}

function isBuffer(value: unknown): value is Buffer {
  return Buffer.isBuffer(value);
}

function toGlideArg(value: unknown): GlideArg {
  if (isBuffer(value)) {
    return value;
  }
  if (value === undefined || value === null) {
    return '';
  }
  return String(value);
}

function toStringValue(value: unknown): string {
  if (isBuffer(value)) {
    return value.toString();
  }
  return String(value);
}

function isKeyValueArray(value: unknown): value is GlideRecordEntry[] {
  return (
    Array.isArray(value) &&
    value.every(
      item =>
        item && typeof item === 'object' && 'key' in item && 'value' in item,
    )
  );
}

function normalizeScriptArgs(args: any[]): any[] {
  return args.length === 1 && Array.isArray(args[0]) ? args[0] : args;
}

function normalizeHashReply(reply: unknown): Record<string, string> {
  if (!reply) {
    return {};
  }

  if (isKeyValueArray(reply)) {
    return reply.reduce<Record<string, string>>((acc, item) => {
      acc[toStringValue(item.key)] = toStringValue(item.value);
      return acc;
    }, {});
  }

  if (reply instanceof Map) {
    const out: Record<string, string> = {};
    for (const [key, value] of reply.entries()) {
      out[toStringValue(key)] = toStringValue(value);
    }
    return out;
  }

  if (Array.isArray(reply)) {
    const out: Record<string, string> = {};
    for (let i = 0; i < reply.length; i += 2) {
      out[toStringValue(reply[i])] = toStringValue(reply[i + 1]);
    }
    return out;
  }

  if (typeof reply === 'object') {
    const out: Record<string, string> = {};
    for (const [key, value] of Object.entries(
      reply as Record<string, unknown>,
    )) {
      out[key] = toStringValue(value);
    }
    return out;
  }

  return {};
}

function flattenFieldPairs(fields: unknown): string[] {
  if (!fields) {
    return [];
  }

  if (Array.isArray(fields)) {
    if (isKeyValueArray(fields)) {
      return fields.flatMap(pair => [
        toStringValue(pair.key),
        toStringValue(pair.value),
      ]);
    }

    if (fields.every(item => Array.isArray(item) && item.length === 2)) {
      return (fields as unknown[]).flatMap(pair => {
        const [field, value] = pair as [unknown, unknown];
        return [toStringValue(field), toStringValue(value)];
      });
    }

    return fields.map(item => toStringValue(item));
  }

  if (typeof fields === 'object') {
    return Object.entries(fields as Record<string, unknown>).flatMap(
      ([field, value]) => [field, toStringValue(value)],
    );
  }

  return [];
}

function normalizeXReadReply(reply: unknown): any {
  if (!reply) {
    return null;
  }

  if (
    Array.isArray(reply) &&
    reply.every(
      stream =>
        Array.isArray(stream) &&
        stream.length === 2 &&
        typeof stream[0] !== 'undefined' &&
        Array.isArray(stream[1]),
    )
  ) {
    return reply;
  }

  if (!isKeyValueArray(reply)) {
    return reply;
  }

  return reply.map(streamEntry => {
    const streamName = toStringValue(streamEntry.key);
    const messages = isKeyValueArray(streamEntry.value)
      ? streamEntry.value.map(message => [
          toStringValue(message.key),
          flattenFieldPairs(message.value),
        ])
      : [];

    return [streamName, messages];
  });
}

function normalizeScanReply(reply: unknown): [string, string[]] {
  if (Array.isArray(reply) && reply.length >= 2) {
    const [cursor, keys] = reply;
    const normalizedKeys = Array.isArray(keys)
      ? keys.map(key => toStringValue(key))
      : [];
    return [toStringValue(cursor), normalizedKeys];
  }

  if (reply && typeof reply === 'object') {
    const result = reply as { cursor?: unknown; keys?: unknown };
    if (result.cursor !== undefined && Array.isArray(result.keys)) {
      return [
        toStringValue(result.cursor),
        result.keys.map(key => toStringValue(key)),
      ];
    }
  }

  return ['0', []];
}

function normalizeXRangeReply(reply: unknown): any[] {
  if (!reply) {
    return [];
  }

  if (
    Array.isArray(reply) &&
    reply.every(
      entry =>
        Array.isArray(entry) &&
        entry.length === 2 &&
        typeof entry[0] !== 'undefined' &&
        Array.isArray(entry[1]),
    )
  ) {
    return reply.map(([id, fields]: [unknown, unknown[]]) => [
      toStringValue(id),
      fields.map((field: unknown) => toStringValue(field)),
    ]);
  }

  if (!isKeyValueArray(reply)) {
    return [];
  }

  return reply.map(entry => [
    toStringValue(entry.key),
    flattenFieldPairs(entry.value),
  ]);
}

function normalizeSortedSetReply(reply: unknown, withScores = false): string[] {
  if (!Array.isArray(reply)) {
    return [];
  }

  if (!withScores) {
    return reply.map(item => toStringValue(item));
  }

  if (isKeyValueArray(reply)) {
    return reply.flatMap(entry => [
      toStringValue(entry.key),
      toStringValue(entry.value),
    ]);
  }

  if (
    reply.every(
      item => Array.isArray(item) && item.length >= 2 && item[0] !== undefined,
    )
  ) {
    return reply.flatMap(item => [
      toStringValue((item as unknown[])[0]),
      toStringValue((item as unknown[])[1]),
    ]);
  }

  return reply.map(item => toStringValue(item));
}

function isBlockingCommand(args: GlideArg[]): boolean {
  const [command, ...rest] = args;
  const name = toStringValue(command).toUpperCase();

  if (name === 'BZPOPMIN') {
    return true;
  }

  if (name !== 'XREAD') {
    return false;
  }

  for (let i = 0; i < rest.length; i += 2) {
    if (toStringValue(rest[i]).toUpperCase() === 'BLOCK') {
      return true;
    }
  }

  return false;
}

export function createValkeyGlideClient(client: unknown): IRedisClient {
  return new ValkeyGlideAdapter(client as ValkeyGlideRawClient);
}

class ValkeyGlideAdapter extends EventEmitter implements IRedisClient {
  private scripts = new Map<string, LuaScript>();
  private readonly scriptsBySha = new Map<string, LuaScript>();
  private readonly scriptLoadPromises = new Map<string, Promise<void>>();
  private raw?: ValkeyGlideRawClient;
  private readonly rawPromise?: Promise<ValkeyGlideRawClient>;
  private statusOverride: string | undefined;
  private connecting?: Promise<void>;
  private readyEmitted = false;
  private closed = false;
  // Operations that have been admitted and may be using the raw client. The
  // raw Glide client multiplexes concurrent requests over its connection, so
  // ordinary commands run concurrently; this set only lets close() and
  // exclusive operations wait for them to settle.
  private readonly inFlight = new Set<Promise<void>>();
  // Operations waiting for an in-flight slot, in arrival order.
  private readonly admissionQueue: (() => void)[] = [];
  // Set while an exclusive operation (a blocking command or a manual
  // MULTI/EXEC sequence) is waiting for, or holding, the connection.
  private exclusiveGate?: Promise<void>;
  private closingPromise?: Promise<void>;
  private activeBlockingCommands = 0;
  // Server-side IDs, fetched before the first blocking command. Cluster IDs
  // are paired with their node address for targeted cleanup (see closeRaw).
  private blockingClients?: { id: string; options?: GlideCommandOptions }[];

  constructor(
    rawOrPromise: ValkeyGlideRawClient | Promise<ValkeyGlideRawClient>,
    private readonly connectionName?: string,
    // The adapter this one was duplicated from.
    private readonly source?: ValkeyGlideAdapter,
  ) {
    super();

    if (rawOrPromise instanceof Promise) {
      this.rawPromise = rawOrPromise;
      void this.connect().catch(error => this.emit('error', error as Error));
    } else {
      this.raw = rawOrPromise;
    }
  }

  get status(): string {
    if (this.statusOverride) {
      return this.statusOverride;
    }
    if (this.closed) {
      return 'end';
    }
    if (this.readyEmitted) {
      return 'ready';
    }
    return 'wait';
  }

  set status(value: string) {
    if (value === 'end') {
      this.disconnect();
    }
    this.statusOverride = value;
  }

  get isCluster(): boolean {
    const name = this.raw?.constructor?.name ?? '';
    return name.includes('Cluster');
  }

  get options(): Record<string, any> {
    return this.raw?.config ?? this.raw?.options ?? {};
  }

  set options(_value: Record<string, any>) {
    // no-op
  }

  private ensureOpen(): void {
    if (this.closed) {
      throw new ConnectionClosedError();
    }
  }

  private normalizeError(error: unknown): never {
    if (
      error instanceof ConnectionClosedError ||
      (error instanceof Error && error.name === 'ClosingError')
    ) {
      throw new ConnectionClosedError((error as Error).message, error as Error);
    }

    throw error;
  }

  private async ensureRaw(): Promise<ValkeyGlideRawClient> {
    if (this.raw) {
      return this.raw;
    }
    if (!this.rawPromise) {
      throw new Error(
        'BullMQ: Valkey Glide client not initialized - missing raw client ' +
          'and client promise. Please report this as a bug.',
      );
    }
    this.raw = await this.rawPromise;
    return this.raw;
  }

  private get inFlightLimit(): number {
    const limit = (this.raw?.config ?? this.raw?.options)
      ?.inflightRequestsLimit;
    return typeof limit === 'number' && limit > 0
      ? limit
      : GLIDE_DEFAULT_INFLIGHT_REQUESTS_LIMIT;
  }

  private async settleInFlight(): Promise<void> {
    while (this.inFlight.size > 0) {
      await Promise.allSettled(this.inFlight);
    }
  }

  /**
   * Runs `fn` against the raw client.
   *
   * Ordinary operations are not serialized: Glide pipelines concurrent
   * requests over its multiplexed connection (like ioredis does), so they are
   * handed to it as soon as they are issued. Glide does not guarantee that
   * concurrent requests reach the server in the order they were issued;
   * callers that need ordering must await each call or use one batch.
   *
   * Exclusive operations wait for every admitted operation to settle and keep
   * later ones out until they finish. They are used for:
   * - blocking commands, because anything sent behind them on the same
   *   connection would wait server-side for the whole block (and hit Glide's
   *   request timeout);
   * - the manual MULTI/EXEC fallback, which spans several requests that must
   *   not interleave with other commands.
   */
  private async runOperation<T>(
    fn: (raw: ValkeyGlideRawClient) => Promise<T>,
    exclusive = false,
  ): Promise<T> {
    this.ensureOpen();
    let releaseGate: (() => void) | undefined;
    let tracker: Promise<void> | undefined;
    let settle: (() => void) | undefined;

    try {
      if (!this.raw) {
        // The in-flight limit comes from the raw client's configuration.
        await this.ensureRaw();
      }

      while (this.exclusiveGate || this.inFlight.size >= this.inFlightLimit) {
        if (this.exclusiveGate) {
          await this.exclusiveGate;
        } else {
          // Queue here rather than in Glide, which rejects requests beyond its
          // in-flight limit instead of queueing them.
          await new Promise<void>(resolve => this.admissionQueue.push(resolve));
        }
      }

      if (exclusive) {
        this.exclusiveGate = new Promise<void>(resolve => {
          releaseGate = resolve;
        });
        await this.settleInFlight();
      }

      // Admission must happen synchronously after the gate check so that an
      // exclusive operation or close() never misses an operation that is about
      // to use the raw client.
      tracker = new Promise<void>(resolve => {
        settle = resolve;
      });
      this.inFlight.add(tracker);

      this.ensureOpen();
      const raw = await this.ensureRaw();
      this.ensureOpen();
      return await fn(raw);
    } catch (error) {
      this.normalizeError(error);
    } finally {
      if (tracker) {
        this.inFlight.delete(tracker);
        settle!();
        this.admissionQueue.shift()?.();
      }
      if (releaseGate) {
        this.exclusiveGate = undefined;
        releaseGate();
      }
    }
  }

  private async runRawCommand(
    args: GlideArg[],
    options?: GlideCommandOptions,
  ): Promise<any> {
    const blockingCommand = isBlockingCommand(args);

    return this.runOperation(async raw => {
      if (
        blockingCommand &&
        this.source &&
        this.blockingClients === undefined
      ) {
        try {
          const ids = await raw.customCommand(['CLIENT', 'ID'], {
            decoder: GLIDE_STRING_DECODER,
            ...(this.isCluster ? { route: 'allPrimaries' as const } : {}),
          });
          // IDs are node-local. Never send a cluster ID to a random node:
          // it could belong to an unrelated client there.
          this.blockingClients = this.isCluster
            ? (isKeyValueArray(ids) ? ids : []).map(({ key, value }) => ({
                id: toStringValue(value),
                options: {
                  route: { type: 'routeByAddress', host: toStringValue(key) },
                },
              }))
            : [{ id: toStringValue(ids) }];
        } catch {
          // Best effort: only used to clean up after close(). Do not retry.
          this.blockingClients = [];
        }
        this.ensureOpen();
      }

      if (blockingCommand) {
        this.activeBlockingCommands++;
      }

      try {
        return await raw.customCommand(args, options);
      } finally {
        if (blockingCommand) {
          this.activeBlockingCommands--;
        }
      }
    }, blockingCommand);
  }

  private ensureScriptLoaded(script: LuaScript): Promise<void> {
    let pendingLoad = this.scriptLoadPromises.get(script.sha);

    if (!pendingLoad) {
      pendingLoad = this.runRawCommand(['SCRIPT', 'LOAD', script.lua])
        .then(() => {})
        .catch(() => {
          // Ignore script preload errors here – runCommand has NOSCRIPT fallback
          // for non-transactional usage, and transactional callers will surface
          // the underlying Redis error if the script still is not available.
        });
      this.scriptLoadPromises.set(script.sha, pendingLoad);
    }

    return pendingLoad;
  }

  private async applyConnectionNameIfNeeded(): Promise<void> {
    if (!this.connectionName) {
      return;
    }
    await this.runRawCommand(['CLIENT', 'SETNAME', this.connectionName], {
      decoder: GLIDE_STRING_DECODER,
    });
  }

  private async clearConnectionNameIfNeeded(
    raw: ValkeyGlideRawClient,
  ): Promise<void> {
    if (!this.connectionName) {
      return;
    }

    try {
      await raw.customCommand(['CLIENT', 'SETNAME', ''], {
        decoder: GLIDE_STRING_DECODER,
      });
    } catch {
      // ignore
    }
  }

  private async recreateRaw(): Promise<void> {
    const raw = await this.ensureRaw();
    const clientConstructor = raw.constructor;
    const createClient =
      clientConstructor?.createClient?.bind(clientConstructor);
    const config = raw.config ?? raw.options;

    if (!createClient || !config) {
      throw new Error(
        'BullMQ: Cannot recreate Valkey Glide client: missing createClient() method or ' +
          'config object. Ensure the client was created via GlideClient.createClient() ' +
          'or GlideClusterClient.createClient().',
      );
    }

    this.raw = await createClient(config);
    this.blockingClients = undefined;
    // Glide closes clients permanently, so a recreated raw connection starts
    // with an empty server-side script cache.
    this.scriptLoadPromises.clear();
  }

  async connect(): Promise<void> {
    if (this.connecting) {
      return this.connecting;
    }

    this.connecting = (async () => {
      // A pending close is still waiting for in-flight commands before it
      // closes the current raw client; let it finish so it cannot close (or
      // skip closing and leak) a client that is being replaced here.
      if (this.closingPromise) {
        await this.closingPromise;
      }

      if (this.closed && this.raw) {
        await this.recreateRaw();
      }

      this.closed = false;
      this.statusOverride = undefined;
      await this.ensureRaw();
      try {
        await this.applyConnectionNameIfNeeded();
      } catch (error) {
        if (this.closed && error instanceof ConnectionClosedError) {
          return;
        }
        throw error;
      }
      if (this.closed) {
        return;
      }
      this.readyEmitted = true;
      this.emit('ready');
    })().finally(() => {
      this.connecting = undefined;
    });

    return this.connecting;
  }

  private closeRaw(): Promise<void> {
    if (!this.closingPromise) {
      const closeRaw = () => {
        if (!this.raw) {
          return;
        }

        try {
          this.raw.close();
        } catch {
          // ignore
        }
      };

      this.closingPromise = (
        this.activeBlockingCommands > 0
          ? Promise.resolve().then(async () => {
              closeRaw();
              // Glide rejects the blocked request at once, but leaves the
              // server-side connection (still blocked and named) open for a
              // while. Have it killed from the connection this one was
              // duplicated from, as ioredis would by destroying its socket.
              if (this.source && !this.source.closed) {
                for (const { id, options } of this.blockingClients ?? []) {
                  try {
                    await this.source.runRawCommand(
                      ['CLIENT', 'KILL', 'ID', id],
                      options,
                    );
                  } catch {
                    // Best effort: ACLs or topology changes may prevent cleanup.
                  }
                }
              }
            })
          : this.settleInFlight().then(async () => {
              if (!this.closed) {
                return;
              }

              if (this.raw) {
                await this.clearConnectionNameIfNeeded(this.raw);
              }
              closeRaw();
            })
      ).finally(() => {
        this.closingPromise = undefined;
      });
    }

    return this.closingPromise;
  }

  disconnect(reconnect = false): void {
    if (this.closed && !reconnect) {
      return;
    }

    this.closed = true;
    this.readyEmitted = false;
    this.statusOverride = reconnect ? undefined : 'end';

    this.emit('close');

    if (reconnect) {
      void this.closeRaw()
        .then(() => {
          this.emit('reconnecting');
          return this.connect();
        })
        .catch(error => this.emit('error', error as Error));
      return;
    }

    void this.closeRaw();
    this.emit('end');
  }

  async quit(): Promise<string> {
    if (this.closed) {
      await this.closingPromise;
      setImmediate(() => {
        this.emit('end');
        this.emit('close');
      });
      return 'OK';
    }

    this.closed = true;
    this.readyEmitted = false;
    this.statusOverride = 'end';
    await this.closeRaw();
    setImmediate(() => {
      this.emit('end');
      this.emit('close');
    });
    return 'OK';
  }

  duplicate(...args: any[]): IRedisClient {
    const options = (args[0] ?? {}) as { connectionName?: string };

    const duplicated = (async () => {
      const raw = await this.ensureRaw();
      const clientConstructor = raw.constructor;
      const createClient =
        clientConstructor?.createClient?.bind(clientConstructor);
      const config = raw.config ?? raw.options;

      if (!createClient || !config) {
        throw new Error(
          'BullMQ: Cannot duplicate Valkey Glide client: missing createClient() or ' +
            'config. Ensure the client was created via GlideClient.createClient()/' +
            'GlideClusterClient.createClient().',
        );
      }

      return createClient(config);
    })();

    return new ValkeyGlideAdapter(duplicated, options.connectionName, this);
  }

  defineCommand(
    name: string,
    definition: { numberOfKeys: number; lua: string; readOnly?: boolean },
  ): void {
    const sha = createHash('sha1').update(definition.lua).digest('hex');
    const script = {
      sha,
      lua: definition.lua,
      numberOfKeys: definition.numberOfKeys,
    };

    this.scripts.set(name, script);
    this.scriptsBySha.set(sha, script);
    (this as any)[name] = (...args: any[]) => this.runCommand(name, args);
    void this.ensureScriptLoaded(script);
  }

  async runCommand(name: string, args: any[]): Promise<any> {
    const script = this.scripts.get(name);
    if (!script) {
      throw new Error(
        `BullMQ: command "${name}" is not defined. Use defineCommand() before runCommand().`,
      );
    }

    const normalizedArgs = normalizeScriptArgs(args);
    const keys = normalizedArgs.slice(0, script.numberOfKeys).map(toGlideArg);
    const argv = normalizedArgs.slice(script.numberOfKeys).map(toGlideArg);

    const evalShaArgs: GlideArg[] = [
      'EVALSHA',
      script.sha,
      String(script.numberOfKeys),
      ...keys,
      ...argv,
    ];

    // Commands are no longer queued behind the SCRIPT LOAD issued by
    // defineCommand(), so wait for it (a settled promise once loaded) to avoid
    // a needless NOSCRIPT round trip. Load failures are handled below.
    await this.ensureScriptLoaded(script);

    try {
      return await this.runRawCommand(evalShaArgs);
    } catch (err: any) {
      if (
        typeof err?.message === 'string' &&
        err.message.toLowerCase().includes('noscript')
      ) {
        return this.runRawCommand([
          'EVAL',
          script.lua,
          String(script.numberOfKeys),
          ...keys,
          ...argv,
        ]);
      }
      throw err;
    }
  }

  multi(): IRedisTransaction {
    return new ValkeyGlideTransaction(this, this.scripts);
  }

  pipeline(): IRedisTransaction {
    return this.multi();
  }

  async hgetall(key: string): Promise<Record<string, string>> {
    return normalizeHashReply(await this.runRawCommand(['HGETALL', key]));
  }

  async hget(key: string, field: string): Promise<string | null> {
    const value = await this.runRawCommand(['HGET', key, field]);
    return value == null ? null : toStringValue(value);
  }

  async hmget(key: string, ...fields: string[]): Promise<(string | null)[]> {
    const value = await this.runRawCommand(['HMGET', key, ...fields]);
    return Array.isArray(value)
      ? value.map(item => (item == null ? null : toStringValue(item)))
      : [];
  }

  async hset(
    key: string,
    data: Record<string, string | number>,
  ): Promise<number> {
    const args: GlideArg[] = ['HSET', key];
    for (const [field, value] of Object.entries(data)) {
      args.push(field, toGlideArg(value));
    }
    return Number(await this.runRawCommand(args));
  }

  async hdel(key: string, ...fields: string[]): Promise<number> {
    return Number(await this.runRawCommand(['HDEL', key, ...fields]));
  }

  async hexists(key: string, field: string): Promise<number> {
    const result = await this.runRawCommand(['HEXISTS', key, field]);
    if (typeof result === 'boolean') {
      return result ? 1 : 0;
    }
    return Number(result);
  }

  async get(key: string): Promise<string | null> {
    const value = await this.runRawCommand(['GET', key]);
    return value == null ? null : toStringValue(value);
  }

  async set(
    key: string,
    value: string | number,
    options?: { PX?: number; EX?: number },
  ): Promise<string | null> {
    const args: GlideArg[] = ['SET', key, toGlideArg(value)];
    if (options?.PX != null) {
      args.push('PX', String(options.PX));
    } else if (options?.EX != null) {
      args.push('EX', String(options.EX));
    }
    const result = await this.runRawCommand(args);
    return result == null ? null : toStringValue(result);
  }

  async del(...keys: string[]): Promise<number> {
    if (keys.length === 0) {
      return 0;
    }
    return Number(await this.runRawCommand(['DEL', ...keys]));
  }

  async zrange(
    key: string,
    start: number,
    end: number,
    options?: { WITHSCORES?: boolean },
  ): Promise<string[]> {
    const args: GlideArg[] = ['ZRANGE', key, String(start), String(end)];
    if (options?.WITHSCORES) {
      args.push('WITHSCORES');
    }
    const result = await this.runRawCommand(args);
    return normalizeSortedSetReply(result, options?.WITHSCORES);
  }

  async zrevrange(
    key: string,
    start: number,
    end: number,
    options?: { WITHSCORES?: boolean },
  ): Promise<string[]> {
    const args: GlideArg[] = ['ZREVRANGE', key, String(start), String(end)];
    if (options?.WITHSCORES) {
      args.push('WITHSCORES');
    }
    const result = await this.runRawCommand(args);
    return normalizeSortedSetReply(result, options?.WITHSCORES);
  }

  async zcard(key: string): Promise<number> {
    return Number(await this.runRawCommand(['ZCARD', key]));
  }

  async zscore(key: string, member: string): Promise<string | null> {
    const result = await this.runRawCommand(['ZSCORE', key, member]);
    return result == null ? null : toStringValue(result);
  }

  async lrange(key: string, start: number, end: number): Promise<string[]> {
    const result = await this.runRawCommand([
      'LRANGE',
      key,
      String(start),
      String(end),
    ]);
    return Array.isArray(result) ? result.map(toStringValue) : [];
  }

  async llen(key: string): Promise<number> {
    return Number(await this.runRawCommand(['LLEN', key]));
  }

  async ltrim(key: string, start: number, end: number): Promise<string> {
    const result = await this.runRawCommand([
      'LTRIM',
      key,
      String(start),
      String(end),
    ]);
    return result == null ? 'OK' : toStringValue(result);
  }

  async lpos(key: string, value: string): Promise<number | null> {
    const result = await this.runRawCommand(['LPOS', key, value]);
    return result == null ? null : Number(result);
  }

  async smembers(key: string): Promise<string[]> {
    const result = await this.runRawCommand(['SMEMBERS', key]);
    return Array.isArray(result) ? result.map(toStringValue) : [];
  }

  async xadd(
    key: string,
    id: string,
    fields: Record<string, string | number>,
    options?: { MAXLEN?: number; approximate?: boolean },
  ): Promise<string> {
    const args: GlideArg[] = ['XADD', key];

    if (options?.MAXLEN != null) {
      args.push('MAXLEN');
      if (options.approximate !== false) {
        args.push('~');
      }
      args.push(String(options.MAXLEN));
    }

    args.push(id);

    for (const [field, value] of Object.entries(fields)) {
      args.push(field, toGlideArg(value));
    }

    return toStringValue(await this.runRawCommand(args));
  }

  async xread(
    streams: { key: string; id: string }[],
    options?: { BLOCK?: number; COUNT?: number },
  ): Promise<any> {
    const args: GlideArg[] = ['XREAD'];

    if (options?.BLOCK != null) {
      args.push('BLOCK', String(options.BLOCK));
    }

    if (options?.COUNT != null) {
      args.push('COUNT', String(options.COUNT));
    }

    args.push('STREAMS');
    for (const stream of streams) {
      args.push(stream.key);
    }
    for (const stream of streams) {
      args.push(stream.id);
    }

    return normalizeXReadReply(await this.runRawCommand(args));
  }

  async xtrim(
    key: string,
    strategy: 'MAXLEN',
    threshold: number,
    options?: { approximate?: boolean },
  ): Promise<number> {
    const args: GlideArg[] = ['XTRIM', key, strategy];
    if (options?.approximate !== false) {
      args.push('~');
    }
    args.push(String(threshold));
    return Number(await this.runRawCommand(args));
  }

  async bzpopmin(
    key: string,
    timeout: number,
  ): Promise<[key: string, member: string, score: string] | null> {
    const result = await this.runRawCommand(['BZPOPMIN', key, String(timeout)]);
    if (!result) {
      return null;
    }

    if (Array.isArray(result) && result.length >= 3) {
      return [
        toStringValue(result[0]),
        toStringValue(result[1]),
        toStringValue(result[2]),
      ];
    }

    return null;
  }

  async info(): Promise<string> {
    // Resolve the raw client inside the operation callback so cluster
    // detection sees duplicated clients' raw client while closure errors are
    // still normalized. In cluster mode INFO must be routed to a single node.
    return toStringValue(
      await this.runOperation(raw =>
        raw.customCommand(
          ['INFO'],
          raw.constructor?.name?.includes('Cluster')
            ? { route: 'randomNode' }
            : undefined,
        ),
      ),
    );
  }

  async clientSetName(name: string): Promise<any> {
    return this.runRawCommand(['CLIENT', 'SETNAME', name], {
      decoder: GLIDE_STRING_DECODER,
    });
  }

  async clientList(): Promise<string> {
    return toStringValue(
      await this.runRawCommand(['CLIENT', 'LIST'], {
        decoder: GLIDE_STRING_DECODER,
      }),
    );
  }

  async clientInfo(): Promise<string> {
    return toStringValue(
      await this.runRawCommand(['CLIENT', 'INFO'], {
        decoder: GLIDE_STRING_DECODER,
      }),
    );
  }

  async scan(
    cursor: string | number,
    options: { MATCH?: string; COUNT?: number },
  ): Promise<[string, string[]]> {
    const args: GlideArg[] = ['SCAN', String(cursor)];

    if (options?.MATCH) {
      args.push('MATCH', options.MATCH);
    }

    if (options?.COUNT != null) {
      args.push('COUNT', String(options.COUNT));
    }

    return normalizeScanReply(await this.runRawCommand(args));
  }

  scanStream(options: { match: string; count?: number }): Readable {
    let cursor = '0';
    let running = false;

    const stream = new Readable({
      objectMode: true,
      read: () => {
        if (running) {
          return;
        }

        running = true;

        (async () => {
          do {
            const [nextCursor, keys] = await this.scan(cursor, {
              MATCH: options.match,
              COUNT: options.count,
            });

            cursor = nextCursor;
            if (keys.length > 0 && !stream.push(keys)) {
              return;
            }
          } while (cursor !== '0');

          stream.push(null);
        })()
          .catch(err => stream.destroy(err as Error))
          .finally(() => {
            running = false;
          });
      },
    });

    return stream;
  }

  async keys(pattern: string): Promise<string[]> {
    const result = await this.runRawCommand(['KEYS', pattern]);
    return Array.isArray(result) ? result.map(toStringValue) : [];
  }

  async exists(...keys: string[]): Promise<number> {
    if (keys.length === 0) {
      return 0;
    }
    const result = await this.runRawCommand(['EXISTS', ...keys]);
    if (typeof result === 'boolean') {
      return result ? 1 : 0;
    }
    return Number(result);
  }

  async zadd(key: string, ...args: any[]): Promise<number> {
    const commandArgs: GlideArg[] = ['ZADD', key];
    for (let i = 0; i < args.length; i += 2) {
      commandArgs.push(toGlideArg(args[i]), toGlideArg(args[i + 1]));
    }
    return Number(await this.runRawCommand(commandArgs));
  }

  async zrem(key: string, ...members: string[]): Promise<number> {
    return Number(await this.runRawCommand(['ZREM', key, ...members]));
  }

  async xlen(key: string): Promise<number> {
    return Number(await this.runRawCommand(['XLEN', key]));
  }

  async xrevrange(
    key: string,
    end: string,
    start: string,
    ...rest: any[]
  ): Promise<any[]> {
    const args: GlideArg[] = ['XREVRANGE', key, end, start];
    if (rest[0] === 'COUNT') {
      args.push('COUNT', toGlideArg(rest[1]));
    }
    return normalizeXRangeReply(await this.runRawCommand(args));
  }

  async sadd(key: string, ...members: (string | number)[]): Promise<number> {
    return Number(
      await this.runRawCommand([
        'SADD',
        key,
        ...members.map(member => toGlideArg(member)),
      ]),
    );
  }

  async scard(key: string): Promise<number> {
    return Number(await this.runRawCommand(['SCARD', key]));
  }

  async lpush(key: string, ...values: string[]): Promise<number> {
    return Number(await this.runRawCommand(['LPUSH', key, ...values]));
  }

  async rpop(key: string): Promise<string | null> {
    const result = await this.runRawCommand(['RPOP', key]);
    return result == null ? null : toStringValue(result);
  }

  async incr(key: string): Promise<number> {
    return Number(await this.runRawCommand(['INCR', key]));
  }

  async incrby(key: string, increment: number): Promise<number> {
    return Number(await this.runRawCommand(['INCRBY', key, String(increment)]));
  }

  async flushall(): Promise<string> {
    const result = await this.runRawCommand(['FLUSHALL']);
    return result == null ? 'OK' : toStringValue(result);
  }

  async execQueuedCommands(
    commands: { args: GlideArg[]; transform?: (value: unknown) => unknown }[],
  ): Promise<[Error | null, any][] | null> {
    const requiredScripts = commands
      .map(command =>
        String(command.args[0]).toUpperCase() === 'EVALSHA'
          ? this.scriptsBySha.get(toStringValue(command.args[1]))
          : undefined,
      )
      .filter((script): script is LuaScript => Boolean(script));

    if (requiredScripts.length > 0) {
      await Promise.all(
        requiredScripts.map(script => this.ensureScriptLoaded(script)),
      );
    }

    // A Glide batch is sent as a single atomic request, so it can share the
    // multiplexed connection with concurrent commands.
    const batchResult = await this.runOperation<
      [Error | null, any][] | null | typeof MANUAL_TRANSACTION
    >(async raw => {
      if (typeof raw.exec === 'function') {
        const nativeBatch = createGlideBatch(true);
        const batch = nativeBatch ?? createCompatibilityBatch();

        if (batch) {
          for (const command of commands) {
            batch.customCommand(command.args);
          }

          let execResult: any[] | null;
          try {
            execResult = await raw.exec(batch, false);
          } catch (err) {
            if (nativeBatch) {
              throw err;
            }
            execResult = null;
          }

          if (!execResult) {
            if (nativeBatch) {
              return null;
            }
          } else {
            return execResult.map((value, index) => {
              if (value instanceof Error) {
                return [value, null] as [Error | null, any];
              }

              const transform = commands[index]?.transform;
              return [null, transform ? transform(value) : value] as [
                Error | null,
                any,
              ];
            });
          }
        }
      }

      return MANUAL_TRANSACTION;
    });

    if (batchResult !== MANUAL_TRANSACTION) {
      return batchResult;
    }

    // The manual fallback spans several requests (MULTI, the queued commands,
    // EXEC), so no other command may be sent on the connection meanwhile.
    return this.runOperation(async raw => {
      await raw.customCommand(['MULTI']);

      try {
        for (const command of commands) {
          // During MULTI queueing Redis replies with "QUEUED". For commands such
          // as HGETALL, Glide's default decoder expects a structured reply and
          // throws if it receives this simple string, so force string decoding.
          await raw.customCommand(command.args, {
            decoder: GLIDE_STRING_DECODER,
          });
        }

        const execResult = await raw.customCommand(['EXEC']);

        if (!execResult) {
          return null;
        }

        const results = Array.isArray(execResult) ? execResult : [execResult];

        return results.map((value, index) => {
          if (value instanceof Error) {
            return [value, null] as [Error | null, any];
          }

          const transform = commands[index]?.transform;
          return [null, transform ? transform(value) : value] as [
            Error | null,
            any,
          ];
        });
      } catch (err) {
        try {
          await raw.customCommand(['DISCARD']);
        } catch {
          // ignore
        }
        throw err;
      }
    }, true);
  }
}

class ValkeyGlideTransaction implements IRedisTransaction {
  private readonly commands: {
    args: GlideArg[];
    transform?: (value: unknown) => unknown;
  }[] = [];

  constructor(
    private readonly adapter: ValkeyGlideAdapter,
    private readonly scripts: Map<string, LuaScript>,
  ) {}

  private queueCommand(
    args: GlideArg[],
    transform?: (value: unknown) => unknown,
  ): this {
    this.commands.push({ args, transform });
    return this;
  }

  hgetall(key: string): this {
    return this.queueCommand(['HGETALL', key], normalizeHashReply);
  }

  hset(key: string, data: Record<string, string | number>): this {
    const args: GlideArg[] = ['HSET', key];
    for (const [field, value] of Object.entries(data)) {
      args.push(field, toGlideArg(value));
    }
    return this.queueCommand(args);
  }

  hscan(
    key: string,
    cursor: string | number,
    options?: { COUNT?: number },
  ): this {
    const args: GlideArg[] = ['HSCAN', key, String(cursor)];
    if (options?.COUNT != null) {
      args.push('COUNT', String(options.COUNT));
    }

    return this.queueCommand(args, value => {
      if (Array.isArray(value) && value.length >= 2) {
        return [toStringValue(value[0]), flattenFieldPairs(value[1])];
      }
      return ['0', []];
    });
  }

  smembers(key: string): this {
    return this.queueCommand(['SMEMBERS', key], value =>
      Array.isArray(value) ? value.map(item => toStringValue(item)) : [],
    );
  }

  sscan(
    key: string,
    cursor: string | number,
    options?: { COUNT?: number },
  ): this {
    const args: GlideArg[] = ['SSCAN', key, String(cursor)];
    if (options?.COUNT != null) {
      args.push('COUNT', String(options.COUNT));
    }

    return this.queueCommand(args, value => {
      if (Array.isArray(value) && value.length >= 2) {
        const members = Array.isArray(value[1])
          ? value[1].map(item => toStringValue(item))
          : [];
        return [toStringValue(value[0]), members];
      }
      return ['0', []];
    });
  }

  zrange(key: string, start: number, end: number): this {
    return this.queueCommand(['ZRANGE', key, String(start), String(end)]);
  }

  lrange(key: string, start: number, end: number): this {
    return this.queueCommand(['LRANGE', key, String(start), String(end)]);
  }

  llen(key: string): this {
    return this.queueCommand(['LLEN', key]);
  }

  del(...keys: string[]): this {
    if (keys.length > 0) {
      this.queueCommand(['DEL', ...keys]);
    }
    return this;
  }

  runCommand(name: string, args: any[]): this {
    const script = this.scripts.get(name);
    if (!script) {
      throw new Error(
        `BullMQ: command "${name}" is not defined. Use defineCommand() before adding it to transactions.`,
      );
    }

    const normalizedArgs = normalizeScriptArgs(args);
    const keys = normalizedArgs.slice(0, script.numberOfKeys).map(toGlideArg);
    const argv = normalizedArgs.slice(script.numberOfKeys).map(toGlideArg);

    return this.queueCommand([
      'EVALSHA',
      script.sha,
      String(script.numberOfKeys),
      ...keys,
      ...argv,
    ]);
  }

  exec(): Promise<[Error | null, any][] | null> {
    return this.adapter.execQueuedCommands(this.commands);
  }
}
