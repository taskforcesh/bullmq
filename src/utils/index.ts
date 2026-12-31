import { EventEmitter } from 'node:events';
import { AbortController } from '../classes/abort-controller';
export { randomUUID } from 'node:crypto';

import {
  ConnectionClosedError,
  CONNECTION_CLOSED_ERROR_MSG,
} from '../classes/errors/connection-closed-error';
import {
  ChildMessage,
  ContextManager,
  IRedisClient,
  ParentOptions,
  Span,
  Tracer,
} from '../interfaces';
import * as semver from 'semver';

import { SpanKind, TelemetryAttributes } from '../enums';
import { DatabaseType } from '../types';

type RedisLikeClient = {
  connect(...args: any[]): any;
  disconnect(...args: any[]): any;
  duplicate(...args: any[]): any;
};

export const errorObject: { [index: string]: any } = { value: null };

export function tryCatch(
  fn: (...args: any) => any,
  ctx: any,
  args: any[],
): any {
  try {
    return fn.apply(ctx, args);
  } catch (e) {
    errorObject.value = e;
    return errorObject;
  }
}

/**
 * Returns the size of a string in UTF-8 bytes (handles multi-byte characters correctly).
 * @see https://stackoverflow.com/a/23318053/1347170
 * @param str - The string to measure.
 * @returns The byte length of the string when encoded as UTF-8.
 */
export function lengthInUtf8Bytes(str: string): number {
  return Buffer.byteLength(str, 'utf8');
}

export function isEmpty(obj: object): boolean {
  for (const key in obj) {
    if (Object.prototype.hasOwnProperty.call(obj, key)) {
      return false;
    }
  }
  return true;
}

export function array2obj(arr: string[]): Record<string, string> {
  const obj: { [index: string]: string } = {};
  for (let i = 0; i < arr.length; i += 2) {
    obj[arr[i]] = arr[i + 1];
  }
  return obj;
}

export function objectToFlatArray(obj: Record<string, any>): string[] {
  const arr = [];
  for (const key in obj) {
    if (
      Object.prototype.hasOwnProperty.call(obj, key) &&
      obj[key] !== undefined
    ) {
      arr[arr.length] = key;
      arr[arr.length] = obj[key];
    }
  }
  return arr;
}

export function delay(
  ms: number,
  abortController?: AbortController,
): Promise<void> {
  return new Promise(resolve => {
    // eslint-disable-next-line prefer-const
    let timeout: ReturnType<typeof setTimeout> | undefined;
    const callback = () => {
      abortController?.signal.removeEventListener('abort', callback);
      clearTimeout(timeout);
      resolve();
    };
    timeout = setTimeout(callback, ms);
    abortController?.signal.addEventListener('abort', callback);
  });
}

/**
 * Forwards 'error' events from a connection to its owning emitter, but only
 * when a consumer is listening. Emitting 'error' on an EventEmitter with no
 * listeners throws, which would turn a transient connection error (e.g. a
 * failed init handshake before the consumer attached its listener) into an
 * unhandled rejection.
 *
 * @param emitter - The owner emitter (Queue, Worker, FlowProducer, ...).
 * @param connection - The connection whose 'error' events should be forwarded.
 */
export function forwardConnectionError(
  emitter: EventEmitter,
  connection: EventEmitter,
): void {
  connection.on('error', (error: Error) => {
    if (emitter.listenerCount('error') > 0) {
      emitter.emit('error', error);
    }
  });
}

export function increaseMaxListeners(
  emitter: { getMaxListeners(): number; setMaxListeners(n: number): any },
  count: number,
): void {
  const maxListeners = emitter.getMaxListeners();
  emitter.setMaxListeners(maxListeners + count);
}

type Invert<T extends Record<PropertyKey, PropertyKey>> = {
  [V in T[keyof T]]: {
    [K in keyof T]: T[K] extends V ? K : never;
  }[keyof T];
};

export function invertObject<T extends Record<PropertyKey, PropertyKey>>(
  obj: T,
): Invert<T> {
  return Object.entries(obj).reduce((result, [key, value]) => {
    (result as Record<PropertyKey, PropertyKey>)[value] = key;
    return result;
  }, {} as Invert<T>);
}

export const optsDecodeMap = {
  de: 'deduplication',
  fpof: 'failParentOnFailure',
  cpof: 'continueParentOnFailure',
  idof: 'ignoreDependencyOnFailure',
  kl: 'keepLogs',
  rdof: 'removeDependencyOnFailure',
} as const;

export const optsEncodeMap = {
  ...invertObject(optsDecodeMap),
} as const;

export function isRedisInstance(
  obj: any,
): obj is IRedisClient | RedisLikeClient {
  if (!obj) {
    return false;
  }
  const redisApi = ['connect', 'disconnect', 'duplicate'];
  return redisApi.every(name => typeof obj[name] === 'function');
}

export function isRedisCluster(
  obj: unknown,
): obj is IRedisClient & { isCluster: true } {
  return isRedisInstance(obj) && !!(obj as any).isCluster;
}

export function decreaseMaxListeners(
  emitter: { getMaxListeners(): number; setMaxListeners(n: number): any },
  count: number,
): void {
  increaseMaxListeners(emitter, -count);
}

type RemoveAllQueueDataPipeline = {
  del(...keys: string[]): any;
  exec(): Promise<any>;
};

type RemoveAllQueueDataClient = {
  scanStream(options: { match: string; count?: number }): {
    on(event: 'data', listener: (keys: string[]) => void): any;
    on(event: 'end', listener: () => void): any;
    on(event: 'error', listener: (error: Error) => void): any;
  };
  pipeline(): RemoveAllQueueDataPipeline;
  quit(): Promise<any>;

  // Optional to keep compatibility with raw ioredis Redis instances.
  isCluster?: boolean;
};

export async function removeAllQueueData(
  client: RemoveAllQueueDataClient,
  queueName: string,
  prefix = process.env.BULLMQ_TEST_PREFIX || 'bull',
): Promise<void | boolean> {
  if (client.isCluster) {
    // scanStream is not cluster-safe across all key slots.
    // Applies to adapter clients and raw ioredis Cluster clients alike.
    // @see https://github.com/luin/ioredis/issues/175
    return false;
  }
  const pattern = `${prefix}:${queueName}:*`;
  const pendingOperations: Promise<any>[] = [];

  await new Promise<void>((resolve, reject) => {
    const stream = client.scanStream({
      match: pattern,
    });
    stream.on('data', (keys: string[]) => {
      if (keys.length) {
        const pipeline = client.pipeline();
        keys.forEach(key => {
          pipeline.del(key);
        });
        const execPromise = pipeline.exec().catch(error => {
          reject(error);
          throw error;
        });
        pendingOperations.push(execPromise);
      }
    });
    stream.on('end', () => resolve());
    stream.on('error', error => reject(error));
  });

  // Wait for all pipeline operations to complete before closing the connection
  await Promise.all(pendingOperations);

  // Handle connection close with better error handling for Dragonfly
  try {
    await client.quit();
  } catch (error) {
    if (isNotConnectionError(error as Error)) {
      throw error;
    }
  }
}

export function getParentKey(opts: ParentOptions): string | undefined {
  if (opts) {
    return `${opts.queue}:${opts.id}`;
  }
}

export const clientCommandMessageReg =
  /ERR unknown command ['`]\s*client\s*['`]/i;

export const DELAY_TIME_5 = 5000;

export const DELAY_TIME_1 = 100;

export function isNotConnectionError(error: Error): boolean {
  if (error instanceof ConnectionClosedError) {
    return false;
  }
  const { code, message: errorMessage } = error as any;
  return (
    errorMessage !== CONNECTION_CLOSED_ERROR_MSG &&
    !errorMessage.includes('ECONNREFUSED') &&
    code !== 'ECONNREFUSED'
  );
}

interface procSendLike {
  send?(message: any, callback?: (error: Error | null) => void): boolean;
  postMessage?(message: any): void;
}

export const asyncSend = <T extends procSendLike>(
  proc: T,
  msg: any,
): Promise<void> => {
  return new Promise((resolve, reject) => {
    if (typeof proc.send === 'function') {
      proc.send(msg, (err: Error | null) => {
        if (err) {
          reject(err);
        } else {
          resolve();
        }
      });
    } else if (typeof proc.postMessage === 'function') {
      resolve(proc.postMessage(msg));
    } else {
      resolve();
    }
  });
};

export const childSend = (
  proc: NodeJS.Process,
  msg: ChildMessage,
): Promise<void> => asyncSend<NodeJS.Process>(proc, msg);

export const isRedisVersionLowerThan = (
  currentVersion: string,
  minimumVersion: string,
  currentDatabaseType: DatabaseType,
  desiredDatabaseType: DatabaseType = 'redis',
): boolean => {
  if (currentDatabaseType === desiredDatabaseType) {
    const version = semver.valid(semver.coerce(currentVersion)) as string;

    return semver.lt(version, minimumVersion);
  }
  return false;
};

export const parseObjectValues = (obj: {
  [key: string]: string;
}): Record<string, any> => {
  const accumulator: Record<string, any> = {};
  for (const value of Object.entries(obj)) {
    accumulator[value[0]] = JSON.parse(value[1]);
  }

  return accumulator;
};

const getCircularReplacer = (rootReference: any) => {
  const references = new WeakSet();
  references.add(rootReference);
  return (_: string, value: any) => {
    if (typeof value === 'object' && value !== null) {
      if (references.has(value)) {
        return '[Circular]';
      }
      references.add(value);
    }
    return value;
  };
};

export const errorToJSON = (value: any): Record<string, any> => {
  const error: Record<string, any> = {};

  Object.getOwnPropertyNames(value).forEach(function (propName: string) {
    error[propName] = value[propName];
  });

  return JSON.parse(JSON.stringify(error, getCircularReplacer(value)));
};

const INFINITY = 1 / 0;

export const toString = (value: any): string => {
  if (value == null) {
    return '';
  }
  // Exit early for strings to avoid a performance hit in some environments.
  if (typeof value === 'string') {
    return value;
  }
  if (Array.isArray(value)) {
    // Recursively convert values (susceptible to call stack limits).
    return `${value.map(other => (other == null ? other : toString(other)))}`;
  }
  if (
    typeof value == 'symbol' ||
    Object.prototype.toString.call(value) == '[object Symbol]'
  ) {
    return value.toString();
  }
  const result = `${value}`;
  return result === '0' && 1 / value === -INFINITY ? '-0' : result;
};

export const QUEUE_EVENT_SUFFIX = ':qe';

export function removeUndefinedFields<T extends Record<string, any>>(
  obj: Record<string, any>,
) {
  const newObj: any = {};
  for (const key in obj) {
    if (obj[key] !== undefined) {
      newObj[key] = obj[key];
    }
  }
  return newObj as T;
}

/**
 * Wraps the code with telemetry and provides a span for configuration.
 *
 * @param telemetry - telemetry configuration. If undefined, the callback will be executed without telemetry.
 * @param spanKind - kind of the span: Producer, Consumer, Internal
 * @param queueName - queue name
 * @param operation - operation name (such as add, process, etc)
 * @param destination - destination name (normally the queue name)
 * @param callback - code to wrap with telemetry
 * @param srcPropagationMetadata -
 * @returns
 */
export async function trace<T>(
  telemetry:
    | {
        tracer: Tracer;
        contextManager: ContextManager;
      }
    | undefined,
  spanKind: SpanKind,
  queueName: string,
  operation: string,
  destination: string,
  callback: (span?: Span, dstPropagationMetadata?: string) => Promise<T> | T,
  srcPropagationMetadata?: string,
) {
  if (!telemetry) {
    return callback();
  } else {
    const { tracer, contextManager } = telemetry;

    const currentContext = contextManager.active();

    let parentContext;
    if (srcPropagationMetadata) {
      parentContext = contextManager.fromMetadata(
        currentContext,
        srcPropagationMetadata,
      );
    }

    const spanName = destination ? `${operation} ${destination}` : operation;
    const span = tracer.startSpan(
      spanName,
      {
        kind: spanKind,
      },
      parentContext,
    );

    try {
      span.setAttributes({
        [TelemetryAttributes.QueueName]: queueName,
        [TelemetryAttributes.QueueOperation]: operation,
      });

      let messageContext;
      let dstPropagationMetadata: undefined | string;

      if (spanKind === SpanKind.CONSUMER && parentContext) {
        messageContext = span.setSpanOnContext(parentContext);
      } else {
        messageContext = span.setSpanOnContext(currentContext);
      }

      if (callback.length == 2) {
        dstPropagationMetadata = contextManager.getMetadata(messageContext);
      }

      return await contextManager.with(messageContext, () =>
        callback(span, dstPropagationMetadata),
      );
    } catch (err) {
      span.recordException(err as Error);
      throw err;
    } finally {
      span.end();
    }
  }
}

/**
 * Runs a callback detached from the currently active telemetry context.
 *
 * Context managers backed by `AsyncLocalStorage` (the default for
 * OpenTelemetry) bind the active context to every async continuation created
 * inside a span callback. Starting a never ending loop from within such a
 * callback would therefore keep every iteration parented to that single span,
 * so the resulting trace would grow for as long as the process lives.
 *
 * Running the loop under a root context instead makes each iteration start its
 * own trace. `root()` is an optional `ContextManager` capability: adapters
 * built against older versions of the `ContextManager` interface may not
 * implement it. In that case we fall back to running the callback under the
 * currently active context, which preserves prior (untraced-detachment)
 * behavior instead of disabling the caller's feature (e.g. the stalled jobs
 * checker) entirely.
 *
 * @param telemetry - telemetry configuration. If undefined, the callback is executed as is.
 * @param callback - code to run outside of the active context
 * @returns the result of the callback
 */
export function withDetachedContext<T>(
  telemetry: { contextManager: ContextManager } | undefined,
  callback: () => T,
): T {
  const contextManager = telemetry?.contextManager;
  if (!contextManager || typeof contextManager.root !== 'function') {
    return callback();
  }

  return contextManager.with(contextManager.root(), callback);
}

/**
 * Compares two event stream IDs numerically.
 *
 * Supports both Redis stream IDs (`"<ms>-<seq>"`) and PostgreSQL monotonic
 * bigint IDs (`"<seq>"`). Returns `-1` if `a < b`, `0` if equal, or `1` if
 * `a > b`.
 */
export function compareEventIds(a: string, b: string): -1 | 0 | 1 {
  const [aHi = '0', aLo = '0'] = a.split('-');
  const [bHi = '0', bLo = '0'] = b.split('-');
  const aHiBig = BigInt(aHi);
  const bHiBig = BigInt(bHi);
  if (aHiBig !== bHiBig) {
    return aHiBig < bHiBig ? -1 : 1;
  }
  const aLoBig = BigInt(aLo);
  const bLoBig = BigInt(bLo);
  if (aLoBig !== bLoBig) {
    return aLoBig < bLoBig ? -1 : 1;
  }
  return 0;
}
