---
description: >-
  How to retry failed jobs in BullMQ with the attempts option and fixed,
  exponential or custom backoff strategies.
---

# Retrying failing jobs

To retry a job automatically when it fails, add it with the `attempts` option set to the maximum number of attempts, and optionally a `backoff` strategy (fixed, exponential or custom) that sets the delay between them:

```typescript
await queue.add('send-email', data, {
  attempts: 3,
  backoff: { type: 'exponential', delay: 1000 },
});
```

Without `attempts`, a failed job is not retried, and without `backoff` it is retried as soon as it fails. The rest of this page explains when a job is considered failed and each backoff strategy in detail.

As your queues process jobs, it is inevitable that over time some of these jobs will fail. In BullMQ, a job is considered failed in the following scenarios:

- The processor function defined in your [`Worker`](https://docs.bullmq.io/guide/workers) has thrown an exception.
- The job has become [_stalled_](https://docs.bullmq.io/guide/jobs/stalled) and it has consumed the "max stalled count" setting.

{% hint style="danger" %}
The exceptions thrown in a processor must be an [`Error`](https://nodejs.org/api/errors.html#class-error) object for BullMQ to work correctly.

In general, as a best practice, it is better to always throw `Error` objects. There is even an [ESLint rule](https://eslint.org/docs/latest/rules/no-throw-literal) if you want to enforce it.
{% endhint %}

## Retrying failing jobs

When a processor throws an exception, the worker will catch it and move the job to the failed set. Depending on your [Queue settings](https://docs.bullmq.io/guide/queues/auto-removal-of-jobs), the job may stay in the failed set forever, or it could be automatically removed.

Often it is desirable to automatically retry failed jobs so that we do not give up until a certain amount of retries have failed. In order to activate automatic job retries you should use the [`attempts`](https://docs.bullmq.io/api/interfaces/v6.BaseJobOptions.html#attempts) setting with a value larger than 1 (see the examples below).

BullMQ supports retries of failed jobs using back-off functions. It is possible to use the **built-in** backoff functions or provide **custom** ones. If you do not specify a back-off function, the jobs will be retried without delay as soon as they fail.

{% hint style="info" %}
Retried jobs will respect their priority when they are moved back to waiting state.
{% endhint %}

### Built-in backoff strategies

The current built-in backoff functions are **fixed** and **exponential**.

#### Fixed

With a fixed backoff, it will retry after `delay` milliseconds, so with a delay of 3000 milliseconds, it will retry _every_ attempt 3000 milliseconds after the previous attempt.

```typescript
import { Queue } from 'bullmq';

const queue = new Queue('foo', {
  connection: { host: 'localhost', port: 6379 },
});

await queue.add(
  'test-retry',
  { foo: 'bar' },
  {
    attempts: 3,
    backoff: {
      type: 'fixed',
      delay: 1000,
    },
  },
);
```

Use [jitter](https://aws.amazon.com/blogs/architecture/exponential-backoff-and-jitter/) to randomly reduce the delay by up to the configured fraction. For example, a delay of 1000 milliseconds with `jitter: 0.5` produces a delay from 500 to 999 milliseconds.

```typescript
import { Queue } from 'bullmq';

const queue = new Queue('foo', {
  connection: { host: 'localhost', port: 6379 },
});

await queue.add(
  'test-retry',
  { foo: 'bar' },
  {
    attempts: 8,
    backoff: {
      type: 'fixed',
      delay: 1000,
      jitter: 0.5,
    },
  },
);
```

#### Exponential

With exponential backoff, the delay before each retry is `2 ** (attemptsMade - 1) * delay` milliseconds, rounded to the nearest millisecond. Here, `attemptsMade` includes the attempt that just failed.

With `attempts: 3` and a base delay of 1 second, BullMQ waits 1 second after the first failure and 2 seconds after the second. It does not retry after the third failure:

```typescript
import { Queue } from 'bullmq';

const queue = new Queue('foo', {
  connection: { host: 'localhost', port: 6379 },
});

await queue.add(
  'test-retry',
  { foo: 'bar' },
  {
    attempts: 3,
    backoff: {
      type: 'exponential',
      delay: 1000,
    },
  },
);
```

Jitter reduces the calculated exponential delay by up to the configured fraction. With a base delay of 3000 milliseconds and `jitter: 0.5`, a retry after the seventh failure is delayed from 96,000 to 191,999 milliseconds.

```typescript
import { Queue } from 'bullmq';

const queue = new Queue('foo', {
  connection: { host: 'localhost', port: 6379 },
});

await queue.add(
  'test-retry',
  { foo: 'bar' },
  {
    attempts: 8,
    backoff: {
      type: 'exponential',
      delay: 3000,
      jitter: 0.5,
    },
  },
);
```

You can also define the back-off strategy in the queue's `defaultJobOptions`, and it will apply to all jobs added to the queue unless overridden when adding the job. For example:

```typescript
import { Queue } from 'bullmq';

const queue = new Queue('foo', {
  connection: { host: 'localhost', port: 6379 },
  defaultJobOptions: {
    attempts: 3,
    backoff: {
      type: 'exponential',
      delay: 1000,
    },
  },
});

await queue.add('test-retry', { foo: 'bar' });
```

{% hint style="info" %}
Jitter percentage option value must be between 0 and 1. 0 percentage means no randomness is applied (default behavior), while 1 means that random delays will be generated between 0 and max generated value by any of our built-in strategies.
{% endhint %}

### Custom back-off strategies

If you want to define your custom backoff function, you need to define it in the worker settings:

```typescript
import { Worker } from 'bullmq';

const worker = new Worker('foo', async job => doSomeProcessing(), {
  settings: {
    backoffStrategy: (attemptsMade: number) => {
      return attemptsMade * 1000;
    },
  },
});
```

{% hint style="info" %}
If your backoffStrategy returns 0, jobs will be moved at the end of our waiting list (priority 0) or moved back to prioritized state (priority > 0).

If your backoffStrategy returns -1, jobs won't be retried, instead they will be moved to failed state.
{% endhint %}

You can then use your custom strategy when adding jobs:

```typescript
import { Queue } from 'bullmq';

const queue = new Queue('foo', {
  connection: { host: 'localhost', port: 6379 },
});

await queue.add(
  'test-retry',
  { foo: 'bar' },
  {
    attempts: 3,
    backoff: {
      type: 'custom',
    },
  },
);
```

If you want to define multiple custom backoff types you need to define them like in the following example:

```typescript
import { Worker } from 'bullmq';

const worker = new Worker('foo', async job => doSomeProcessing(), {
  settings: {
    backoffStrategy: (
      attemptsMade: number,
      type: string,
      err: Error,
      job: Job,
    ) => {
      switch (type) {
        case 'custom1': {
          return attemptsMade * 1000;
        }
        case 'custom2': {
          return attemptsMade * 2000;
        }
        default: {
          throw new Error('invalid type');
        }
      }
    },
  },
});
```

## Read more:

- 💡 [Stop Retrying Jobs](../patterns/stop-retrying-jobs.md)
