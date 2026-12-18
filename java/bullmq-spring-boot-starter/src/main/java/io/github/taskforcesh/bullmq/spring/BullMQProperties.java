package io.github.taskforcesh.bullmq.spring;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.QueueSettings;
import io.github.taskforcesh.bullmq.opts.RateLimiterOptions;

/**
 * BullMQ configuration properties for Spring Boot. Supports multiple queues with individual
 * configurations.
 */
@ConfigurationProperties(prefix = "bullmq")
public class BullMQProperties {

  /** Mutable binding DTO; Spring cannot bind into the immutable core ConnectionOptions. */
  @NestedConfigurationProperty private RedisProperties redis = new RedisProperties();

  public RedisProperties getRedis() {
    return redis;
  }

  public void setRedis(RedisProperties redis) {
    this.redis = redis;
  }

  public static class RedisProperties {
    private String host = "localhost";
    private int port = 6379;
    private String password;
    private int database = 0;
    private String clientName = "bullmq-java";
    private Duration timeout = Duration.ofSeconds(5);
    private boolean useSsl = false;
    private String sentinelMaster;
    private java.util.List<io.github.taskforcesh.bullmq.opts.ConnectionOptions.SentinelNode>
        sentinelNodes;
    private java.util.List<io.github.taskforcesh.bullmq.opts.ConnectionOptions.ClusterNode>
        clusterNodes;
    private boolean enableOfflineQueue = true;
    private boolean enableReadyCheck = true;
    private int maxRetriesPerRequest = 3;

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

    public java.util.List<io.github.taskforcesh.bullmq.opts.ConnectionOptions.SentinelNode>
        getSentinelNodes() {
      return sentinelNodes;
    }

    public void setSentinelNodes(
        java.util.List<io.github.taskforcesh.bullmq.opts.ConnectionOptions.SentinelNode>
            sentinelNodes) {
      this.sentinelNodes = sentinelNodes;
    }

    public java.util.List<io.github.taskforcesh.bullmq.opts.ConnectionOptions.ClusterNode>
        getClusterNodes() {
      return clusterNodes;
    }

    public void setClusterNodes(
        java.util.List<io.github.taskforcesh.bullmq.opts.ConnectionOptions.ClusterNode>
            clusterNodes) {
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

    public io.github.taskforcesh.bullmq.opts.ConnectionOptions toConnectionOptions() {
      return new io.github.taskforcesh.bullmq.opts.ConnectionOptions(
          host,
          port,
          password,
          database,
          clientName,
          timeout,
          useSsl,
          sentinelMaster,
          sentinelNodes,
          clusterNodes,
          enableOfflineQueue,
          enableReadyCheck,
          maxRetriesPerRequest,
          null);
    }
  }

  private String prefix = "bull";

  private Map<String, QueueConfig> queues = new LinkedHashMap<>();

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

  public static class QueueConfig {
    @NestedConfigurationProperty private JobsOptions defaultJobOptions;

    @NestedConfigurationProperty private QueueSettings settings;

    @NestedConfigurationProperty private RateLimiterOptions limiter;

    private Map<String, Object> defaultJobOptionsMap = new HashMap<>();

    public JobsOptions getDefaultJobOptions() {
      return defaultJobOptions;
    }

    public void setDefaultJobOptions(JobsOptions defaultJobOptions) {
      this.defaultJobOptions = defaultJobOptions;
    }

    public QueueSettings getSettings() {
      return settings;
    }

    public void setSettings(QueueSettings settings) {
      this.settings = settings;
    }

    public RateLimiterOptions getLimiter() {
      return limiter;
    }

    public void setLimiter(RateLimiterOptions limiter) {
      this.limiter = limiter;
    }

    public Map<String, Object> getDefaultJobOptionsMap() {
      return defaultJobOptionsMap;
    }

    public void setDefaultJobOptionsMap(Map<String, Object> defaultJobOptionsMap) {
      this.defaultJobOptionsMap = defaultJobOptionsMap;
    }
  }
}
