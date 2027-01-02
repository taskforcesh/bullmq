'use strict';

/**
 * Node.js event generator used by the Java cross-runtime QueueEvents parity test.
 *
 * Adds:
 *   - COUNT normal jobs (default: 2) -> added + waiting + active + completed
 *   - one delayed job (delay DELAY_MS, default: 300) -> added + delayed + waiting + active + completed
 *   - one failing job with attempts 1 -> added + waiting + active + failed
 *
 * Then runs a bullmq Worker until all jobs reach a finished state.
 *
 * Environment:
 *   REDIS_HOST        Redis host (default: localhost)
 *   REDIS_PORT        Redis port (default: 6379)
 *   REDIS_PASSWORD    optional Redis password
 *   QUEUE_NAME        BullMQ queue name
 *   PREFIX            BullMQ key prefix (default: bull)
 *   COUNT             number of normal jobs (default: 2)
 *   DELAY_MS          delay for the delayed job (default: 300)
 *   JOB_NAME          normal job name (default: node-event-job)
 *   DELAYED_JOB_NAME  delayed job name (default: node-delayed-job)
 *   FAIL_JOB_NAME     failing job name (default: node-fail-job)
 *   TIMEOUT_MS        overall timeout (default: 30000)
 *
 * Prints a single JSON summary line to stdout and exits 0 when done.
 */

const { Queue, Worker } = require('bullmq');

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

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function main() {
  const queueName = process.env.QUEUE_NAME || 'bullmq-cross-runtime-events';
  const prefix = process.env.PREFIX || 'bull';
  const count = parseInt(process.env.COUNT || '2', 10);
  const delayMs = parseInt(process.env.DELAY_MS || '300', 10);
  const jobName = process.env.JOB_NAME || 'node-event-job';
  const delayedJobName = process.env.DELAYED_JOB_NAME || 'node-delayed-job';
  const failJobName = process.env.FAIL_JOB_NAME || 'node-fail-job';
  const timeoutMs = parseInt(process.env.TIMEOUT_MS || '30000', 10);

  const queue = new Queue(queueName, {
    connection: connectionOptions(),
    prefix,
  });

  const normalIds = [];
  let delayedId;
  let failedId;
  let worker;
  try {
    for (let i = 0; i < count; i++) {
      const job = await queue.add(jobName, { source: 'node', index: i });
      normalIds.push(job.id);
    }
    const delayedJob = await queue.add(
      delayedJobName,
      { source: 'node', delayed: true },
      { delay: delayMs },
    );
    delayedId = delayedJob.id;

    const failedJob = await queue.add(failJobName, { source: 'node', fail: true }, { attempts: 1 });
    failedId = failedJob.id;

    worker = new Worker(
      queueName,
      async (job) => {
        if (job.name === failJobName) {
          throw new Error('node-event-failure');
        }
        return `node-ok:${job.id}`;
      },
      {
        connection: connectionOptions(),
        prefix,
        concurrency: 2,
      },
    );

    const expectedCompleted = count + 1;
    const deadline = Date.now() + timeoutMs;
    let completedCount = 0;
    let failedCount = 0;
    while (Date.now() < deadline) {
      const counts = await queue.getJobCounts('completed', 'failed');
      completedCount = counts.completed || 0;
      failedCount = counts.failed || 0;
      if (completedCount >= expectedCompleted && failedCount >= 1) {
        break;
      }
      await sleep(100);
    }
    if (completedCount < expectedCompleted || failedCount < 1) {
      throw new Error(
        `Timed out waiting for jobs: completed=${completedCount}/${expectedCompleted}, failed=${failedCount}/1`,
      );
    }

    await worker.close();
    worker = null;
    await queue.close();

    writeAndExit(
      {
        status: 'done',
        normalIds,
        delayedId,
        failedId,
        jobIds: [...normalIds, delayedId, failedId],
        completed: completedCount,
        failed: failedCount,
      },
      0,
    );
  } catch (err) {
    console.error(err && err.stack ? err.stack : String(err));
    try {
      if (worker) await worker.close();
    } catch (_) {
      // ignore cleanup errors
    }
    try {
      await queue.close();
    } catch (_) {
      // ignore cleanup errors
    }
    writeAndExit(
      {
        status: 'error',
        error: String(err),
        normalIds,
        delayedId,
        failedId,
      },
      1,
    );
  }
}

main().catch((err) => {
  console.error(err && err.stack ? err.stack : String(err));
  process.exit(1);
});
