---
description: Important considerations when using Redis™ Cluster mode.
---

# Redis Cluster

Bull internals require atomic operations that span different keys. This behavior breaks Redis's rules for cluster configurations. However, it is still possible to use a cluster environment by using the proper bull prefix option as a cluster "hash tag". Hash tags are used to guarantee that certain keys are placed in the same hash slot, read more about hash tags in the [redis cluster tutorial](https://redis.io/topics/cluster-tutorial). A hash tag is defined with brackets. I.e. a key that has a substring inside brackets will use that substring to determine in which hash slot the key will be placed.

In summary, to make bull compatible with Redis cluster, use a queue prefix inside brackets. For example:

You can use two approaches in order to make the Queues compatible with Cluster. Either define a queue prefix:

```typescript
const queue = new Queue('cluster', {
  prefix: '{myprefix}',
});
```

or wrap the queue name itself:

```typescript
const queue = new Queue('{cluster}');
```

Note that if you use several independent queues in the same cluster, you should use different hash tags so that the queues are evenly placed in the cluster nodes, potentially increasing performance and memory usage.

## Flows

[Flows](../guide/flows/) are an exception to the advice above. A flow is added atomically, so the queues of the parent and all its children must be in the same hash slot. If they use different hash tags, adding the flow fails with an error saying that all the keys should belong to the same slot.

The simplest way is to set one prefix on the `FlowProducer`, and use the same prefix in the workers:

```typescript
const prefix = '{myflow}';

const flowProducer = new FlowProducer({ connection, prefix });

await flowProducer.add({
  name: 'parent-job',
  queueName: 'parent',
  children: [{ name: 'child-job', queueName: 'child' }],
});

const childWorker = new Worker('child', async job => {}, {
  connection,
  prefix,
});
const parentWorker = new Worker('parent', async job => {}, {
  connection,
  prefix,
});
```

If you wrap the queue names instead, use the same hash tag in all of them:

```typescript
await flowProducer.add({
  name: 'parent-job',
  queueName: '{myflow}-parent',
  children: [{ name: 'child-job', queueName: '{myflow}-child' }],
});
```
