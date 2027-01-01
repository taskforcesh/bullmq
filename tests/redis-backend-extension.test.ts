import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import {
  BackendFactory,
  FlowProducer,
  JobJson,
  Queue,
  RedisConnection,
  RedisQueueBackend,
  Worker,
} from '../src';
import { randomUUID } from '../src/utils';
import {
  createRedisBackendFactory,
  RedisBackendFactoryOptions,
} from '../src/utils/create-backend';
import { cleanupQueue } from './utils/cleanup-queue';
import { createTestConnection } from './utils/connection-factory';

const prefix = process.env.BULLMQ_TEST_PREFIX || 'bull';

class CustomConnection extends RedisConnection {}

class CustomBackend extends RedisQueueBackend {
  decodedFields: string[][] = [];

  protected decodeJob(raw: Record<string, string>): JobJson {
    this.decodedFields.push(Object.keys(raw));
    return super.decodeJob(raw);
  }

  protected getInfrastructureKeySuffixes(): Set<string> {
    return super.getInfrastructureKeySuffixes().add('custom');
  }
}

const createCustomBackend = createRedisBackendFactory({
  Connection: CustomConnection,
  Backend: CustomBackend,
});

describe('Redis backend extension points', () => {
  it('requires a Backend class to type a factory as a custom backend', () => {
    // @ts-expect-error a custom backend type needs its constructor
    createRedisBackendFactory<CustomBackend>();
    // @ts-expect-error a custom backend type needs its constructor
    createRedisBackendFactory<CustomBackend>({ Connection: CustomConnection });
    // A stored options object (no excess-property check) keeps the custom type.
    const options = { Connection: CustomConnection, Backend: CustomBackend };
    const factory: BackendFactory<CustomBackend> =
      createRedisBackendFactory(options);
    expect(factory).toBeTypeOf('function');
    // An explicitly typed options object is accepted as well.
    const typed: RedisBackendFactoryOptions<CustomBackend> = {
      Backend: CustomBackend,
    };
    const typedFactory: BackendFactory<CustomBackend> =
      createRedisBackendFactory(typed);
    expect(typedFactory).toBeTypeOf('function');
    expect(createRedisBackendFactory()).toBeTypeOf('function');
  });

  let queueName: string;
  let connection: ReturnType<typeof createTestConnection>;

  beforeEach(() => {
    queueName = `test-${randomUUID()}`;
    connection = createTestConnection();
  });

  afterEach(async () => {
    await cleanupQueue(queueName, prefix);
    await connection.quit();
  });

  it('instantiates the given connection and backend classes', async () => {
    const worker = new Worker(
      queueName,
      null,
      {
        connection,
        prefix,
        autorun: false,
      },
      createCustomBackend,
    );
    try {
      const backend = worker.getBackend();
      expect(backend).toBeInstanceOf(CustomBackend);
      expect(backend.connection).toBeInstanceOf(CustomConnection);
      expect(backend.blockingConnection).toBeInstanceOf(CustomConnection);
    } finally {
      await worker.close();
    }
  });

  it('keeps the backend class for sibling queues', async () => {
    const flow = new FlowProducer({ connection, prefix }, createCustomBackend);
    try {
      const sibling = flow.getBackend().forQueue(`other-${randomUUID()}`);
      expect(sibling).toBeInstanceOf(CustomBackend);
    } finally {
      await flow.close();
    }
  });

  it('decodes every fetched and read job with decodeJob', async () => {
    const queue = new Queue(
      queueName,
      { connection, prefix },
      createCustomBackend,
    );
    const worker = new Worker(
      queueName,
      async () => 'done',
      { connection, prefix, autorun: false },
      createCustomBackend,
    );
    try {
      const { id } = await queue.add('test', { foo: 'bar' });

      const job = await worker.getNextJob('token');
      expect(job?.id).toBe(id);
      expect(worker.getBackend().decodedFields).toHaveLength(1);
      expect(worker.getBackend().decodedFields[0]).toContain('data');

      const fetched = await queue.getJob(id!);
      expect(fetched?.data).toEqual({ foo: 'bar' });
      expect(queue.getBackend().decodedFields).toHaveLength(1);

      const [active] = await queue.getActive(0, 0);
      expect(active.data).toEqual({ foo: 'bar' });
      expect(queue.getBackend().decodedFields).toHaveLength(2);
    } finally {
      await worker.close();
      await queue.close();
    }
  });

  it('skips extra infrastructure keys when removing orphaned jobs', async () => {
    const queue = new Queue(
      queueName,
      { connection, prefix },
      createCustomBackend,
    );
    const plainQueue = new Queue(queueName, { connection, prefix });
    try {
      const customKey = `${prefix}:${queueName}:custom`;
      await connection.set(customKey, 'infrastructure');

      expect(await queue.removeOrphanedJobs()).toBe(0);
      expect(await connection.get(customKey)).toBe('infrastructure');

      // Without the extra suffix, the key looks like an orphaned job.
      expect(await plainQueue.removeOrphanedJobs()).toBe(1);
      expect(await connection.get(customKey)).toBeNull();
    } finally {
      await plainQueue.close();
      await queue.close();
    }
  });
});
