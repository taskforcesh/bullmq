'use strict';

/**
 * Node.js worker used by the Java cross-runtime parity tests.
 *
 * Environment:
 *   REDIS_HOST   Redis host (default: localhost)
 *   REDIS_PORT   Redis port (default: 6379)
 *   REDIS_PASSWORD optional Redis password
 *   QUEUE_NAME   BullMQ queue name
 *   PREFIX       BullMQ key prefix (default: bull)
 *   COUNT        number of jobs to process before exiting (default: 1)
 *   JOB_NAME     optional expected job name (mismatch fails the job)
 *   TOKEN        optional token embedded in the return value (default: node)
 *   DONE_KEY     optional Redis key set to the processed count on completion
 *   TIMEOUT_MS   overall timeout (default: 30000)
 *
 * The processor returns `node-ok:<token>:<job.name>:<job.id>`.
 * Prints a single JSON summary line to stdout and exits 0 when done.
 */

const { Worker } = require('bullmq');
const { Redis } = require('ioredis');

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

function writeAndExit(payload, code) {
  process.stdout.write(JSON.stringify(payload) + '\n', () => process.exit(code));
}

async function main() {
  const queueName = process.env.QUEUE_NAME || 'bullmq-cross-runtime-node-worker';
  const prefix = process.env.PREFIX || 'bull';
  const count = parseInt(process.env.COUNT || '1', 10);
  const expectedName = process.env.JOB_NAME || null;
  const token = process.env.TOKEN || 'node';
  const doneKey = process.env.DONE_KEY || null;
  const timeoutMs = parseInt(process.env.TIMEOUT_MS || '30000', 10);

  const results = [];
  let finishing = false;

  const worker = new Worker(
    queueName,
    async (job) => {
      if (expectedName && job.name !== expectedName) {
        throw new Error(`Unexpected job name: ${job.name}`);
      }
      return `node-ok:${token}:${job.name}:${job.id}`;
    },
    {
      connection: connectionOptions(),
      prefix,
      concurrency: 1,
    },
  );

  const bailTimer = setTimeout(() => {
    console.error(`node worker timed out after ${timeoutMs}ms`);
    writeAndExit(
      {
        status: 'timeout',
        processed: results.length,
        results,
      },
      2,
    );
  }, timeoutMs);
  bailTimer.unref();

  worker.on('error', (err) => {
    console.error(err && err.stack ? err.stack : String(err));
    clearTimeout(bailTimer);
    writeAndExit({ status: 'error', error: String(err), processed: results.length, results }, 1);
  });

  worker.on('failed', (job, err) => {
    console.error(
      `job ${job ? job.id : '<unknown>'} failed: ${err && err.message ? err.message : err}`,
    );
  });

  worker.on('completed', async (job, result) => {
    results.push({
      id: String(job.id),
      name: job.name,
      returnValue: result,
    });

    if (results.length < count || finishing) {
      return;
    }
    finishing = true;
    clearTimeout(bailTimer);
    try {
      await worker.close();
      if (doneKey) {
        const redis = new Redis(connectionOptions());
        try {
          await redis.set(doneKey, String(results.length));
        } finally {
          await redis.quit();
        }
      }
      writeAndExit(
        {
          status: 'done',
          processed: results.length,
          results,
        },
        0,
      );
    } catch (err) {
      console.error(err && err.stack ? err.stack : String(err));
      writeAndExit(
        {
          status: 'error',
          error: String(err),
          processed: results.length,
          results,
        },
        1,
      );
    }
  });
}

main().catch((err) => {
  console.error(err && err.stack ? err.stack : String(err));
  process.exit(1);
});
