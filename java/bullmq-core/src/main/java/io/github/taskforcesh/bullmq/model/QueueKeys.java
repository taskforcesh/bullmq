package io.github.taskforcesh.bullmq.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Queue key definitions matching C# BullMQ exactly. Provides 19 key types with exact naming parity.
 */
public final class QueueKeys {

  private final String prefix;
  private final String name;
  private final String qualifiedName;

  public QueueKeys(String prefix, String name) {
    this.prefix = prefix;
    this.name = name;
    this.qualifiedName = prefix + ":" + name;
  }

  public String getPrefix() {
    return prefix;
  }

  public String getName() {
    return name;
  }

  public String getQualifiedName() {
    return qualifiedName;
  }

  // 19 Key Types matching C# exactly

  /** Key for jobs waiting to be processed (sorted set by priority) */
  public String getWaitKey() {
    return qualifiedName + ":wait";
  }

  /** Key for jobs currently being processed (sorted set by timestamp) */
  public String getActiveKey() {
    return qualifiedName + ":active";
  }

  /** Key for completed jobs (sorted set by timestamp) */
  public String getCompletedKey() {
    return qualifiedName + ":completed";
  }

  /** Key for failed jobs (sorted set by timestamp) */
  public String getFailedKey() {
    return qualifiedName + ":failed";
  }

  /** Key for delayed jobs (sorted set by timestamp) */
  public String getDelayedKey() {
    return qualifiedName + ":delayed";
  }

  /** Key for paused queue marker */
  public String getPausedKey() {
    return qualifiedName + ":paused";
  }

  /** Key for job data (hash: jobId -> data) */
  public String getJobDataKey() {
    return qualifiedName + ":jobdata";
  }

  /** Key for job logs (list per job) */
  public String getJobLogsKey() {
    return qualifiedName + ":joblogs";
  }

  /** Key for job dependencies (set per job) */
  public String getDependenciesKey() {
    return qualifiedName + ":dependencies";
  }

  /** Key for job dependents (set per job) */
  public String getDependentsKey() {
    return qualifiedName + ":dependents";
  }

  /** Key for job progress (hash: jobId -> progress) */
  public String getJobProgressKey() {
    return qualifiedName + ":jobprogress";
  }

  /** Key for repeatable jobs (sorted set by next run) */
  public String getRepeatKey() {
    return qualifiedName + ":repeat";
  }

  /** Key for rate limiter */
  public String getRateLimiterKey() {
    return qualifiedName + ":ratelimiter";
  }

  /** Key for rate limiter max */
  public String getRateLimiterMaxKey() {
    return qualifiedName + ":ratelimiter:max";
  }

  /** Key for events stream */
  public String getEventsKey() {
    return qualifiedName + ":events";
  }

  /** Key for metrics */
  public String getMetricsKey() {
    return qualifiedName + ":metrics";
  }

  /** Key for deduplication */
  public String getDeduplicationKey() {
    return qualifiedName + ":deduplication";
  }

  /** Key for locking */
  public String getLockKey() {
    return qualifiedName + ":lock";
  }

  /** Key for priority counter */
  public String getPriorityCounterKey() {
    return qualifiedName + ":priority:counter";
  }

  /**
   * Gets all queue keys as a list.
   *
   * @return List of all 19 keys
   */
  public List<String> getAllKeys() {
    List<String> keys = new ArrayList<>(19);
    keys.add(getWaitKey());
    keys.add(getActiveKey());
    keys.add(getCompletedKey());
    keys.add(getFailedKey());
    keys.add(getDelayedKey());
    keys.add(getPausedKey());
    keys.add(getJobDataKey());
    keys.add(getJobLogsKey());
    keys.add(getDependenciesKey());
    keys.add(getDependentsKey());
    keys.add(getJobProgressKey());
    keys.add(getRepeatKey());
    keys.add(getRateLimiterKey());
    keys.add(getRateLimiterMaxKey());
    keys.add(getEventsKey());
    keys.add(getMetricsKey());
    keys.add(getDeduplicationKey());
    keys.add(getLockKey());
    keys.add(getPriorityCounterKey());
    return keys;
  }

  /**
   * Creates a QueueKeys instance from a qualified name.
   *
   * @param qualifiedName The qualified name (prefix:name)
   * @return QueueKeys instance
   */
  public static QueueKeys fromQualifiedName(String qualifiedName) {
    int idx = qualifiedName.indexOf(':');
    if (idx <= 0 || idx >= qualifiedName.length() - 1) {
      throw new IllegalArgumentException("Invalid qualified name: " + qualifiedName);
    }
    String prefix = qualifiedName.substring(0, idx);
    String name = qualifiedName.substring(idx + 1);
    return new QueueKeys(prefix, name);
  }

  @Override
  public String toString() {
    return "QueueKeys{"
        + "prefix='"
        + prefix
        + '\''
        + ", name='"
        + name
        + '\''
        + ", qualifiedName='"
        + qualifiedName
        + '\''
        + '}';
  }
}
