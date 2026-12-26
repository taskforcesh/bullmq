'use strict';

/**
 * Node.js producer used by the Java cross-runtime parity tests.
 *
 * Environment:
 *   REDIS_HOST  Redis host (default: localhost)
 *   REDIS_PORT  Redis port (default: 6379)
 *   REDIS_PASSWORD optional Redis password
 *   QUEUE_NAME  BullMQ queue name
 *   PREFIX      BullMQ key prefix (default: bull)
 *   COUNT       number of jobs to add (default: 4)
 *   JOB_NAME    job name (default: node-produced)
 *
 * Writes a single JSON array with the created job ids to stdout.
 */

const { Queue } = require('bullmq');

function connectionOptions() {
  const connection = {
    host: process.env.REDIS_HOST || 'localhost',
    port: parseInt(process.env.REDIS_PORT || '6379', 10),
  };
  if (process.env.REDIS_PASSWORD) {
    connection.password = process.env.REDIS_PASSWORD;
  }
  return connection;
}

async function main() {
  const queueName = process.env.QUEUE_NAME || 'bullmq-cross-runtime-node-producer';
  const prefix = process.env.PREFIX || 'bull';
  const count = parseInt(process.env.COUNT || '4', 10);
  const jobName = process.env.JOB_NAME || 'node-produced';

  const queue = new Queue(queueName, {
    connection: connectionOptions(),
    prefix,
  });

  const jobIds = [];
  try {
    for (let i = 0; i < count; i++) {
      const job = await queue.add(
        jobName,
        { source: 'node', index: i },
        {
          attempts: 3,
          backoff: { type: 'fixed', delay: 50 },
          priority: 10 + i,
        },
      );
      jobIds.push(job.id);
    }
  } finally {
    await queue.close();
  }

  process.stdout.write(JSON.stringify(jobIds) + '\n');
}

main().catch((err) => {
  console.error(err && err.stack ? err.stack : String(err));
  process.exit(1);
});
