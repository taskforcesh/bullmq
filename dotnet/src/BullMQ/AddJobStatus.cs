namespace BullMQ;

/// <summary>Outcome of adding a job, as reported by the backend.</summary>
public enum AddJobStatus
{
    /// <summary>A new job was stored.</summary>
    Added,

    /// <summary>
    /// The job matched a live deduplication id: nothing was stored and the
    /// returned id is the one of the existing job.
    /// </summary>
    Deduplicated,

    /// <summary>A job with the same custom id already existed: nothing was stored.</summary>
    Duplicated,
}

/// <summary>The id of an added job together with the outcome of the add.</summary>
/// <param name="Id">The job id (the existing job's id when deduplicated).</param>
/// <param name="Status">Whether the job was added, deduplicated or duplicated.</param>
public readonly record struct AddJobResult(string Id, AddJobStatus Status);

internal static class AddJobStatusParser
{
    /// <summary>Parses the status string returned by the add scripts/SQL.</summary>
    public static AddJobStatus Parse(string? status) => status switch
    {
        "added" => AddJobStatus.Added,
        "deduplicated" => AddJobStatus.Deduplicated,
        "duplicated" => AddJobStatus.Duplicated,
        _ => throw new BullMQException($"addJob returned an unknown status '{status}'"),
    };
}
