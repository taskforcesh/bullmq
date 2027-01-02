import { describe, expect, it, vi } from 'vitest';
import {
  BackendFactory,
  ErrorCode,
  FlowProducer,
  IQueueBackend,
  KeysMap,
} from '../src';
import { QueueKeys } from '../src/classes/queue-keys';

function createMockBackendFactory(
  addFlowImpl: IQueueBackend['addFlow'],
): BackendFactory<IQueueBackend, Record<string, never>> {
  const makeBackend = (queueName: string, prefix = 'bull'): IQueueBackend => {
    const queueKeys = new QueueKeys(prefix);
    const keys: KeysMap = queueKeys.getKeys(queueName);

    const backend = {
      keys,
      qualifiedName: queueKeys.getQueueQualifiedName(queueName),
      closing: undefined,
      minimumBlockTimeout: 0.001,
      toKey: (type: string) => queueKeys.toKey(queueName, type),
      on: vi.fn().mockReturnThis(),
      waitUntilReady: vi.fn().mockResolvedValue(undefined),
      close: vi.fn().mockResolvedValue(undefined),
      disconnect: vi.fn().mockResolvedValue(undefined),
      setName: vi.fn().mockResolvedValue(undefined),
      forQueue: (name: string, queuePrefix?: string) =>
        makeBackend(name, queuePrefix ?? prefix),
      addFlow: vi.fn(addFlowImpl),
    } as unknown as IQueueBackend;

    return backend;
  };

  return (name, opts) => makeBackend(name, opts?.prefix);
}

describe('FlowProducer unit tests', () => {
  describe('add', () => {
    it('throws when a child job returns a backend command error', async () => {
      const commandErr = new Error(
        'ERR value is not an integer or out of range',
      );
      const factory = createMockBackendFactory(async entries => {
        expect(entries).toHaveLength(2);
        return [
          [null, entries[0].jobId],
          [commandErr, null as unknown as string],
        ];
      });

      const flow = new FlowProducer({ connection: {} }, factory);

      await expect(
        flow.add({
          name: 'root',
          queueName: 'test-queue',
          data: {},
          opts: { jobId: 'root' },
          children: [
            {
              name: 'child',
              queueName: 'test-queue',
              data: {},
              opts: { jobId: 'child' },
            },
          ],
        }),
      ).rejects.toThrow(commandErr.message);

      await flow.close();
    });

    it('throws translated flow error when a child job returns a negative error code', async () => {
      const factory = createMockBackendFactory(async entries => {
        expect(entries).toHaveLength(2);
        return [
          [null, entries[0].jobId],
          [null, ErrorCode.ParentJobNotExist],
        ];
      });

      const flow = new FlowProducer({ connection: {} }, factory);

      await expect(
        flow.add({
          name: 'root',
          queueName: 'test-queue',
          data: {},
          opts: { jobId: 'root' },
          children: [
            {
              name: 'child',
              queueName: 'test-queue',
              data: {},
              opts: { jobId: 'child' },
            },
          ],
        }),
      ).rejects.toThrow(
        'Missing key for parent job bull:test-queue:root. addJob',
      );

      await flow.close();
    });

    it('resolves when a child job returns ParentJobCannotBeReplaced (-7)', async () => {
      const factory = createMockBackendFactory(async entries => {
        expect(entries).toHaveLength(2);
        return [
          [null, entries[0].jobId],
          [null, ErrorCode.ParentJobCannotBeReplaced],
        ];
      });

      const flow = new FlowProducer({ connection: {} }, factory);

      const tree = await flow.add({
        name: 'root',
        queueName: 'test-queue',
        data: {},
        opts: { jobId: 'root' },
        children: [
          {
            name: 'child',
            queueName: 'test-queue',
            data: {},
            opts: { jobId: 'child' },
          },
        ],
      });

      expect(tree.job.id).toBe('root');
      await flow.close();
    });

    it('throws when the root job returns ParentJobCannotBeReplaced (-7)', async () => {
      const factory = createMockBackendFactory(async entries => {
        expect(entries).toHaveLength(1);
        return [[null, ErrorCode.ParentJobCannotBeReplaced]];
      });

      const flow = new FlowProducer({ connection: {} }, factory);

      await expect(
        flow.add({
          name: 'root',
          queueName: 'test-queue',
          data: {},
          opts: {
            jobId: 'root',
            parent: { id: 'ext-parent', queue: 'bull:test-queue' },
          },
        }),
      ).rejects.toThrow(
        'The parent job bull:test-queue:ext-parent cannot be replaced. addJob',
      );

      await flow.close();
    });

    it('throws when a nested grandchild returns an error', async () => {
      const grandchildErr = new Error('grandchild insert failed');
      const factory = createMockBackendFactory(async entries => {
        expect(entries).toHaveLength(3);
        return [
          [null, entries[0].jobId],
          [null, entries[1].jobId],
          [grandchildErr, null as unknown as string],
        ];
      });

      const flow = new FlowProducer({ connection: {} }, factory);

      await expect(
        flow.add({
          name: 'root',
          queueName: 'test-queue',
          data: {},
          opts: { jobId: 'root' },
          children: [
            {
              name: 'child',
              queueName: 'test-queue',
              data: {},
              opts: { jobId: 'child' },
              children: [
                {
                  name: 'grandchild',
                  queueName: 'test-queue',
                  data: {},
                  opts: { jobId: 'grandchild' },
                },
              ],
            },
          ],
        }),
      ).rejects.toThrow(grandchildErr.message);

      await flow.close();
    });
  });

  describe('addBulk', () => {
    it('maps returned job ids to the correct tree roots when earlier trees have children', async () => {
      const factory = createMockBackendFactory(async entries => {
        expect(entries).toHaveLength(3);
        return entries.map(entry =>
          entry.jobData.name === 'tree1-root'
            ? [null, 'tree1-root-dedup-id']
            : [null, entry.jobId],
        );
      });

      const flow = new FlowProducer({ connection: {} }, factory);
      const [tree0, tree1] = await flow.addBulk([
        {
          name: 'tree0-root',
          queueName: 'test-queue',
          data: {},
          opts: { jobId: 'tree0-root' },
          children: [
            {
              name: 'tree0-child',
              queueName: 'test-queue',
              data: {},
              opts: { jobId: 'tree0-child' },
            },
          ],
        },
        {
          name: 'tree1-root',
          queueName: 'test-queue',
          data: {},
          opts: { deduplication: { id: 'root1-dedup' } },
        },
      ]);

      expect(tree0.job.id).toBe('tree0-root');
      expect(tree0.children?.[0].job.id).toBe('tree0-child');
      expect(tree1.job.id).toBe('tree1-root-dedup-id');

      await flow.close();
    });

    it('preserves id mapping for successful trees when another tree fails', async () => {
      const factory = createMockBackendFactory(async entries => {
        expect(entries).toHaveLength(3);
        return entries.map(entry => {
          if (entry.jobData.name === 'tree0-root') {
            return [null, 'tree0-dedup-id'];
          }
          if (entry.jobData.name === 'tree1-invalid') {
            return [null, ErrorCode.ParentJobNotExist];
          }
          return [null, entry.jobId];
        });
      });

      const flow = new FlowProducer({ connection: {} }, factory);
      const [tree0, tree1] = await flow.addBulk([
        {
          name: 'tree0-root',
          queueName: 'test-queue',
          data: {},
          opts: { jobId: 'tree0-root' },
          children: [
            {
              name: 'tree0-child',
              queueName: 'test-queue',
              data: {},
              opts: { jobId: 'tree0-child' },
            },
          ],
        },
        {
          name: 'tree1-invalid',
          queueName: 'test-queue',
          data: {},
          opts: {
            jobId: 'tree1-invalid-id',
            parent: { id: 'missing', queue: 'bull:test-queue' },
          },
        },
      ]);

      expect(tree0.job.id).toBe('tree0-dedup-id');
      expect(tree1.job.id).toBe('tree1-invalid-id');

      await flow.close();
    });
  });
});
