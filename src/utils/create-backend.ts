import {
  BackendFactory,
  ConnectionOptions,
  IQueueBackend,
  IRedisClient,
  KeyPrefixOptions,
  QueueBaseOptions,
  RedisConnectionClient,
} from '../interfaces';
import { RedisQueueBackend } from '../classes/redis-queue-backend';
import { RedisConnection } from '../classes/redis-connection';
import { QueueKeys } from '../classes/queue-keys';
import { createIORedisClient, isIRedisClient } from '../classes/ioredis-client';
import { isRedisInstance } from './index';

/**
 * Duplicates a caller-supplied client. Native clients (e.g. node-redis) use
 * their own `duplicate()` so {@link RedisConnection} detects the driver of the
 * copy without attaching adapter listeners to the caller's client.
 */
const duplicateClient = (
  client: IRedisClient | RedisConnectionClient,
  connectionName?: string,
): IRedisClient | RedisConnectionClient => {
  if (isIRedisClient(client) || typeof client.defineCommand === 'function') {
    return (
      isIRedisClient(client) ? client : createIORedisClient(client as any)
    ).duplicate(connectionName ? { connectionName } : undefined);
  }
  return client.duplicate(
    connectionName ? { name: connectionName } : undefined,
  );
};

/**
 * Builds the dedicated, blocking connection that a worker needs so its blocking
 * fetch (`BZPOPMIN`) does not stall regular operations. Reuses / duplicates the
 * provided connection options with its own name.
 */
const createBlockingConnection = (
  name: string,
  opts: QueueBaseOptions,
  Connection: RedisConnectionClass,
): RedisConnection => {
  const base64Name = Buffer.from(name).toString('base64');
  const workerName = (opts as { name?: string }).name;
  const connectionName = `${(opts as KeyPrefixOptions).prefix ?? 'bull'}:${base64Name}${
    workerName ? `:w:${workerName}` : ''
  }`;

  return new Connection(
    isRedisInstance(opts.connection)
      ? duplicateClient(opts.connection, connectionName)
      : { ...opts.connection, connectionName },
    {
      shared: false,
      blocking: true,
      skipVersionCheck: opts.skipVersionCheck,
    },
  );
};

/**
 * A {@link RedisConnection} class, or a subclass with the same constructor
 * (e.g. one that loads extra Lua commands).
 */
export type RedisConnectionClass = new (
  ...args: ConstructorParameters<typeof RedisConnection>
) => RedisConnection;

/**
 * A {@link RedisQueueBackend} class, or a subclass with the same constructor.
 */
export type RedisQueueBackendClass<B extends RedisQueueBackend> = new (
  ...args: ConstructorParameters<typeof RedisQueueBackend>
) => B;

export interface RedisBackendFactoryOptions<B extends RedisQueueBackend> {
  /**
   * The connection class used for both the main and the blocking connection.
   * Defaults to {@link RedisConnection}.
   */
  Connection?: RedisConnectionClass;
  /**
   * The backend class to instantiate. Required, so that the factory is typed
   * as the custom backend `B`. To only customize the connection, omit it and
   * use {@link RedisConnectionFactoryOptions}.
   */
  Backend: RedisQueueBackendClass<B>;
}

/**
 * Options for a factory that only customizes the connection and keeps the
 * default {@link RedisQueueBackend}.
 */
export interface RedisConnectionFactoryOptions {
  /**
   * The connection class used for both the main and the blocking connection.
   * Defaults to {@link RedisConnection}.
   */
  Connection?: RedisConnectionClass;
  Backend?: never;
}

/**
 * Builds a Redis {@link BackendFactory} that instantiates the given connection
 * and backend classes. This lets extensions reuse the Redis connection handling
 * (shared/duplicated clients, blocking connections and their names) while
 * providing their own scripts and backend behaviour.
 *
 * @example
 * ```typescript
 * const createMyBackend = createRedisBackendFactory({
 *   Connection: MyRedisConnection,
 *   Backend: MyRedisQueueBackend,
 * });
 * const queue = new Queue('paint', { connection }, createMyBackend);
 * ```
 */
export function createRedisBackendFactory(
  options?: RedisConnectionFactoryOptions,
): BackendFactory<RedisQueueBackend>;
export function createRedisBackendFactory<B extends RedisQueueBackend>(
  options: RedisBackendFactoryOptions<B>,
): BackendFactory<B>;
export function createRedisBackendFactory<
  B extends RedisQueueBackend = RedisQueueBackend,
>({
  Connection = RedisConnection,
  Backend = RedisQueueBackend as unknown as RedisQueueBackendClass<B>,
}: Partial<RedisBackendFactoryOptions<B>> = {}): BackendFactory<B> {
  return (
    name,
    opts,
    { blocking = false, withBlockingConnection = false } = {},
  ) => {
    // A blocking consumer must not block the caller's shared Redis client.
    const mainConnectionOpts =
      blocking && isRedisInstance(opts.connection)
        ? duplicateClient(opts.connection)
        : opts.connection;

    const connection = new Connection(mainConnectionOpts, {
      shared: !blocking && isRedisInstance(opts.connection),
      blocking,
      skipVersionCheck: opts.skipVersionCheck,
      skipWaitingForReady: opts.skipWaitingForReady,
    });

    const blockingConnection = withBlockingConnection
      ? createBlockingConnection(name, opts, Connection)
      : undefined;

    const queueKeys = new QueueKeys((opts as KeyPrefixOptions).prefix);
    const keys = queueKeys.getKeys(name);
    const toKey = (type: string) => queueKeys.toKey(name, type);

    return new Backend(connection, name, keys, toKey, opts, blockingConnection);
  };
}

/**
 * The default ({@link RedisConnection}-based) implementation of
 * {@link BackendFactory}. The backend owns connections it creates, including
 * duplicates, but leaves caller-owned clients open. The
 * high-level classes (Queue, Worker, FlowProducer, …) depend only on
 * {@link IQueueBackend} and never touch a Redis client directly.
 *
 * Other datastores can provide their own {@link BackendFactory} and inject it
 * into the queue classes.
 */
export const createRedisBackend: BackendFactory<RedisQueueBackend> =
  createRedisBackendFactory();

/**
 * The process-wide default {@link BackendFactory} used by the high-level
 * classes ({@link QueueBase}, {@link FlowProducer}) when the caller does not
 * pass an explicit `backendFactory`. Initialised to the Redis backend so the
 * default behaviour is unchanged.
 */
let defaultBackendFactory: BackendFactory = createRedisBackend;

/**
 * Overrides the process-wide default {@link BackendFactory}. Useful to point
 * every Queue/Worker/FlowProducer at a different datastore (e.g. the PostgreSQL
 * backend) without threading a factory through every constructor — notably so
 * the existing test suite can run unchanged against another backend.
 *
 * Pass no argument (or `undefined`) to reset back to the Redis backend.
 *
 * Registration changes runtime behavior, not constructor type defaults.
 * Use {@link withBackend} to retain the factory's types.
 */
export function setDefaultBackendFactory<
  B extends IQueueBackend = IQueueBackend,
  C = ConnectionOptions,
>(factory?: BackendFactory<B, C>): void {
  defaultBackendFactory =
    (factory as unknown as BackendFactory) ?? createRedisBackend;
}

/**
 * Returns the current process-wide default {@link BackendFactory}, typed as the
 * caller's concrete backend `B` and connection-options type `C`.
 */
export function getDefaultBackendFactory<
  B extends IQueueBackend = IQueueBackend,
  C = ConnectionOptions,
>(): BackendFactory<B, C> {
  return defaultBackendFactory as unknown as BackendFactory<B, C>;
}
