# Job Ids

All jobs in BullMQ need to have a unique job id. This id is used to construct a key to store the data in Redis, and as a pointer to the job as it is moved between the different states it can be in during its lifetime.

By default, job ids are generated automatically as an increasing counter, however it is also possible to specify a _custom id_.

{% hint style="info" %}
The uniqueness requirement is scoped by queue, i.e. you can have the same job id in different queues without any issues. The counter for automatically generated ids is also scoped by queue.
{% endhint %}

The main reason to be able to specify a custom id is in cases when you want to avoid duplicated jobs. Since ids must be unique, if you add a job with an existing id then that job will just be ignored and not added to the queue at all.

{% hint style="danger" %}
Jobs that are removed from the queue (either manually, or when using settings such as `removeOnComplete`/`removeOnFailed`) will **not** be considered as duplicates, meaning that you can add the same job id many times over as long as the previous job has already been removed from the queue.
{% endhint %}

{% hint style="warning" %}
Jobs that are still kept do count as duplicates, and that includes failed jobs. With the default `removeOnFail: false`, a job that failed keeps its id, so adding a job with the same id again is ignored and the work does not run again. To run it again, call `retry()` on the existing job (see [Retrying failing jobs](retrying-job.md)), or remove it before adding it.
{% endhint %}

In order to specify a custom job id, use the `jobId` option when adding jobs to the queue:

{% tabs %}
{% tab title="TypeScript" %}

```typescript
await myQueue.add(
  'wall',
  { color: 'pink' },
  {
    jobId: customJobId,
  },
);
```

{% endtab %}

{% tab title="Python" %}

```python
await queue.add(
    'wall',
    {'color': 'pink'},
    {
        'jobId': custom_job_id,
    },
)
```

{% endtab %}

{% tab title="Elixir" %}

```elixir
BullMQ.Queue.add("Paint", "wall", %{color: "pink"},
  connection: :my_redis,
  job_id: custom_job_id
)
```

{% endtab %}

{% tab title=".NET" %}

```csharp
await queue.AddAsync("wall", new { color = "pink" }, new JobsOptions
{
    JobId = customJobId,
});
```

{% endtab %}

{% tab title="Rust" %}

```rust
queue
    .add("wall", serde_json::json!({ "color": "pink" }))
    .job_id(custom_job_id)
    .await?;
```

{% endtab %}

{% tab title="Go" %}

```go
_, err := queue.Add(ctx, "wall", map[string]string{"color": "pink"}, &bullmq.JobOptions{
	JobID: customJobID,
})
if err != nil {
	log.Fatal(err)
}
```

{% endtab %}

{% tab title="PHP" %}

```php
$queue->add('wall', ['color' => 'pink'], [
    'jobId' => $customJobId,
]);
```

{% endtab %}
{% endtabs %}

{% hint style="danger" %}
Custom job ids must not contain the **:** separator as it will be translated in 2 different values, since we are also following Redis naming convention. So if you need to add a separator, use a different value, for example **-**, **\_**.
{% endhint %}

{% hint style="danger" %}
Custom job ids must not be strings that consist only of digits (for example `"123"`), as these collide with the format used for automatically generated ids. An `Error: Custom Id cannot be integers` will be thrown when adding such a job. If you need to use a numeric business identifier, add a non-digit prefix such as `"job-123"` or `"#123"`.

Custom job ids must also not match the name of one of the keys that a queue uses internally, such as `wait`, `active` or `completed`. An `Error: Custom Id cannot be a reserved name` will be thrown when adding such a job. If your ids come from user input, add a fixed prefix such as `"user-"` to them.
{% endhint %}

## Read more:

- 💡 [Duplicated Event Reference](https://docs.bullmq.io/api/interfaces/v6.QueueEventsListener.html#duplicated)
