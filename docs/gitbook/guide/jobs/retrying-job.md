# Retrying Jobs

BullMQ provides a `retry` method that allows you to programmatically retry jobs that have already completed or failed. This is different from the automatic retry mechanism (configured via the `attempts` option) - the `retry` method lets you manually move a job back to the waiting queue at any time.

## When to use Job.retry()

The `retry` method is useful in scenarios such as:

- **Manual intervention**: When a job failed due to a temporary external issue that has been resolved
- **Re-processing completed jobs**: When you need to run a completed job again with the same data
- **Workflow recovery**: When recovering from system failures or bugs that caused jobs to fail incorrectly

{% hint style="info" %}
Only jobs in the `completed` or `failed` state can be retried. Active, waiting, or delayed jobs cannot be retried.
{% endhint %}

## Basic Usage

Choose one call based on the job's current state. A successful retry moves the job out of its finished state, so calling both variants in sequence can fail. A worker may change the state between the lookup and the retry, so handle retry errors too. If the job has already been removed, there is nothing to retry.

{% tabs %}
{% tab title="TypeScript" %}

```typescript
import { Queue, Job } from 'bullmq';

const queue = new Queue('my-queue');

try {
  const job = await Job.fromId(queue, 'job-id');
  if (job) {
    const state = await job.getState();
    if (state === 'failed' || state === 'completed') {
      await job.retry(state);
    }
  }
} finally {
  await queue.close();
}
```

{% endtab %}

{% tab title="Python" %}

```python
from bullmq import Queue, Job

queue = Queue('my-queue')

try:
    job = await Job.fromId(queue, 'job-id')
    if job is not None:
        state = await job.getState()
        if state in ('failed', 'completed'):
            await job.retry(state)
finally:
    await queue.close()
```

{% endtab %}

{% tab title="Elixir" %}

```elixir
alias BullMQ.{Job, Queue}

# Get a failed job by ID
{:ok, job} = Queue.get_job("my-queue", "job-id", connection: :my_redis)

# Retry a failed job (default state is :failed)
{:ok, updated_job} = Job.retry(job)

# For a completed job, use this instead:
# {:ok, updated_job} = Job.retry(job, :completed)
```

{% endtab %}

{% tab title=".NET" %}

```csharp
using BullMQ;

await using var queue = new Queue("my-queue", new QueueOptions
{
    Connection = ConnectionOptions.FromString("localhost:6379"),
});

// Get a failed job by ID
var job = await queue.GetJobAsync("job-id");

// Retry a failed job (default state is "failed")
await job!.RetryAsync();

// For a completed job, use this instead:
// await job.RetryAsync("completed");
```

{% endtab %}

{% tab title="Rust" %}

```rust
use bullmq::Queue;

let queue = Queue::new("my-queue").await?;

// Get a failed job by ID
let mut job = queue.get_job("job-id").await?.unwrap();

// Retry a failed job (default state is "failed")
job.retry("failed", None).await?;

// For a completed job, use this instead:
// job.retry("completed", None).await?;
```

{% endtab %}

{% tab title="Go" %}

```go
package main

import (
	"context"
	"log"

	bullmq "github.com/taskforcesh/bullmq-go"
	"github.com/taskforcesh/bullmq-go/redisbackend"
)

func main() {
	ctx := context.Background()

	backend := redisbackend.New(redisbackend.Options{Addr: "localhost:6379"})
	queue, err := bullmq.NewQueue("my-queue", &bullmq.QueueOptions{Backend: backend})
	if err != nil {
		log.Fatal(err)
	}
	defer queue.Close()

	// Get a failed job by ID
	job, err := queue.Job(ctx, "job-id")
	if err != nil {
		log.Fatal(err)
	}
	if job == nil {
		log.Fatal("job not found")
	}

	// For a completed job, pass bullmq.StateCompleted instead.
	if err := job.Retry(ctx, bullmq.StateFailed, nil); err != nil {
		log.Fatal(err)
	}
}
```

{% endtab %}
{% endtabs %}

## Retry Options

The `retry` method accepts options to reset attempt counters. This is useful when you want the retried job to behave as if it's being processed for the first time.

### Reset Attempts Made

The `attemptsMade` counter tracks how many times a job has been processed. Resetting it allows the job to use its full retry allowance again.

{% tabs %}
{% tab title="TypeScript" %}

```typescript
// Retry and reset the attempts counter
await job.retry('failed', { resetAttemptsMade: true });
```

{% endtab %}

{% tab title="Python" %}

```python
# Retry and reset the attempts counter
await job.retry('failed', {"resetAttemptsMade": True})
```

{% endtab %}

{% tab title="Elixir" %}

```elixir
# Retry and reset the attempts counter
{:ok, updated_job} = Job.retry(job, :failed, reset_attempts_made: true)
```

{% endtab %}

{% tab title="Rust" %}

```rust
use bullmq::types::RetryOptions;

// Retry and reset the attempts counter
job.retry("failed", Some(RetryOptions {
    reset_attempts_made: true,
    ..Default::default()
})).await?;
```

{% endtab %}

{% tab title="Go" %}

```go
// Retry and reset the attempts counter
err := job.Retry(ctx, bullmq.StateFailed, &bullmq.RetryOptions{ResetAttemptsMade: true})
if err != nil {
	log.Fatal(err)
}
```

{% endtab %}
{% endtabs %}

### Reset Attempts Started

The `attemptsStarted` counter tracks how many times a job has been moved to the active state. This can be useful for tracking purposes.

{% tabs %}
{% tab title="TypeScript" %}

```typescript
// Retry and reset both counters
await job.retry('failed', {
  resetAttemptsMade: true,
  resetAttemptsStarted: true,
});
```

{% endtab %}

{% tab title="Python" %}

```python
# Retry and reset both counters
await job.retry('failed', {
    "resetAttemptsMade": True,
    "resetAttemptsStarted": True
})
```

{% endtab %}

{% tab title="Elixir" %}

```elixir
# Retry and reset both counters
{:ok, updated_job} = Job.retry(job, :failed,
  reset_attempts_made: true,
  reset_attempts_started: true
)
```

{% endtab %}

{% tab title="Rust" %}

```rust
use bullmq::types::RetryOptions;

// Retry and reset both counters
job.retry("failed", Some(RetryOptions {
    reset_attempts_made: true,
    reset_attempts_started: true,
})).await?;
```

{% endtab %}

{% tab title="Go" %}

```go
// Retry and reset both counters
err := job.Retry(ctx, bullmq.StateFailed, &bullmq.RetryOptions{
	ResetAttemptsMade:    true,
	ResetAttemptsStarted: true,
})
if err != nil {
	log.Fatal(err)
}
```

{% endtab %}
{% endtabs %}

## What happens when you retry

When a job is retried, the following occurs:

1. **Job is moved to waiting queue**: The job is removed from the completed/failed set and added back to the waiting queue
2. **Properties are cleared**: The following job properties are reset:
   - `failedReason` / `failed_reason` → `null` / `nil`
   - `finishedOn` / `finished_on` → `null` / `nil`
   - `processedOn` / `processed_on` → `null` / `nil`
   - `returnvalue` / `return_value` → `null` / `nil`
3. **Events are emitted**: A `waiting` event is emitted when the job is successfully moved
4. **Parent dependencies restored**: If the job is a child in a flow, its dependency relationship with the parent is restored

{% hint style="warning" %}
If you retry a job without resetting `attemptsMade`, and the job has already exhausted its retry attempts, it will fail immediately when processed again.
{% endhint %}

## Error Handling

The `retry` method can fail in the following cases:

| Error Code | Description                             |
| ---------- | --------------------------------------- |
| `-1`       | Job does not exist                      |
| `-3`       | Job was not found in the expected state |

{% tabs %}
{% tab title="TypeScript" %}

```typescript
try {
  await job.retry('failed');
} catch (error) {
  console.error('Failed to retry job:', error.message);
}
```

{% endtab %}

{% tab title="Python" %}

```python
try:
    await job.retry('failed')
except Exception as error:
    print(f'Failed to retry job: {error}')
```

{% endtab %}

{% tab title="Elixir" %}

```elixir
case Job.retry(job, :failed) do
  {:ok, updated_job} ->
    IO.puts("Job retried successfully")

  {:error, {:reprocess_failed, -1}} ->
    IO.puts("Job does not exist")

  {:error, {:reprocess_failed, -3}} ->
    IO.puts("Job was not in the expected state")

  {:error, reason} ->
    IO.puts("Failed to retry: #{inspect(reason)}")
end
```

{% endtab %}

{% tab title=".NET" %}

```csharp
try
{
    await job.RetryAsync("failed");
}
catch (Exception error)
{
    Console.Error.WriteLine($"Failed to retry job: {error.Message}");
}
```

{% endtab %}

{% tab title="Rust" %}

```rust
match job.retry("failed", None).await {
    Ok(()) => println!("Job retried successfully"),
    Err(err) => eprintln!("Failed to retry job: {err}"),
}
```

{% endtab %}

{% tab title="Go" %}

```go
err := job.Retry(ctx, bullmq.StateFailed, nil)
switch {
case err == nil:
	log.Println("Job retried successfully")
case errors.Is(err, bullmq.ErrJobNotFound):
	log.Println("Job does not exist")
case errors.Is(err, bullmq.ErrJobNotInState):
	log.Println("Job was not in the expected state")
default:
	log.Printf("Failed to retry job: %v", err)
}
```

{% endtab %}
{% endtabs %}

## Read More

- 💡 [Retry API Reference](https://docs.bullmq.io/api/classes/v6.Job.html#retry)
- 💡 [Retrying Failing Jobs](../retrying-failing-jobs.md) - Automatic retry configuration with backoff strategies
- 💡 [Stop Retrying Jobs](../../patterns/stop-retrying-jobs.md) - How to prevent further retries
