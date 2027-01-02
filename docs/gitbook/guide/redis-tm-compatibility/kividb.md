# KiviDB

[KiviDB](https://github.com/kividbio/kividb) is an open source (AGPL-3.0), multi-threaded server that speaks the Redis™ protocol. BullMQ runs on it without code changes.

BullMQ needs Lua scripts, so use a KiviDB build that includes Lua: the Docker tags that end in `-lua` or `-full`. KiviDB listens on port 6380 by default:

```bash
docker run -p 6379:6380 kividb/kividb:v1.3.1-full
```

Then connect as usual:

```typescript
import { Queue } from 'bullmq';

const queue = new Queue('myqueue', {
  connection: { host: 'localhost', port: 6379 },
});
```

If you have several busy queues, put their names in curly braces, for example `{myqueue}` instead of `myqueue`. KiviDB can then run the scripts of different queues at the same time on different CPU cores. The scripts of one queue still run one after another.

{% hint style="info" %}
To BullMQ, `myqueue` and `{myqueue}` are two different queues. If you rename an existing queue, let the old one empty before you stop its workers.
{% endhint %}

For the thread and persistence settings, please consult the [KiviDB guide for BullMQ](https://kividb.io/docs/integrations/bullmq).
