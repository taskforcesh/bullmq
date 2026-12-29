using System.Text.Json;

namespace BullMQ;

/// <summary>
/// Represents a job in the queue. Jobs are normally created implicitly when you
/// add work to a <see cref="Queue"/> (e.g. <see cref="Queue.AddAsync"/>) and an
/// instance is handed to the worker's processor function.
/// </summary>
public class Job
{
    private readonly IQueueBackend _backend;

    internal IQueueBackend Backend => _backend;

    /// <summary>The name of the queue this job belongs to.</summary>
    public string QueueName { get; }

    /// <summary>The job id (assigned by the backend when added).</summary>
    public string? Id { get; set; }

    /// <summary>
    /// Outcome of adding this job: <see cref="AddJobStatus.Added"/> when a new
    /// job was stored, <see cref="AddJobStatus.Deduplicated"/> when it matched a
    /// live deduplication id (<see cref="Id"/> is then the existing job's id) or
    /// <see cref="AddJobStatus.Duplicated"/> when a job with the same custom id
    /// already existed. <c>null</c> for jobs that were not added by this instance
    /// (e.g. fetched with <c>GetJobAsync</c>).
    /// </summary>
    public AddJobStatus? AddStatus { get; internal set; }

    /// <summary>The job name.</summary>
    public string Name { get; }

    /// <summary>The user-supplied payload (JSON-serializable).</summary>
    public object? Data { get; set; }

    /// <summary>The options that govern how the job is processed.</summary>
    public JobsOptions Opts { get; }

    /// <summary>Creation timestamp (ms since epoch).</summary>
    public long Timestamp { get; set; }

    /// <summary>Delay in milliseconds before the job becomes available.</summary>
    public long Delay { get; set; }

    /// <summary>Job priority (0 = none).</summary>
    public int Priority { get; set; }

    /// <summary>Total number of attempts configured for this job.</summary>
    public int Attempts { get; set; }

    /// <summary>Number of attempts already made.</summary>
    public int AttemptsMade { get; set; }

    /// <summary>Number of times processing has started.</summary>
    public int AttemptsStarted { get; set; }

    /// <summary>Number of times the job has stalled.</summary>
    public int StalledCounter { get; set; }

    /// <summary>Current progress (number or object).</summary>
    public object? Progress { get; set; }

    /// <summary>Return value once completed.</summary>
    public object? ReturnValue { get; set; }

    /// <summary>The reason for the last failure.</summary>
    public string? FailedReason { get; set; }

    /// <summary>Collected stack traces from failed attempts.</summary>
    public List<string> StackTrace { get; set; } = new();

    public long? FinishedOn { get; set; }
    public long? ProcessedOn { get; set; }

    public string? ParentKey { get; set; }
    public object? Parent { get; set; }
    public string? RepeatJobKey { get; set; }
    public RepeatOptions? Repeat { get; set; }
    public string? DeduplicationId { get; set; }
    public string? DeferredFailure { get; set; }

    /// <summary>The worker token assigned while the job is active.</summary>
    public string? Token { get; set; }

    internal Job(IQueueBackend backend, string queueName, string name, object? data, JobsOptions opts)
    {
        _backend = backend;
        QueueName = queueName;
        Name = name;
        Data = data;
        Opts = opts;
        Id = opts.JobId;
        Timestamp = opts.Timestamp ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        Delay = opts.Delay ?? 0;
        Priority = opts.Priority ?? 0;
        Attempts = opts.Attempts ?? 0;
        DeduplicationId = opts.Deduplication?.Id;

        if (opts.Parent is { } parent)
        {
            Parent = BuildParent(parent.Id, parent.Queue, opts);
            ParentKey = $"{parent.Queue}:{parent.Id}";
        }
    }

    /// <summary>
    /// Builds the stored <c>parent</c> object of a child job: <c>{id, queueKey}</c>
    /// plus the child failure flags (<c>fpof</c>, <c>cpof</c>, <c>idof</c>,
    /// <c>rdof</c>) the scripts read when the child fails, matching the
    /// reference Job.
    /// </summary>
    internal static Dictionary<string, object?> BuildParent(string id, string queueKey, JobsOptions opts)
    {
        var parent = new Dictionary<string, object?>(StringComparer.Ordinal)
        {
            ["id"] = id,
            ["queueKey"] = queueKey,
        };

        if (opts.FailParentOnFailure == true)
        {
            parent["fpof"] = true;
        }

        if (opts.RemoveDependencyOnFailure == true)
        {
            parent["rdof"] = true;
        }

        if (opts.IgnoreDependencyOnFailure == true)
        {
            parent["idof"] = true;
        }

        if (opts.ContinueParentOnFailure == true)
        {
            parent["cpof"] = true;
        }

        return parent;
    }

    /// <summary>
    /// Rejects option combinations the scripts can't honour, like the reference
    /// <c>Job.validateOptions</c>: more than one child failure policy, and
    /// deduplication on a child (an existing winner would be returned without
    /// the dependency, or a replaced child would keep its old parent's).
    /// Validates the options after merging the queue's defaults.
    /// </summary>
    internal static void ValidateOptions(JobsOptions opts, bool hasParent)
    {
        var enabled = new List<string>();
        if (opts.RemoveDependencyOnFailure == true) enabled.Add("removeDependencyOnFailure");
        if (opts.FailParentOnFailure == true) enabled.Add("failParentOnFailure");
        if (opts.ContinueParentOnFailure == true) enabled.Add("continueParentOnFailure");
        if (opts.IgnoreDependencyOnFailure == true) enabled.Add("ignoreDependencyOnFailure");
        if (enabled.Count > 1)
        {
            throw new ArgumentException(
                $"The following options cannot be used together: {string.Join(", ", enabled)}");
        }

        // Same rule as the Node.js client: ":" separates the queue and the
        // id in job keys. Three parts are allowed for old repeatable jobs.
        if (opts.JobId is { } jobId && jobId.Contains(':') && jobId.Split(':').Length != 3)
        {
            throw new ArgumentException("Custom Id cannot contain :");
        }

        if (opts.Deduplication is not null && hasParent)
        {
            throw new ArgumentException("Deduplication and parent options cannot be used together");
        }
    }

    /// <summary>Creates a job and adds it to the queue via the backend.</summary>
    public static async Task<Job> CreateAsync(
        IQueueBackend backend, string queueName, string name, object? data, JobsOptions opts)
    {
        ValidateOptions(opts, hasParent: opts.Parent is not null);
        var job = new Job(backend, queueName, name, data, opts);
        var result = await backend.AddJobAsync(job).ConfigureAwait(false);
        job.Id = result.Id;
        job.AddStatus = result.Status;
        return job;
    }

    /// <summary>Rehydrates a job from its raw Redis representation.</summary>
    public static Job FromJson(IQueueBackend backend, string queueName, JobJson raw, string? jobId = null)
    {
        var opts = ParseOpts(raw.Opts);
        object? data = string.IsNullOrEmpty(raw.Data)
            ? null
            : JsonSerializer.Deserialize<JsonElement>(raw.Data);

        var job = new Job(backend, queueName, raw.Name ?? string.Empty, data, opts)
        {
            Id = jobId ?? raw.Id,
            Delay = raw.Delay,
            Timestamp = raw.Timestamp,
            AttemptsMade = raw.AttemptsMade,
            AttemptsStarted = raw.AttemptsStarted,
            StalledCounter = raw.StalledCounter,
            FinishedOn = raw.FinishedOn,
            ProcessedOn = raw.ProcessedOn,
            FailedReason = raw.FailedReason,
            RepeatJobKey = raw.RepeatJobKey,
            ParentKey = raw.ParentKey,
            DeferredFailure = raw.DeferredFailure,
            DeduplicationId = raw.DeduplicationId ?? opts.Deduplication?.Id,
        };

        if (!string.IsNullOrEmpty(raw.Progress))
        {
            job.Progress = JsonSerializer.Deserialize<JsonElement>(raw.Progress);
        }

        if (!string.IsNullOrEmpty(raw.ReturnValue))
        {
            job.ReturnValue = JsonSerializer.Deserialize<JsonElement>(raw.ReturnValue);
        }

        if (!string.IsNullOrEmpty(raw.StackTrace))
        {
            job.StackTrace = JsonSerializer.Deserialize<List<string>>(raw.StackTrace) ?? new();
        }

        job.Repeat = ParseRepeat(raw.Opts);
        job.Parent = ParseParent(raw.Parent);

        return job;
    }

    /// <summary>Fetches a job by id, or null when it does not exist.</summary>
    public static async Task<Job?> FromIdAsync(IQueueBackend backend, string queueName, string jobId)
    {
        var raw = await backend.GetJobDataAsync(jobId).ConfigureAwait(false);
        return raw is null ? null : FromJson(backend, queueName, raw, jobId);
    }

    /// <summary>Returns the current state of this job.</summary>
    public Task<JobState> GetStateAsync() => _backend.GetStateAsync(Id!);

    /// <summary>Removes the deduplication key only if this job still owns it.</summary>
    public async Task<bool> RemoveDeduplicationKeyAsync() =>
        DeduplicationId is not null &&
        await _backend.RemoveDeduplicationKeyAsync(DeduplicationId, Id!).ConfigureAwait(false) > 0;

    /// <summary>Appends a row to this job's log. Returns the total log count.</summary>
    public Task<long> LogAsync(string logRow) =>
        _backend.AddLogAsync(Id!, logRow, Opts.KeepLogs ?? 0);

    /// <summary>Updates this job's progress and notifies listeners.</summary>
    public async Task UpdateProgressAsync(object? progress)
    {
        await _backend.UpdateProgressAsync(Id!, progress).ConfigureAwait(false);
        Progress = progress;
    }

    /// <summary>Replaces this job's data payload.</summary>
    public async Task UpdateDataAsync(object? data)
    {
        await _backend.UpdateDataAsync(Id!, data).ConfigureAwait(false);
        Data = data;
    }

    /// <summary>Changes this job's priority (and optionally lifo) while waiting.</summary>
    public Task ChangePriorityAsync(int priority = 0, bool lifo = false) =>
        _backend.ChangePriorityAsync(Id!, priority, lifo);

    /// <summary>Promotes this delayed job so it can be processed as soon as possible.</summary>
    public Task PromoteAsync() => _backend.PromoteAsync(Id!);

    /// <summary>Reprocesses a finished job (moving it back to wait).</summary>
    public Task RetryAsync(string state = "failed") => _backend.ReprocessJobAsync(this, state);

    /// <summary>Removes this job (and optionally its children).</summary>
    public Task<long> RemoveAsync(bool removeChildren = true) => _backend.RemoveAsync(Id!, removeChildren);

    /// <summary>Moves this (parent) job to the waiting-children state.</summary>
    public Task<bool> MoveToWaitingChildrenAsync(string token, string? childKey = null) =>
        _backend.MoveToWaitingChildrenAsync(Id!, token, childKey);

    /// <summary>
    /// Moves this active job to delayed until <paramref name="timestamp"/> (ms
    /// since Unix epoch). Commonly used by manual processors right before
    /// throwing <see cref="DelayedException"/>.
    /// </summary>
    public async Task MoveToDelayedAsync(long timestamp, string? token = null)
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var delay = Math.Max(timestamp - now, 0);
        await _backend
            .MoveToDelayedAsync(
                Id!,
                now,
                delay,
                token ?? Token ?? "0",
                fetchNext: false,
                skipAttempt: true)
            .ConfigureAwait(false);
        Delay = delay;
    }

    /// <summary>Returns the processed children values (child key -&gt; deserialized value).</summary>
    public async Task<IReadOnlyDictionary<string, object?>> GetChildrenValuesAsync()
    {
        var raw = await _backend.GetProcessedChildrenValuesAsync(Id!).ConfigureAwait(false);
        var result = new Dictionary<string, object?>(StringComparer.Ordinal);
        foreach (var (key, value) in raw)
        {
            result[key] = string.IsNullOrEmpty(value)
                ? null
                : JsonSerializer.Deserialize<JsonElement>(value);
        }

        return result;
    }

    /// <summary>
    /// Returns the failures of this parent's children that were ignored because
    /// they were added with <see cref="JobsOptions.IgnoreDependencyOnFailure"/>
    /// (child key -&gt; failed reason).
    /// </summary>
    public async Task<Dictionary<string, string>> GetIgnoredChildrenFailuresAsync()
    {
        var raw = await _backend.GetIgnoredChildrenFailuresAsync(Id!).ConfigureAwait(false);
        return new Dictionary<string, string>(raw, StringComparer.Ordinal);
    }

    /// <summary>
    /// Removes this parent's children that have not started processing yet
    /// (e.g. after a child failed with <see cref="JobsOptions.ContinueParentOnFailure"/>).
    /// Active, completed and failed children are kept.
    /// </summary>
    public Task RemoveUnprocessedChildrenAsync() => _backend.RemoveUnprocessedChildrenAsync(Id!);

    /// <summary>
    /// Moves this active job back to the wait list, e.g. after the processor
    /// hit a manual rate limit. Does not consume an attempt. Returns the
    /// remaining rate-limit ttl in ms (0 when the queue is not rate limited).
    /// </summary>
    public Task<long> MoveToWaitAsync(string? token = null) =>
        _backend.MoveJobFromActiveToWaitAsync(Id!, token ?? Token ?? "0");

    /// <summary>Returns whether this job has completed.</summary>
    public async Task<bool> IsCompletedAsync() => await GetStateAsync().ConfigureAwait(false) == JobState.Completed;

    /// <summary>Returns whether this job has failed.</summary>
    public async Task<bool> IsFailedAsync() => await GetStateAsync().ConfigureAwait(false) == JobState.Failed;

    /// <summary>Returns whether this job is delayed.</summary>
    public async Task<bool> IsDelayedAsync() => await GetStateAsync().ConfigureAwait(false) == JobState.Delayed;

    /// <summary>Returns whether this job is active.</summary>
    public async Task<bool> IsActiveAsync() => await GetStateAsync().ConfigureAwait(false) == JobState.Active;

    /// <summary>Returns whether this job is waiting (or prioritized).</summary>
    public async Task<bool> IsWaitingAsync()
    {
        var state = await GetStateAsync().ConfigureAwait(false);
        return state is JobState.Waiting or JobState.Prioritized;
    }

    /// <summary>Returns whether this job is waiting for its children.</summary>
    public async Task<bool> IsWaitingChildrenAsync() =>
        await GetStateAsync().ConfigureAwait(false) == JobState.WaitingChildren;


    public async Task<NextJobData?> MoveToCompletedAsync(
        object? returnValue, string token, bool fetchNext = true)
    {
        var json = JsonUtil.Serialize(returnValue);
        var result = await _backend
            .MoveToCompletedAsync(this, json, Opts.RemoveOnComplete, token, fetchNext)
            .ConfigureAwait(false);

        ReturnValue = returnValue;
        if (result.FinishedOn > 0)
        {
            FinishedOn = result.FinishedOn;
        }

        AttemptsMade += 1;
        return result.Next;
    }

    /// <summary>
    /// Moves the job to the failed state, or retries it when it has attempts
    /// left: after its backoff delay (moving it to delayed) or immediately
    /// (moving it back to wait). An <see cref="UnrecoverableException"/> is never
    /// retried. The failed reason and stack trace are persisted in every case.
    /// </summary>
    /// <param name="error">The error thrown by the processor.</param>
    /// <param name="token">The worker token that holds the job's lock.</param>
    /// <param name="fetchNext">When true, fetches the next job to process.</param>
    /// <param name="backoffStrategy">Computes the delay for custom backoff types.</param>
    /// <param name="maxStartedAttempts">
    /// When positive, a job started at least this many times is not retried.
    /// </param>
    public async Task<NextJobData?> MoveToFailedAsync(
        Exception error,
        string token,
        bool fetchNext = true,
        BackoffStrategy? backoffStrategy = null,
        int? maxStartedAttempts = null)
    {
        var message = error.Message;
        FailedReason = message;

        var (shouldRetry, retryDelay) = await ShouldRetryJobAsync(error, backoffStrategy, maxStartedAttempts)
            .ConfigureAwait(false);

        StackTrace.Add(error.ToString());
        var stackTraceJson = JsonUtil.Serialize(StackTrace);

        NextJobData? next = null;
        if (!shouldRetry)
        {
            var result = await _backend
                .MoveToFailedAsync(this, message, Opts.RemoveOnFail, token, fetchNext, stackTraceJson)
                .ConfigureAwait(false);

            if (result.FinishedOn > 0)
            {
                FinishedOn = result.FinishedOn;
            }

            next = result.Next;
        }
        else if (retryDelay > 0)
        {
            var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            // Saturated or custom delays (e.g. long.MaxValue) must not overflow the
            // backend's `timestamp + delay` and wrap into an already-due deadline.
            retryDelay = Math.Min(retryDelay, long.MaxValue - now);
            next = await _backend
                .MoveToDelayedAsync(
                    Id!,
                    now,
                    retryDelay,
                    token,
                    fetchNext,
                    skipAttempt: false,
                    failedReason: message,
                    stackTraceJson: stackTraceJson)
                .ConfigureAwait(false);
            Delay = retryDelay;
        }
        else
        {
            await _backend
                .RetryJobAsync(Id!, Opts.Lifo ?? false, token, message, stackTraceJson)
                .ConfigureAwait(false);
        }

        AttemptsMade += 1;
        return next;
    }

    private async Task<(bool Retry, long Delay)> ShouldRetryJobAsync(
        Exception error, BackoffStrategy? backoffStrategy, int? maxStartedAttempts)
    {
        var reachedMaxStartedAttempts = maxStartedAttempts is > 0 && maxStartedAttempts <= AttemptsStarted;
        if (AttemptsMade + 1 >= Attempts || error is UnrecoverableException || reachedMaxStartedAttempts)
        {
            return (false, 0);
        }

        var delay = await Backoffs
            .CalculateAsync(Opts.Backoff, AttemptsMade + 1, error, this, backoffStrategy)
            .ConfigureAwait(false);

        return delay == -1 ? (false, 0) : (true, delay ?? 0);
    }

    // -- Internal serialization helpers used by the backend --

    internal string DataJson() => Data switch
    {
        null => "{}",
        JsonElement el => el.GetRawText(),
        _ => JsonUtil.Serialize(Data),
    };

    internal byte[] PackedOpts()
    {
        var storage = OptsCodec.ToStorageMap(Opts);
        var encoded = OptsCodec.Encode(storage);
        return Serialization.MsgPack.Encode(encoded);
    }

    private static JobsOptions ParseOpts(string optsJson)
    {
        var opts = new JobsOptions();
        if (string.IsNullOrEmpty(optsJson))
        {
            return opts;
        }

        using var doc = JsonDocument.Parse(optsJson);
        var root = doc.RootElement;

        if (root.TryGetProperty("deduplication", out var dedup) ||
            root.TryGetProperty("de", out dedup))
        {
            opts.Deduplication = new DeduplicationOptions
            {
                Id = dedup.GetProperty("id").GetString()
                    ?? throw new JsonException("Deduplication id must be a string"),
                Ttl = dedup.TryGetProperty("ttl", out var ttl) ? ttl.GetInt64() : null,
                Extend = dedup.TryGetProperty("extend", out var extend) ? extend.GetBoolean() : null,
                Replace = dedup.TryGetProperty("replace", out var replace) ? replace.GetBoolean() : null,
                Reschedule = dedup.TryGetProperty("reschedule", out var reschedule) ? reschedule.GetBoolean() : null,
                KeepLastIfActive = dedup.TryGetProperty("keepLastIfActive", out var keepLast) ? keepLast.GetBoolean() : null,
            };
        }

        if (root.TryGetProperty("attempts", out var attempts) &&
            attempts.TryGetInt32(out var a))
        {
            opts.Attempts = a;
        }

        if (root.TryGetProperty("delay", out var delay) &&
            delay.TryGetInt64(out var d))
        {
            opts.Delay = d;
        }

        if (root.TryGetProperty("priority", out var priority) &&
            priority.TryGetInt32(out var p))
        {
            opts.Priority = p;
        }

        if (root.TryGetProperty("backoff", out var backoff) &&
            backoff.ValueKind == JsonValueKind.Object)
        {
            var bo = new BackoffOptions();
            if (backoff.TryGetProperty("type", out var t) && t.ValueKind == JsonValueKind.String)
            {
                bo.Type = t.GetString()!;
            }

            if (backoff.TryGetProperty("delay", out var bd) && bd.TryGetInt64(out var bdv))
            {
                bo.Delay = bdv;
            }

            if (backoff.TryGetProperty("jitter", out var bj) && bj.TryGetDouble(out var bjv) &&
                bjv >= 0 && bjv <= 1)
            {
                bo.Jitter = bjv;
            }

            opts.Backoff = bo;
        }

        if (root.TryGetProperty("lifo", out var lifo) &&
            (lifo.ValueKind == JsonValueKind.True || lifo.ValueKind == JsonValueKind.False))
        {
            opts.Lifo = lifo.GetBoolean();
        }

        if (root.TryGetProperty("kl", out var kl) && kl.TryGetInt32(out var klv))
        {
            opts.KeepLogs = klv;
        }

        opts.FailParentOnFailure = ReadFlag(root, "fpof", "failParentOnFailure");
        opts.ContinueParentOnFailure = ReadFlag(root, "cpof", "continueParentOnFailure");
        opts.IgnoreDependencyOnFailure = ReadFlag(root, "idof", "ignoreDependencyOnFailure");
        opts.RemoveDependencyOnFailure = ReadFlag(root, "rdof", "removeDependencyOnFailure");

        if (root.TryGetProperty("removeOnComplete", out var roc))
        {
            opts.RemoveOnComplete = ParseRemoveOn(roc);
        }

        if (root.TryGetProperty("removeOnFail", out var rof))
        {
            opts.RemoveOnFail = ParseRemoveOn(rof);
        }

        return opts;
    }

    // Reads a boolean option stored under its short (Redis) or long (PostgreSQL) name.
    private static bool? ReadFlag(JsonElement root, string shortName, string longName)
    {
        if ((root.TryGetProperty(shortName, out var value) || root.TryGetProperty(longName, out value)) &&
            value.ValueKind is JsonValueKind.True or JsonValueKind.False)
        {
            return value.GetBoolean();
        }

        return null;
    }

    // Parses the stored `parent` JSON object ({id, queueKey, fpof?, ...}).
    private static Dictionary<string, object?>? ParseParent(string? parentJson)
    {
        if (string.IsNullOrEmpty(parentJson))
        {
            return null;
        }

        try
        {
            using var doc = JsonDocument.Parse(parentJson);
            if (doc.RootElement.ValueKind != JsonValueKind.Object)
            {
                return null;
            }

            var parent = new Dictionary<string, object?>(StringComparer.Ordinal);
            foreach (var prop in doc.RootElement.EnumerateObject())
            {
                parent[prop.Name] = prop.Value.ValueKind switch
                {
                    JsonValueKind.String => prop.Value.GetString(),
                    JsonValueKind.True => true,
                    JsonValueKind.False => false,
                    JsonValueKind.Null => null,
                    _ => prop.Value.GetRawText(),
                };
            }

            return parent;
        }
        catch (JsonException)
        {
            return null;
        }
    }

    /// <summary>
    /// Reads a stored <c>removeOnComplete</c>/<c>removeOnFail</c> value in any
    /// of the forms the BullMQ runtimes write: a boolean, a number (keep the
    /// last N) or a <c>{count, age, limit}</c> object. Returns null for an
    /// unrecognized value so the worker default (or keep-all) applies.
    /// </summary>
    private static object? ParseRemoveOn(JsonElement value)
    {
        switch (value.ValueKind)
        {
            case JsonValueKind.True:
                return true;
            case JsonValueKind.False:
                return false;
            case JsonValueKind.Number:
                return ReadCount(value);
            case JsonValueKind.Object:
                return new KeepJobs
                {
                    Count = value.TryGetProperty("count", out var count) ? ReadCount(count) : null,
                    Age = value.TryGetProperty("age", out var age) ? ReadAge(age) : null,
                    Limit = value.TryGetProperty("limit", out var limit) ? ReadCount(limit) : null,
                };
            default:
                return null;
        }
    }

    // Fractions round away from zero so a value never crosses into a different
    // meaning: a positive count stays >= 1 (0 means remove) and a negative count
    // (keep all) stays negative, e.g. 0.5 -> 1 and -0.5 -> -1.
    private static int? ReadCount(JsonElement value)
    {
        if (value.ValueKind != JsonValueKind.Number)
        {
            return null;
        }

        if (value.TryGetInt32(out var i))
        {
            return i;
        }

        if (!value.TryGetDouble(out var d) || !double.IsFinite(d))
        {
            return null;
        }

        var rounded = d < 0 ? Math.Floor(d) : Math.Ceiling(d);
        return (int)Math.Clamp(rounded, int.MinValue, int.MaxValue);
    }

    // Fractional ages round up (a longer window keeps more). A negative age is
    // ignored, as the PostgreSQL backend does; on Redis it would evict every
    // finished job, including the current one.
    private static int? ReadAge(JsonElement value) =>
        ReadCount(value) is { } age && age >= 0 ? age : null;

    private static RepeatOptions? ParseRepeat(string optsJson)
    {
        if (string.IsNullOrEmpty(optsJson))
        {
            return null;
        }

        using var doc = JsonDocument.Parse(optsJson);
        var root = doc.RootElement;
        if (root.ValueKind != JsonValueKind.Object ||
            !root.TryGetProperty("repeat", out var repeat) ||
            repeat.ValueKind != JsonValueKind.Object)
        {
            return null;
        }

        var options = new RepeatOptions();

        if (repeat.TryGetProperty("pattern", out var pattern) && pattern.ValueKind == JsonValueKind.String)
        {
            options.Pattern = pattern.GetString();
        }

        if (repeat.TryGetProperty("every", out var every) && every.TryGetInt64(out var e))
        {
            options.Every = e;
        }

        if (repeat.TryGetProperty("limit", out var limit) && limit.TryGetInt32(out var l))
        {
            options.Limit = l;
        }

        if (repeat.TryGetProperty("offset", out var offset) && offset.TryGetInt64(out var o))
        {
            options.Offset = o;
        }

        if (repeat.TryGetProperty("tz", out var tz) && tz.ValueKind == JsonValueKind.String)
        {
            options.Tz = tz.GetString();
        }

        if (repeat.TryGetProperty("count", out var count) && count.TryGetInt32(out var c))
        {
            options.Count = c;
        }

        if (repeat.TryGetProperty("startDate", out var sd) && sd.TryGetInt64(out var sdv))
        {
            options.StartDate = sdv;
        }

        if (repeat.TryGetProperty("endDate", out var ed) && ed.TryGetInt64(out var edv))
        {
            options.EndDate = edv;
        }

        // prevMillis lives at the top level of the job opts, not inside repeat.
        if (root.TryGetProperty("prevMillis", out var prev) && prev.TryGetInt64(out var pm))
        {
            options.PrevMillis = pm;
        }

        return options;
    }
}
