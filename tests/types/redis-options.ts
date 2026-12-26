import type {
  ClusterOptions as IORedisClusterOptions,
  RedisOptions as IORedisOptions,
} from 'ioredis';
import { ConnectionOptions, Queue } from '../../dist/type-tests';

// ioredis options can be shared with BullMQ, including `retryStrategy: null`,
// which ioredis accepts to disable reconnection.
declare const ioredisOptions: IORedisOptions;
declare const ioredisClusterOptions: IORedisClusterOptions;
const connection: ConnectionOptions = { ...ioredisOptions };
const clusterConnection: ConnectionOptions = { ...ioredisClusterOptions };
new Queue('tasks', { connection });
new Queue('tasks', { connection: clusterConnection });
new Queue('tasks', { connection: { retryStrategy: null } });
new Queue('tasks', { connection: { retryStrategy: () => 1000 } });
