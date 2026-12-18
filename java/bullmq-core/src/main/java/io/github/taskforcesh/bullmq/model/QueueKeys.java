package io.github.taskforcesh.bullmq.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Queue key definitions matching the reference Node.js/C# BullMQ runtimes exactly.
 *
 * <p>The keys are all derived from the queue's fully-qualified name ({@code <prefix>:<name>}) by
 * appending {@code :<type>}. The empty type maps to the queue's base key ({@code
 * "<prefix>:<name>:"}), which is used by the Lua scripts to build per-job keys ({@code
 * "<base><jobId>"}).
 */
public final class QueueKeys {

  /**
   * The exact 19 key types used by the reference runtimes. Order matters for {@link #getKeys()} and
   * for parity tests.
   */
  private static final String[] KEY_TYPES = {
    "",
    "active",
    "wait",
    "waiting-children",
    "paused",
    "id",
    "delayed",
    "prioritized",
    "stalled-check",
    "completed",
    "failed",
    "stalled",
    "repeat",
    "limiter",
    "meta",
    "events",
    "pc", // priority counter
    "marker", // marker key
    "de", // deduplication
  };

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

  /** The queue's fully-qualified name ({@code "<prefix>:<name>"}). */
  public String getQualifiedName() {
    return qualifiedName;
  }

  /** Alias for {@link #getQualifiedName()} matching the reference API. */
  public String getQueueQualifiedName() {
    return qualifiedName;
  }

  /**
   * Builds a single namespaced sub-key of the given type.
   *
   * @param type key type (e.g. {@code "wait"}), or an empty string for the queue's base key
   * @return the fully-qualified key ({@code "<prefix>:<name>:<type>"})
   */
  public String toKey(String type) {
    return qualifiedName + ":" + type;
  }

  /**
   * Returns all 19 named queue keys, in reference order. The empty key maps to the queue's base
   * key.
   *
   * @return ordered map of key type to fully-qualified key
   */
  public Map<String, String> getKeys() {
    var result = new LinkedHashMap<String, String>(KEY_TYPES.length);
    for (var type : KEY_TYPES) {
      result.put(type, toKey(type));
    }
    return Collections.unmodifiableMap(result);
  }

  /**
   * Returns all 19 queue key values, in reference order. Includes the queue's base key.
   *
   * @return list of fully-qualified keys
   */
  public List<String> getAllKeys() {
    var result = new ArrayList<String>(KEY_TYPES.length);
    for (var type : KEY_TYPES) {
      result.add(toKey(type));
    }
    return result;
  }

  /** The queue's base key ({@code "<prefix>:<name>:"}); used as the per-job key prefix. */
  public String getBaseKey() {
    return toKey("");
  }

  // Convenience accessors for the named queue keys.

  public String getActiveKey() {
    return toKey("active");
  }

  public String getWaitKey() {
    return toKey("wait");
  }

  public String getWaitingChildrenKey() {
    return toKey("waiting-children");
  }

  public String getPausedKey() {
    return toKey("paused");
  }

  public String getIdKey() {
    return toKey("id");
  }

  public String getDelayedKey() {
    return toKey("delayed");
  }

  public String getPrioritizedKey() {
    return toKey("prioritized");
  }

  public String getStalledCheckKey() {
    return toKey("stalled-check");
  }

  public String getCompletedKey() {
    return toKey("completed");
  }

  public String getFailedKey() {
    return toKey("failed");
  }

  public String getStalledKey() {
    return toKey("stalled");
  }

  public String getRepeatKey() {
    return toKey("repeat");
  }

  public String getLimiterKey() {
    return toKey("limiter");
  }

  public String getMetaKey() {
    return toKey("meta");
  }

  public String getEventsKey() {
    return toKey("events");
  }

  public String getPriorityCounterKey() {
    return toKey("pc");
  }

  public String getMarkerKey() {
    return toKey("marker");
  }

  /** The deduplication key namespace ({@code "<prefix>:<name>:de"}). */
  public String getDeduplicationKey() {
    return toKey("de");
  }

  // Per-job / per-entity keys.

  /** The hash key holding a job's fields ({@code "<base><jobId>"}). */
  public String getJobKey(String jobId) {
    return toKey(jobId);
  }

  public String getJobLogsKey(String jobId) {
    return toKey(jobId + ":logs");
  }

  public String getDependenciesKey(String jobId) {
    return toKey(jobId + ":dependencies");
  }

  public String getDependentsKey(String jobId) {
    return toKey(jobId + ":dependents");
  }

  public String getProgressKey(String jobId) {
    return toKey(jobId + ":progress");
  }

  public String getLockKey(String jobId) {
    return toKey(jobId + ":lock");
  }

  /** The deduplication key for a specific deduplication id ({@code "<prefix>:<name>:de:<id>"}). */
  public String getDeduplicationKey(String deduplicationId) {
    return getDeduplicationKey() + ":" + deduplicationId;
  }

  /** A metrics key for the given target ({@code "<prefix>:<name>:metrics:<target>"}). */
  public String getMetricsKey(String target) {
    return toKey("metrics:" + target);
  }

  /** Maps a public state name to its Redis key type. */
  public static String stateToKeyType(String state) {
    if (state == null) {
      return "wait";
    }
    return switch (state.toLowerCase()) {
      case "waiting" -> "wait";
      default -> state.toLowerCase();
    };
  }

  /** The Redis key for the given public state name. */
  public String getStateKey(String state) {
    return toKey(stateToKeyType(state));
  }

  // Legacy helpers retained for the non-M2 backend stubs. Prefer the job-scoped overloads.

  /**
   * @deprecated Use {@link #getBaseKey()} for queue base keys or {@link #getJobKey(String)} for a
   *     job hash.
   */
  @Deprecated
  public String getJobDataKey() {
    return getBaseKey();
  }

  /**
   * @deprecated Use {@link #getJobLogsKey(String)}.
   */
  @Deprecated
  public String getJobLogsKey() {
    return getBaseKey();
  }

  /**
   * @deprecated Use {@link #getDependenciesKey(String)}.
   */
  @Deprecated
  public String getDependenciesKey() {
    return getBaseKey();
  }

  /**
   * @deprecated Use {@link #getDependentsKey(String)}.
   */
  @Deprecated
  public String getDependentsKey() {
    return getBaseKey();
  }

  /**
   * @deprecated Use {@link #getProgressKey(String)}.
   */
  @Deprecated
  public String getJobProgressKey() {
    return getBaseKey();
  }

  /**
   * @deprecated Use {@link #getLimiterKey()}.
   */
  @Deprecated
  public String getRateLimiterKey() {
    return getLimiterKey();
  }

  /**
   * @deprecated Use {@link #getLimiterKey()}.
   */
  @Deprecated
  public String getRateLimiterMaxKey() {
    return getLimiterKey();
  }

  /**
   * @deprecated Use {@link #getMetricsKey(String)}.
   */
  @Deprecated
  public String getMetricsKey() {
    return toKey("metrics");
  }

  /**
   * @deprecated Use {@link #getLockKey(String)}.
   */
  @Deprecated
  public String getLockKey() {
    return getBaseKey();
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
