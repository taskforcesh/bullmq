package io.github.taskforcesh.bullmq.opts;

import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Redis connection options. Matches C# ConnectionOptions structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class ConnectionOptions {

  @JsonProperty("host")
  public final String host;

  @JsonProperty("port")
  public final int port;

  @JsonProperty("password")
  public final String password;

  @JsonProperty("database")
  public final int database;

  @JsonProperty("clientName")
  public final String clientName;

  @JsonProperty("timeout")
  public final Duration timeout;

  @JsonProperty("useSsl")
  public final boolean useSsl;

  @JsonProperty("sentinelMaster")
  public final String sentinelMaster;

  @JsonProperty("sentinelNodes")
  public final List<SentinelNode> sentinelNodes;

  @JsonProperty("clusterNodes")
  public final List<ClusterNode> clusterNodes;

  @JsonProperty("enableOfflineQueue")
  public final boolean enableOfflineQueue;

  @JsonProperty("enableReadyCheck")
  public final boolean enableReadyCheck;

  @JsonProperty("maxRetriesPerRequest")
  public final int maxRetriesPerRequest;

  @JsonProperty("retryStrategy")
  public final RetryStrategy retryStrategy;

  public ConnectionOptions(
      String host,
      int port,
      String password,
      int database,
      String clientName,
      Duration timeout,
      boolean useSsl,
      String sentinelMaster,
      List<SentinelNode> sentinelNodes,
      List<ClusterNode> clusterNodes,
      boolean enableOfflineQueue,
      boolean enableReadyCheck,
      int maxRetriesPerRequest,
      RetryStrategy retryStrategy) {
    this.host = host;
    this.port = port;
    this.password = password;
    this.database = database;
    this.clientName = clientName;
    this.timeout = timeout;
    this.useSsl = useSsl;
    this.sentinelMaster = sentinelMaster;
    this.sentinelNodes = sentinelNodes;
    this.clusterNodes = clusterNodes;
    this.enableOfflineQueue = enableOfflineQueue;
    this.enableReadyCheck = enableReadyCheck;
    this.maxRetriesPerRequest = maxRetriesPerRequest;
    this.retryStrategy = retryStrategy;
  }

  public String getHost() {
    return host;
  }

  public int getPort() {
    return port;
  }

  public String getPassword() {
    return password;
  }

  public int getDatabase() {
    return database;
  }

  public String getClientName() {
    return clientName;
  }

  public Duration getTimeout() {
    return timeout;
  }

  public boolean isUseSsl() {
    return useSsl;
  }

  public String getSentinelMaster() {
    return sentinelMaster;
  }

  public List<SentinelNode> getSentinelNodes() {
    return sentinelNodes;
  }

  public List<ClusterNode> getClusterNodes() {
    return clusterNodes;
  }

  public boolean isEnableOfflineQueue() {
    return enableOfflineQueue;
  }

  public boolean isEnableReadyCheck() {
    return enableReadyCheck;
  }

  public int getMaxRetriesPerRequest() {
    return maxRetriesPerRequest;
  }

  public RetryStrategy getRetryStrategy() {
    return retryStrategy;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String host = "localhost";
    private int port = 6379;
    private String password = null;
    private int database = 0;
    private String clientName = "bullmq-java";
    private Duration timeout = Duration.ofSeconds(5);
    private boolean useSsl = false;
    private String sentinelMaster = null;
    private List<SentinelNode> sentinelNodes = List.of();
    private List<ClusterNode> clusterNodes = List.of();
    private boolean enableOfflineQueue = true;
    private boolean enableReadyCheck = true;
    private int maxRetriesPerRequest = 3;
    private RetryStrategy retryStrategy = null;

    public Builder host(String host) {
      this.host = host;
      return this;
    }

    public Builder port(int port) {
      this.port = port;
      return this;
    }

    public Builder password(String password) {
      this.password = password;
      return this;
    }

    public Builder database(int database) {
      this.database = database;
      return this;
    }

    public Builder clientName(String clientName) {
      this.clientName = clientName;
      return this;
    }

    public Builder timeout(Duration timeout) {
      this.timeout = timeout;
      return this;
    }

    public Builder useSsl(boolean useSsl) {
      this.useSsl = useSsl;
      return this;
    }

    public Builder sentinelMaster(String sentinelMaster) {
      this.sentinelMaster = sentinelMaster;
      return this;
    }

    public Builder sentinelNodes(List<SentinelNode> sentinelNodes) {
      this.sentinelNodes = sentinelNodes;
      return this;
    }

    public Builder clusterNodes(List<ClusterNode> clusterNodes) {
      this.clusterNodes = clusterNodes;
      return this;
    }

    public Builder enableOfflineQueue(boolean enableOfflineQueue) {
      this.enableOfflineQueue = enableOfflineQueue;
      return this;
    }

    public Builder enableReadyCheck(boolean enableReadyCheck) {
      this.enableReadyCheck = enableReadyCheck;
      return this;
    }

    public Builder maxRetriesPerRequest(int maxRetriesPerRequest) {
      this.maxRetriesPerRequest = maxRetriesPerRequest;
      return this;
    }

    public Builder retryStrategy(RetryStrategy retryStrategy) {
      this.retryStrategy = retryStrategy;
      return this;
    }

    public ConnectionOptions build() {
      return new ConnectionOptions(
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
          retryStrategy);
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static final class SentinelNode {
    @JsonProperty("host")
    public final String host;

    @JsonProperty("port")
    public final int port;

    public SentinelNode(String host, int port) {
      this.host = host;
      this.port = port;
    }

    public String getHost() {
      return host;
    }

    public int getPort() {
      return port;
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static final class ClusterNode {
    @JsonProperty("host")
    public final String host;

    @JsonProperty("port")
    public final int port;

    public ClusterNode(String host, int port) {
      this.host = host;
      this.port = port;
    }

    public String getHost() {
      return host;
    }

    public int getPort() {
      return port;
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static final class RetryStrategy {
    @JsonProperty("maxRetries")
    public final int maxRetries;

    @JsonProperty("retryDelay")
    public final Duration retryDelay;

    public RetryStrategy(int maxRetries, Duration retryDelay) {
      this.maxRetries = maxRetries;
      this.retryDelay = retryDelay;
    }
  }
}
