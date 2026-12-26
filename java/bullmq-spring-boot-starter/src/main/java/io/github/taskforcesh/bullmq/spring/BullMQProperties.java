package io.github.taskforcesh.bullmq.spring;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;
import org.springframework.validation.annotation.Validated;

import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;
import io.github.taskforcesh.bullmq.opts.QueueSettings;
import io.github.taskforcesh.bullmq.opts.RateLimiterOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * BullMQ configuration properties for Spring Boot. Supports multiple queues with individual
 * configurations as well as global worker, event consumer and lifecycle settings.
 */
@ConfigurationProperties(prefix = "bullmq")
@Validated
public class BullMQProperties {

  /** Mutable binding DTO; Spring cannot bind into the immutable core ConnectionOptions. */
  @Valid @NestedConfigurationProperty private RedisProperties redis = new RedisProperties();

  @Valid @NestedConfigurationProperty private WorkerConfig worker = new WorkerConfig();

  @Valid @NestedConfigurationProperty private EventsConfig events = new EventsConfig();

  @Valid @NestedConfigurationProperty private LifecycleConfig lifecycle = new LifecycleConfig();

  @NotBlank private String prefix = "bull";

  @Valid private Map<String, QueueConfig> queues = new LinkedHashMap<>();

  public RedisProperties getRedis() {
    return redis;
  }

  public void setRedis(RedisProperties redis) {
    this.redis = redis;
  }

  public WorkerConfig getWorker() {
    return worker;
  }

  public void setWorker(WorkerConfig worker) {
    this.worker = worker;
  }

  public EventsConfig getEvents() {
    return events;
  }

  public void setEvents(EventsConfig events) {
    this.events = events;
  }

  public LifecycleConfig getLifecycle() {
    return lifecycle;
  }

  public void setLifecycle(LifecycleConfig lifecycle) {
    this.lifecycle = lifecycle;
  }

  public String getPrefix() {
    return prefix;
  }

  public void setPrefix(String prefix) {
    this.prefix = prefix;
  }

  public Map<String, QueueConfig> getQueues() {
    return queues;
  }

  public void setQueues(Map<String, QueueConfig> queues) {
    this.queues = queues;
  }

  /** Redis connection properties. */
  public static class RedisProperties {
    @NotBlank private String host = "localhost";

    @Min(1)
    @Max(65535)
    private int port = 6379;

    private String password;

    @Min(0)
    private int database = 0;

    private String clientName = "bullmq-java";
    @NotNull private Duration timeout = Duration.ofSeconds(5);
    private boolean useSsl = false;
    private String sentinelMaster;
    private java.util.List<SentinelNodeProperties> sentinelNodes;
    private java.util.List<ClusterNodeProperties> clusterNodes;
    private boolean enableOfflineQueue = true;
    private boolean enableReadyCheck = true;

    @Min(0)
    private int maxRetriesPerRequest = 3;

    @Valid @NestedConfigurationProperty private RetryStrategyProperties retryStrategy;

    public String getHost() {
      return host;
    }

    public void setHost(String host) {
      this.host = host;
    }

    public int getPort() {
      return port;
    }

    public void setPort(int port) {
      this.port = port;
    }

    public String getPassword() {
      return password;
    }

    public void setPassword(String password) {
      this.password = password;
    }

    public int getDatabase() {
      return database;
    }

    public void setDatabase(int database) {
      this.database = database;
    }

    public String getClientName() {
      return clientName;
    }

    public void setClientName(String clientName) {
      this.clientName = clientName;
    }

    public Duration getTimeout() {
      return timeout;
    }

    public void setTimeout(Duration timeout) {
      this.timeout = timeout;
    }

    public boolean isUseSsl() {
      return useSsl;
    }

    public void setUseSsl(boolean useSsl) {
      this.useSsl = useSsl;
    }

    public String getSentinelMaster() {
      return sentinelMaster;
    }

    public void setSentinelMaster(String sentinelMaster) {
      this.sentinelMaster = sentinelMaster;
    }

    public java.util.List<SentinelNodeProperties> getSentinelNodes() {
      return sentinelNodes;
    }

    public void setSentinelNodes(java.util.List<SentinelNodeProperties> sentinelNodes) {
      this.sentinelNodes = sentinelNodes;
    }

    public java.util.List<ClusterNodeProperties> getClusterNodes() {
      return clusterNodes;
    }

    public void setClusterNodes(java.util.List<ClusterNodeProperties> clusterNodes) {
      this.clusterNodes = clusterNodes;
    }

    public boolean isEnableOfflineQueue() {
      return enableOfflineQueue;
    }

    public void setEnableOfflineQueue(boolean enableOfflineQueue) {
      this.enableOfflineQueue = enableOfflineQueue;
    }

    public boolean isEnableReadyCheck() {
      return enableReadyCheck;
    }

    public void setEnableReadyCheck(boolean enableReadyCheck) {
      this.enableReadyCheck = enableReadyCheck;
    }

    public int getMaxRetriesPerRequest() {
      return maxRetriesPerRequest;
    }

    public void setMaxRetriesPerRequest(int maxRetriesPerRequest) {
      this.maxRetriesPerRequest = maxRetriesPerRequest;
    }

    public RetryStrategyProperties getRetryStrategy() {
      return retryStrategy;
    }

    public void setRetryStrategy(RetryStrategyProperties retryStrategy) {
      this.retryStrategy = retryStrategy;
    }

    /**
     * Converts these binding properties to the immutable core connection options.
     *
     * @return core connection options
     */
    public ConnectionOptions toConnectionOptions() {
      java.util.List<ConnectionOptions.SentinelNode> sentinels = null;
      if (sentinelNodes != null) {
        sentinels =
            sentinelNodes.stream()
                .map(node -> new ConnectionOptions.SentinelNode(node.getHost(), node.getPort()))
                .toList();
      }
      java.util.List<ConnectionOptions.ClusterNode> clusters = null;
      if (clusterNodes != null) {
        clusters =
            clusterNodes.stream()
                .map(node -> new ConnectionOptions.ClusterNode(node.getHost(), node.getPort()))
                .toList();
      }
      ConnectionOptions.RetryStrategy strategy = null;
      if (retryStrategy != null) {
        strategy =
            new ConnectionOptions.RetryStrategy(
                retryStrategy.getMaxRetries(), retryStrategy.getRetryDelay());
      }
      return new ConnectionOptions(
          host,
          port,
          password,
          database,
          clientName,
          timeout,
          useSsl,
          sentinelMaster,
          sentinels,
          clusters,
          enableOfflineQueue,
          enableReadyCheck,
          maxRetriesPerRequest,
          strategy);
    }

    /** Mutable binding properties for a Redis reconnect strategy. */
    public static class RetryStrategyProperties {
      @Min(0)
      private int maxRetries = 0;

      @NotNull private Duration retryDelay = Duration.ofSeconds(1);

      public int getMaxRetries() {
        return maxRetries;
      }

      public void setMaxRetries(int maxRetries) {
        this.maxRetries = maxRetries;
      }

      public Duration getRetryDelay() {
        return retryDelay;
      }

      public void setRetryDelay(Duration retryDelay) {
        this.retryDelay = retryDelay;
      }
    }

    /** Mutable binding properties for a Redis Sentinel node. */
    public static class SentinelNodeProperties {
      private String host = "localhost";
      private int port = 26379;

      public String getHost() {
        return host;
      }

      public void setHost(String host) {
        this.host = host;
      }

      public int getPort() {
        return port;
      }

      public void setPort(int port) {
        this.port = port;
      }
    }

    /** Mutable binding properties for a Redis Cluster node. */
    public static class ClusterNodeProperties {
      private String host = "localhost";
      private int port = 6379;

      public String getHost() {
        return host;
      }

      public void setHost(String host) {
        this.host = host;
      }

      public int getPort() {
        return port;
      }

      public void setPort(int port) {
        this.port = port;
      }
    }
  }

  /** Rate limiter properties shared by workers and queues. */
  public static class LimiterConfig {
    @Min(0)
    private int max = 0;

    @Min(0)
    private long duration = 0;

    private String groupKey;

    public int getMax() {
      return max;
    }

    public void setMax(int max) {
      this.max = max;
    }

    public long getDuration() {
      return duration;
    }

    public void setDuration(long duration) {
      this.duration = duration;
    }

    public String getGroupKey() {
      return groupKey;
    }

    public void setGroupKey(String groupKey) {
      this.groupKey = groupKey;
    }

    /**
     * Returns whether a positive max and duration were configured.
     *
     * @return true when the limiter is active
     */
    public boolean isConfigured() {
      return max > 0 && duration > 0;
    }

    /**
     * Converts to core rate limiter options, or {@code null} when not configured.
     *
     * @return core rate limiter options or null
     */
    public RateLimiterOptions toRateLimiterOptions() {
      if (!isConfigured()) {
        return null;
      }
      return RateLimiterOptions.builder()
          .max(max)
          .duration(duration)
          .groupKey(groupKey == null || groupKey.isEmpty() ? null : groupKey)
          .build();
    }
  }

  /** Default job options applied when adding jobs through the starter factory. */
  public static class JobDefaults {
    @Min(0)
    private Integer attempts;

    @Min(0)
    private Long delay;

    private Integer priority;
    private Boolean lifo;
    private Object removeOnComplete;
    private Object removeOnFail;
    private Object backoff;

    @Min(0)
    private Integer keepLogs;

    @Min(0)
    private Integer stackTraceLimit;

    @Min(0)
    private Long sizeLimit;

    public Integer getAttempts() {
      return attempts;
    }

    public void setAttempts(Integer attempts) {
      this.attempts = attempts;
    }

    public Long getDelay() {
      return delay;
    }

    public void setDelay(Long delay) {
      this.delay = delay;
    }

    public Integer getPriority() {
      return priority;
    }

    public void setPriority(Integer priority) {
      this.priority = priority;
    }

    public Boolean getLifo() {
      return lifo;
    }

    public void setLifo(Boolean lifo) {
      this.lifo = lifo;
    }

    public Object getRemoveOnComplete() {
      return removeOnComplete;
    }

    public void setRemoveOnComplete(Object removeOnComplete) {
      this.removeOnComplete = removeOnComplete;
    }

    public Object getRemoveOnFail() {
      return removeOnFail;
    }

    public void setRemoveOnFail(Object removeOnFail) {
      this.removeOnFail = removeOnFail;
    }

    public Object getBackoff() {
      return backoff;
    }

    public void setBackoff(Object backoff) {
      this.backoff = backoff;
    }

    public Integer getKeepLogs() {
      return keepLogs;
    }

    public void setKeepLogs(Integer keepLogs) {
      this.keepLogs = keepLogs;
    }

    public Integer getStackTraceLimit() {
      return stackTraceLimit;
    }

    public void setStackTraceLimit(Integer stackTraceLimit) {
      this.stackTraceLimit = stackTraceLimit;
    }

    public Long getSizeLimit() {
      return sizeLimit;
    }

    public void setSizeLimit(Long sizeLimit) {
      this.sizeLimit = sizeLimit;
    }

    private boolean isEmpty() {
      return attempts == null
          && delay == null
          && priority == null
          && lifo == null
          && removeOnComplete == null
          && removeOnFail == null
          && backoff == null
          && keepLogs == null
          && stackTraceLimit == null
          && sizeLimit == null;
    }

    /**
     * Converts to core job options, or {@code null} when no option is set.
     *
     * @return core job options or null
     */
    public JobsOptions toJobsOptions() {
      if (isEmpty()) {
        return null;
      }
      JobsOptions.Builder builder = JobsOptions.builder();
      if (attempts != null) {
        builder.attempts(attempts);
      }
      if (delay != null) {
        builder.delay(delay);
      }
      if (priority != null) {
        builder.priority(priority);
      }
      if (lifo != null) {
        builder.lifo(lifo);
      }
      if (removeOnComplete != null) {
        builder.removeOnComplete(removeOnComplete);
      }
      if (removeOnFail != null) {
        builder.removeOnFail(removeOnFail);
      }
      if (backoff != null) {
        builder.backoff(backoff);
      }
      if (keepLogs != null) {
        builder.keepLogs(keepLogs);
      }
      if (stackTraceLimit != null) {
        builder.stackTraceLimit(stackTraceLimit);
      }
      if (sizeLimit != null) {
        builder.sizeLimit(sizeLimit);
      }
      return builder.build();
    }
  }

  /** Queue settings properties. */
  public static class QueueSettingsConfig {
    @Min(1)
    private long lockDuration = 30000;

    @Min(1)
    private long stalledInterval = 30000;

    @Min(0)
    private int maxStalledCount = 2;

    @Min(1)
    private long guardInterval = 5000;

    public long getLockDuration() {
      return lockDuration;
    }

    public void setLockDuration(long lockDuration) {
      this.lockDuration = lockDuration;
    }

    public long getStalledInterval() {
      return stalledInterval;
    }

    public void setStalledInterval(long stalledInterval) {
      this.stalledInterval = stalledInterval;
    }

    public int getMaxStalledCount() {
      return maxStalledCount;
    }

    public void setMaxStalledCount(int maxStalledCount) {
      this.maxStalledCount = maxStalledCount;
    }

    public long getGuardInterval() {
      return guardInterval;
    }

    public void setGuardInterval(long guardInterval) {
      this.guardInterval = guardInterval;
    }

    /**
     * Converts to core queue settings.
     *
     * @return queue settings
     */
    public QueueSettings toQueueSettings() {
      return QueueSettings.builder()
          .lockDuration(lockDuration)
          .stalledInterval(stalledInterval)
          .maxStalledCount(maxStalledCount)
          .guardInterval(guardInterval)
          .build();
    }
  }

  /** Per-queue configuration. */
  public static class QueueConfig {
    @Valid @NestedConfigurationProperty private JobDefaults defaultJobOptions = new JobDefaults();

    @Valid @NestedConfigurationProperty private QueueSettingsConfig settings;

    @Valid @NestedConfigurationProperty private LimiterConfig limiter;

    public JobDefaults getDefaultJobOptions() {
      return defaultJobOptions;
    }

    public void setDefaultJobOptions(JobDefaults defaultJobOptions) {
      this.defaultJobOptions = defaultJobOptions;
    }

    public QueueSettingsConfig getSettings() {
      return settings;
    }

    public void setSettings(QueueSettingsConfig settings) {
      this.settings = settings;
    }

    public LimiterConfig getLimiter() {
      return limiter;
    }

    public void setLimiter(LimiterConfig limiter) {
      this.limiter = limiter;
    }
  }

  /** Worker options shared by annotated and programmatically created workers. */
  public static class WorkerConfig {
    @Min(1)
    private int concurrency = 1;

    @Min(1)
    private long lockDuration = 30000;

    @Min(0)
    private long lockRenewalInterval = 10000;

    @Min(1)
    private long stalledInterval = 30000;

    @Min(0)
    private int maxStalledCount = 2;

    @Min(1)
    private long guardInterval = 5000;

    @Min(0)
    private long drainDelay = 5000;

    private boolean skipStalledCheck = false;
    private boolean autorun = true;

    @Min(0)
    private long maximumRateLimitDelay = 30000;

    @Valid @NestedConfigurationProperty private LimiterConfig limiter;

    public int getConcurrency() {
      return concurrency;
    }

    public void setConcurrency(int concurrency) {
      this.concurrency = concurrency;
    }

    public long getLockDuration() {
      return lockDuration;
    }

    public void setLockDuration(long lockDuration) {
      this.lockDuration = lockDuration;
    }

    public long getLockRenewalInterval() {
      return lockRenewalInterval;
    }

    public void setLockRenewalInterval(long lockRenewalInterval) {
      this.lockRenewalInterval = lockRenewalInterval;
    }

    public long getStalledInterval() {
      return stalledInterval;
    }

    public void setStalledInterval(long stalledInterval) {
      this.stalledInterval = stalledInterval;
    }

    public int getMaxStalledCount() {
      return maxStalledCount;
    }

    public void setMaxStalledCount(int maxStalledCount) {
      this.maxStalledCount = maxStalledCount;
    }

    public long getGuardInterval() {
      return guardInterval;
    }

    public void setGuardInterval(long guardInterval) {
      this.guardInterval = guardInterval;
    }

    public long getDrainDelay() {
      return drainDelay;
    }

    public void setDrainDelay(long drainDelay) {
      this.drainDelay = drainDelay;
    }

    public boolean isSkipStalledCheck() {
      return skipStalledCheck;
    }

    public void setSkipStalledCheck(boolean skipStalledCheck) {
      this.skipStalledCheck = skipStalledCheck;
    }

    public boolean isAutorun() {
      return autorun;
    }

    public void setAutorun(boolean autorun) {
      this.autorun = autorun;
    }

    public long getMaximumRateLimitDelay() {
      return maximumRateLimitDelay;
    }

    public void setMaximumRateLimitDelay(long maximumRateLimitDelay) {
      this.maximumRateLimitDelay = maximumRateLimitDelay;
    }

    public LimiterConfig getLimiter() {
      return limiter;
    }

    public void setLimiter(LimiterConfig limiter) {
      this.limiter = limiter;
    }

    /**
     * Creates a worker options builder populated from these properties.
     *
     * @param connection Redis connection options
     * @param fallbackLimiter limiter used when no worker limiter is configured
     * @return pre-populated builder
     */
    public WorkerOptions.Builder toWorkerOptionsBuilder(
        ConnectionOptions connection, RateLimiterOptions fallbackLimiter) {
      RateLimiterOptions limiterOptions =
          limiter != null && limiter.isConfigured()
              ? limiter.toRateLimiterOptions()
              : fallbackLimiter;
      return WorkerOptions.builder()
          .connection(connection)
          .concurrency(concurrency)
          .lockDuration(lockDuration)
          .lockRenewalInterval(lockRenewalInterval)
          .stalledInterval(stalledInterval)
          .maxStalledCount(maxStalledCount)
          .guardInterval(guardInterval)
          .drainDelay(drainDelay)
          .skipStalledCheck(skipStalledCheck)
          .autorun(autorun)
          .maximumRateLimitDelay(maximumRateLimitDelay)
          .limiter(limiterOptions);
    }

    /**
     * Converts to core worker options.
     *
     * @param connection Redis connection options
     * @param fallbackLimiter limiter used when no worker limiter is configured
     * @return core worker options
     */
    public WorkerOptions toWorkerOptions(
        ConnectionOptions connection, RateLimiterOptions fallbackLimiter) {
      return toWorkerOptionsBuilder(connection, fallbackLimiter).build();
    }
  }

  /** QueueEvents consumer options. */
  public static class EventsConfig {
    @Min(0)
    private long blockingTimeout = 10000;

    private boolean autorun = true;
    private String lastEventId;

    public long getBlockingTimeout() {
      return blockingTimeout;
    }

    public void setBlockingTimeout(long blockingTimeout) {
      this.blockingTimeout = blockingTimeout;
    }

    public boolean isAutorun() {
      return autorun;
    }

    public void setAutorun(boolean autorun) {
      this.autorun = autorun;
    }

    public String getLastEventId() {
      return lastEventId;
    }

    public void setLastEventId(String lastEventId) {
      this.lastEventId = lastEventId;
    }

    /**
     * Creates core QueueEvents options for a queue.
     *
     * @param queueName queue name
     * @param connection Redis connection options
     * @return core queue events options
     */
    public QueueEventsOptions toQueueEventsOptions(String queueName, ConnectionOptions connection) {
      return QueueEventsOptions.builder()
          .name(queueName)
          .connection(connection)
          .blockingTimeout(blockingTimeout)
          .autorun(autorun)
          .lastEventId(lastEventId)
          .build();
    }
  }

  /** Lifecycle and shutdown properties. */
  public static class LifecycleConfig {
    @NotNull private Duration shutdownTimeout = Duration.ofSeconds(30);
    private boolean forceOnTimeout = true;

    public Duration getShutdownTimeout() {
      return shutdownTimeout;
    }

    public void setShutdownTimeout(Duration shutdownTimeout) {
      this.shutdownTimeout = shutdownTimeout;
    }

    public boolean isForceOnTimeout() {
      return forceOnTimeout;
    }

    public void setForceOnTimeout(boolean forceOnTimeout) {
      this.forceOnTimeout = forceOnTimeout;
    }
  }
}
