# Getters

#### Job Counts

It is often necessary to know how many jobs are in any group:

```typescript
import { QueuePro } from '@taskforcesh/bullmq-pro';

const queue = new QueuePro('myQueue', { connection });
const groupId = 'my group';
const count = await queue.getGroupsJobsCount(1000); // 1000 groups in each iteration
```

{% hint style="info" %}
This count includes both prioritized and non-prioritized jobs across groups.
{% endhint %}

To count active jobs in a specific group:

```typescript
const activeCount = await queue.getGroupActiveCount(groupId);
```

#### Estimating work for autoscaling

Suppose a group has 100 jobs waiting and all three of its concurrency slots
are in use. Adding workers won't start any more jobs from that group. Another
group with two jobs waiting and one active could start both jobs under the
same limit.

For a known group, estimate how many more jobs can start by checking its
status and capping its backlog at the number of free slots:

```typescript
import { GroupStatus, QueuePro } from '@taskforcesh/bullmq-pro';

async function estimateGroupStarts(
  queue: QueuePro,
  groupId: string,
  concurrency: number,
): Promise<number> {
  const status = await queue.getGroupStatus(groupId);
  if (status !== GroupStatus.Waiting) {
    return 0;
  }

  const [queued, active] = await Promise.all([
    queue.getGroupJobsCount(groupId),
    queue.getGroupActiveCount(groupId),
  ]);
  if (!Number.isFinite(active)) {
    throw new Error('Group concurrency is required to count active jobs');
  }
  const freeSlots = Math.max(0, concurrency - active);
  return Math.min(queued, freeSlots);
}
```

Configure [group concurrency](concurrency.md) on every worker so active
counts are tracked. Pass the group's [local limit](local-group-concurrency.md)
if set, otherwise use the workers' shared default. The worker default isn't
stored in Redis.

Sum the estimates for the groups you monitor. These reads are separate, so
the counts can change between calls. Queue pauses, global concurrency and
rate limits can further reduce how many jobs start. Keep tracking active
jobs separately when deciding whether to scale down.

#### Get Jobs

It is also possible to retrieve the jobs with pagination style semantics in a given group. For example:

```typescript
const jobs = await queue.getGroupJobs(groupId, 0, 100);
```

## Read more:

* 💡 [Get Groups Jobs Count API Reference](https://api.bullmq.pro/classes/v7.QueuePro.html#getgroupsjobscount)
* 💡 [Get Group Active Count API Reference](https://api.bullmq.pro/classes/v7.QueuePro.html#getgroupactivecount)
* 💡 [Get Group Jobs API Reference](https://api.bullmq.pro/classes/v7.QueuePro.html#getgroupjobs)
