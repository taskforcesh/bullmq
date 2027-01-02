namespace BullMQ;

/// <summary>
/// Database-agnostic contract describing every high-level operation the
/// <see cref="Queue"/>, <see cref="Worker"/> and <see cref="Job"/> classes need
/// in order to function.
///
/// This mirrors the reference cross-backend contract (see the Node.js
/// <c>IQueueBackend</c> and the Python <c>Backend</c> ABC). The goal is to
/// express the queue semantics ("move job to active", "extend lock", "promote
/// job", ...) independently of the underlying datastore, so both the Redis and
/// PostgreSQL adapters fulfil the same operations without any change to the
/// high-level classes.
/// </summary>
public interface IQueueBackend : IAsyncDisposable
{
    // ============================================================
    // Connection lifecycle
    // ============================================================

    /// <summary>Resolves once the backend's connection(s) are ready.</summary>
    Task WaitUntilReadyAsync();

    /// <summary>Closes the backend and its owned connection(s).</summary>
    Task CloseAsync(bool force = false);

    /// <summary>Forcibly disconnects the backend's underlying connection(s).</summary>
    Task DisconnectAsync();

    /// <summary>Truthy once <see cref="CloseAsync"/> has begun.</summary>
    bool Closing { get; }

    /// <summary>Sets a human-readable name on the underlying connection.</summary>
    Task SetNameAsync(string name);

    /// <summary>
    /// Returns a sibling backend bound to a different queue that shares this
    /// backend's underlying connection(s). Used by flows spanning queues.
    /// </summary>
    IQueueBackend ForQueue(string queueName, string? prefix = null);

    /// <summary>Smallest meaningful blocking timeout (seconds) for the blocking primitive.</summary>
    double MinimumBlockTimeout { get; }

    /// <summary>Datastore capability flags used to bound the worker's blocking wait.</summary>
    BackendCapabilities Capabilities { get; }

    // ============================================================
    // Identity & keys
    // ============================================================

    /// <summary>The queue's fully-qualified name (cross-backend logical identifier).</summary>
    string QualifiedName { get; }

    /// <summary>The map of named sub-keys/identifiers for the queue (empty for Postgres).</summary>
    IReadOnlyDictionary<string, string> Keys { get; }

    /// <summary>Builds a namespaced sub-key/identifier of the given type.</summary>
    string ToKey(string type);

    /// <summary>Builds the connection client name (for discovery / observability).</summary>
    string ClientName(string? suffix = null);

    // ============================================================
    // Adding jobs
    // ============================================================

    /// <summary>
    /// Adds a single job, routing it to the correct initial state. Returns the
    /// job id (the existing job's id when deduplicated) and the add status.
    /// </summary>
    Task<AddJobResult> AddJobAsync(Job job);

    /// <summary>
    /// Adds many independent jobs in a single efficient operation. Sets each
    /// job's <see cref="Job.Id"/> and <see cref="Job.AddStatus"/> and returns
    /// the results, in order.
    /// </summary>
    Task<IReadOnlyList<AddJobResult>> AddJobsAsync(IReadOnlyList<Job> jobs);

    /// <summary>
    /// Atomically inserts a flow (tree) of jobs that may span multiple queues.
    /// Entries are ordered roots-first; a parent entry is inserted before its
    /// children (which reference it). Sets each job's <see cref="Job.Id"/> and
    /// <see cref="Job.AddStatus"/> and returns the results, in order.
    /// </summary>
    Task<IReadOnlyList<AddJobResult>> AddFlowAsync(IReadOnlyList<FlowJobEntry> entries);

    // ============================================================
    // State transitions
    // ============================================================

    /// <summary>Moves the next eligible job to active, returning its data (or delay signals).</summary>
    Task<NextJobData> MoveToActiveAsync(string token, string? name = null);

    /// <summary>Moves an active job to completed and optionally fetches the next job.</summary>
    Task<MoveToFinishedResult> MoveToCompletedAsync(
        Job job, string returnValueJson, object? removeOnComplete, string token, bool fetchNext);

    /// <summary>
    /// Moves an active job to failed and optionally fetches the next job.
    /// <paramref name="stackTraceJson"/> (a JSON array) is persisted when provided.
    /// </summary>
    Task<MoveToFinishedResult> MoveToFailedAsync(
        Job job, string failedReason, object? removeOnFail, string token, bool fetchNext,
        string? stackTraceJson = null);

    /// <summary>
    /// Moves a job to the delayed state, scheduling it after <paramref name="delay"/> ms.
    /// Set <paramref name="skipAttempt"/> to true for manual-delay control flow
    /// where delaying must not consume an attempt. When retrying a failed job,
    /// <paramref name="failedReason"/> and <paramref name="stackTraceJson"/> (a
    /// JSON array) are persisted on the job in the same atomic step.
    /// </summary>
    Task<NextJobData?> MoveToDelayedAsync(
        string jobId,
        long timestamp,
        long delay,
        string token = "0",
        bool fetchNext = false,
        bool skipAttempt = false,
        string? failedReason = null,
        string? stackTraceJson = null);

    /// <summary>
    /// Moves an active job back to wait (e.g. after a manual rate limit),
    /// without consuming an attempt. Returns the remaining rate-limit ttl in ms
    /// (0 when the queue is not rate limited).
    /// </summary>
    Task<long> MoveJobFromActiveToWaitAsync(string jobId, string token = "0");

    /// <summary>Moves a parent job to the waiting-children state. Returns true if moved.</summary>
    Task<bool> MoveToWaitingChildrenAsync(string jobId, string token, string? childKey = null);

    /// <summary>
    /// Retries a failed/active job immediately by pushing it back to wait,
    /// persisting <paramref name="failedReason"/> and <paramref name="stackTraceJson"/>
    /// (a JSON array) when provided.
    /// </summary>
    Task RetryJobAsync(
        string jobId, bool lifo, string token = "0", string? failedReason = null, string? stackTraceJson = null);

    /// <summary>Reprocesses a finished (failed/completed) job, moving it back to wait.</summary>
    Task ReprocessJobAsync(Job job, string state, bool resetAttemptsMade = false, bool resetAttemptsStarted = false);

    /// <summary>Promotes a single delayed job so it can be processed as soon as possible.</summary>
    Task PromoteAsync(string jobId);

    /// <summary>Recovers stalled jobs (active jobs whose lock expired) back to wait.</summary>
    Task<IReadOnlyList<string>> MoveStalledJobsToWaitAsync(int maxStalledCount, int stalledInterval);

    // ============================================================
    // Bulk admin transitions
    // ============================================================

    /// <summary>Moves up to <paramref name="count"/> finished jobs of the given state back to wait.</summary>
    Task<long> RetryJobsAsync(string state, int count, long timestamp);

    /// <summary>Promotes up to <paramref name="count"/> delayed jobs back to wait.</summary>
    Task<long> PromoteJobsAsync(int count);

    /// <summary>Pauses or resumes the whole queue.</summary>
    Task PauseAsync(bool pause);

    /// <summary>Removes waiting (and optionally delayed) jobs from the queue.</summary>
    Task DrainAsync(bool delayed);

    /// <summary>Removes jobs in a given state that are older than <paramref name="grace"/> ms.</summary>
    Task<IReadOnlyList<string>> CleanJobsInSetAsync(string set, long grace, int limit);

    /// <summary>Irreversibly destroys the queue and its contents; returns a cursor (0 = done).</summary>
    Task<long> ObliterateAsync(bool force, int count);

    /// <summary>
    /// Removes the children of a parent job that have not started processing
    /// yet (waiting, delayed, ...), recursively.
    /// </summary>
    Task RemoveUnprocessedChildrenAsync(string jobId);

    /// <summary>Removes a job and (optionally) its children. Returns 1 if removed, 0 otherwise.</summary>
    Task<long> RemoveAsync(string jobId, bool removeChildren);

    // ============================================================
    // Locks
    // ============================================================

    /// <summary>Extends the lock of a single active job. Returns 1 if renewed.</summary>
    Task<long> ExtendLockAsync(string jobId, string token, int duration);

    /// <summary>Extends several locks at once; returns the ids that could not be renewed.</summary>
    Task<IReadOnlyList<string>> ExtendLocksAsync(
        IReadOnlyList<string> jobIds, IReadOnlyList<string> tokens, int duration);

    // ============================================================
    // Job mutations
    // ============================================================

    /// <summary>Replaces a job's data payload.</summary>
    Task UpdateDataAsync(string jobId, object? data);

    /// <summary>Updates a job's progress and emits the corresponding event.</summary>
    Task UpdateProgressAsync(string jobId, object? progress);

    /// <summary>Changes the priority (and optionally lifo) of a waiting job.</summary>
    Task ChangePriorityAsync(string jobId, int priority = 0, bool lifo = false);

    /// <summary>Appends a row to a job's log, optionally trimming. Returns the total count.</summary>
    Task<long> AddLogAsync(string jobId, string logRow, int keepLogs = 0);

    // ============================================================
    // Queries
    // ============================================================

    /// <summary>Returns the current state of a job.</summary>
    Task<JobState> GetStateAsync(string jobId);

    /// <summary>Returns whether a job id is present in the given state.</summary>
    Task<bool> IsJobInStateAsync(string state, string jobId);

    /// <summary>Returns the stored data for a job, or null if missing.</summary>
    Task<JobJson?> GetJobDataAsync(string jobId);

    /// <summary>Returns the live winner for a deduplication identifier.</summary>
    Task<string?> GetDeduplicationJobIdAsync(string id);

    /// <summary>Unconditionally removes a deduplication key.</summary>
    Task<long> DeleteDeduplicationKeyAsync(string id);

    /// <summary>Atomically removes a live key only if the job still owns it.</summary>
    Task<long> RemoveDeduplicationKeyAsync(string id, string jobId);

    /// <summary>Returns a page of a job's logs together with the total count.</summary>
    Task<JobLogs> GetJobLogsAsync(string jobId, int start = 0, int end = -1, bool asc = true);

    /// <summary>Returns the ttl (ms) of the current rate-limit window.</summary>
    Task<long> GetRateLimitTtlAsync();

    /// <summary>
    /// Forces the queue's rate-limit window to stay closed for
    /// <paramref name="expireTimeMs"/> ms (a manual rate limit).
    /// </summary>
    Task SetRateLimitAsync(long expireTimeMs);

    /// <summary>Removes the current rate-limit window. Returns the number of removed keys/rows.</summary>
    Task<long> RemoveRateLimitKeyAsync();

    /// <summary>Returns the counts for the given job types, in order.</summary>
    Task<long[]> GetCountsAsync(params string[] types);

    /// <summary>Returns the number of jobs per priority, in order.</summary>
    Task<long[]> GetCountsPerPriorityAsync(IReadOnlyList<long> priorities);

    /// <summary>Returns a page of job ids for the given states/types.</summary>
    Task<IReadOnlyList<string>> GetRangesAsync(
        IReadOnlyList<string> types, int start = 0, int end = 1, bool asc = false);

    /// <summary>Returns the raw processed-children map (child key -> serialized value).</summary>
    Task<IReadOnlyDictionary<string, string>> GetProcessedChildrenValuesAsync(string jobId);

    /// <summary>
    /// Returns the failures of a parent's children that were ignored because of
    /// <c>ignoreDependencyOnFailure</c> (child key -> failed reason).
    /// </summary>
    Task<IReadOnlyDictionary<string, string>> GetIgnoredChildrenFailuresAsync(string jobId);

    /// <summary>
    /// Returns the keys of a parent's children: up to <paramref name="count"/>
    /// processed, unprocessed, failed and ignored children, in that order.
    /// Each key can be split with <see cref="ParseNodeKey"/>.
    /// </summary>
    Task<IReadOnlyList<string>> GetDependencyKeysAsync(string jobId, int count);

    /// <summary>
    /// Splits a child key (as returned by <see cref="GetDependencyKeysAsync"/>)
    /// into its prefix (null when the backend has none), queue name and job id.
    /// </summary>
    (string? Prefix, string QueueName, string Id) ParseNodeKey(string key);

    /// <summary>Returns whether the queue is currently paused.</summary>
    Task<bool> IsPausedAsync();

    /// <summary>Returns the raw worker/client list(s) for the queue's datastore.</summary>
    Task<IReadOnlyList<string>> GetClientListAsync();

    // ============================================================
    // Queue metadata & maintenance keys
    // ============================================================

    /// <summary>Sets one or more queue metadata fields.</summary>
    Task SetQueueMetaAsync(IReadOnlyDictionary<string, object> values);

    /// <summary>Removes queue metadata fields. Returns the number of removed fields.</summary>
    Task<long> RemoveQueueMetaFieldsAsync(IReadOnlyList<string> fields);

    /// <summary>Reads a single queue metadata field.</summary>
    Task<string?> GetQueueMetaFieldAsync(string field);

    /// <summary>Returns whether a queue metadata field exists.</summary>
    Task<bool> HasQueueMetaFieldAsync(string field);

    /// <summary>Trims the event stream to an approximate maximum length.</summary>
    Task<long> TrimEventsAsync(long maxLength);

    /// <summary>Removes the deprecated priority helper key.</summary>
    Task<long> RemoveDeprecatedPriorityKeyAsync();

    // ============================================================
    // Job schedulers
    // ============================================================

    /// <summary>
    /// Registers (or overrides) a job scheduler and enqueues its next delayed
    /// iteration. Returns the created job id and its delay (ms).
    /// </summary>
    Task<(string JobId, long Delay)> AddJobSchedulerAsync(
        string schedulerId,
        long? nextMillis,
        string templateData,
        IReadOnlyDictionary<string, object?> templateOpts,
        IReadOnlyDictionary<string, object?> schedulerOpts,
        IReadOnlyDictionary<string, object?> delayedJobOpts,
        string? producerId = null);

    /// <summary>
    /// Advances an existing scheduler to its next iteration (no template
    /// change). Returns the new delayed job id, or null when none was produced.
    /// </summary>
    Task<string?> UpdateJobSchedulerNextMillisAsync(
        string schedulerId,
        long nextMillis,
        string templateData,
        IReadOnlyDictionary<string, object?> delayedJobOpts,
        string? producerId = null);

    /// <summary>Removes a scheduler. Returns 0 if it was removed, 1 if it did not exist.</summary>
    Task<long> RemoveJobSchedulerAsync(string schedulerId);

    /// <summary>
    /// Returns a scheduler's stored fields (flattened <c>[k, v, ...]</c>) and its
    /// next-run score, or <c>(empty, null)</c> when absent.
    /// </summary>
    Task<(IReadOnlyList<string> Raw, long? Next)> GetJobSchedulerAsync(string id);

    /// <summary>Returns whether an id corresponds to a registered scheduler.</summary>
    Task<bool> IsJobSchedulerAsync(string id);

    /// <summary>Returns the raw stored fields (name -&gt; value) of a scheduler.</summary>
    Task<IReadOnlyDictionary<string, string>> GetJobSchedulerDataAsync(string key);

    /// <summary>
    /// Returns a page of scheduler keys with their next-run scores, flattened as
    /// <c>[key, score, key, score, ...]</c>.
    /// </summary>
    Task<IReadOnlyList<string>> GetJobSchedulersRangeAsync(int start, int end, bool asc);

    /// <summary>Returns the number of registered schedulers.</summary>
    Task<long> GetJobSchedulersCountAsync();

    // ============================================================
    // Worker blocking primitive
    // ============================================================

    /// <summary>
    /// Blocks (up to <paramref name="blockTimeoutSeconds"/>) until the queue
    /// signals that a job may be available, returning the marker entry or null.
    /// </summary>
    Task<MarkerResult?> WaitForJobAsync(double blockTimeoutSeconds, CancellationToken cancellationToken = default);

    // ============================================================
    // Event stream
    // ============================================================

    /// <summary>
    /// Appends a custom event to the queue's event stream and returns its id.
    /// <paramref name="fields"/> is a flattened <c>[field, value, ...]</c> list
    /// whose first pair is always <c>("event", &lt;name&gt;)</c>. On Redis this is
    /// an <c>XADD</c> trimmed to roughly <paramref name="maxEvents"/> entries.
    /// </summary>
    Task<string> PublishEventAsync(IReadOnlyList<string> fields, int maxEvents);

    /// <summary>
    /// Reads events newer than <paramref name="id"/> (or <c>"$"</c> for "from now
    /// on"), blocking up to <paramref name="blockTimeoutSeconds"/> for the next
    /// batch. Returns an empty list on timeout. On Redis this is an
    /// <c>XREAD ... BLOCK</c>.
    /// </summary>
    Task<IReadOnlyList<EventEntry>> ReadEventsAsync(string id, double blockTimeoutSeconds);
}

/// <summary>A single event-stream entry: its id and flattened <c>[field, value, ...]</c> fields.</summary>
public readonly record struct EventEntry(string Id, IReadOnlyList<string> Fields);

/// <summary>Datastore capability flags.</summary>
public readonly record struct BackendCapabilities(bool CanBlockFor1Ms, bool CanDoubleTimeout);

/// <summary>A page of a job's logs together with the total count.</summary>
public readonly record struct JobLogs(IReadOnlyList<string> Logs, long Count);

/// <summary>The marker entry returned by the blocking wait primitive.</summary>
public readonly record struct MarkerResult(string Member, double Score);

/// <summary>The result of a move-to-finished transition.</summary>
public readonly struct MoveToFinishedResult
{
    /// <summary>The next job to process, when <c>fetchNext</c> was requested and one was available.</summary>
    public NextJobData? Next { get; init; }

    /// <summary>The recorded <c>finishedOn</c> timestamp.</summary>
    public long FinishedOn { get; init; }
}
