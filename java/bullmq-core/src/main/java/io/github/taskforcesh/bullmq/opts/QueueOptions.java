package io.github.taskforcesh.bullmq.opts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Queue options. Matches C# QueueOptions structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class QueueOptions {

  @JsonProperty("name")
  public final String name;

  @JsonProperty("prefix")
  public final String prefix;

  @JsonProperty("connection")
  public final ConnectionOptions connection;

  @JsonProperty("defaultJobOptions")
  public final JobsOptions defaultJobOptions;

  @JsonProperty("settings")
  public final QueueSettings settings;

  @JsonProperty("limiter")
  public final RateLimiterOptions limiter;

  public QueueOptions(
      String name,
      String prefix,
      ConnectionOptions connection,
      JobsOptions defaultJobOptions,
      QueueSettings settings,
      RateLimiterOptions limiter) {
    this.name = name;
    this.prefix = prefix;
    this.connection = connection;
    this.defaultJobOptions = defaultJobOptions;
    this.settings = settings;
    this.limiter = limiter;
  }

  public String getName() {
    return name;
  }

  public String getPrefix() {
    return prefix;
  }

  public ConnectionOptions getConnection() {
    return connection;
  }

  public JobsOptions getDefaultJobOptions() {
    return defaultJobOptions;
  }

  public QueueSettings getSettings() {
    return settings;
  }

  public RateLimiterOptions getLimiter() {
    return limiter;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String name;
    private String prefix = "bull";
    private ConnectionOptions connection;
    private JobsOptions defaultJobOptions;
    private QueueSettings settings;
    private RateLimiterOptions limiter;

    public Builder name(String name) {
      this.name = name;
      return this;
    }

    public Builder prefix(String prefix) {
      this.prefix = prefix;
      return this;
    }

    public Builder connection(ConnectionOptions connection) {
      this.connection = connection;
      return this;
    }

    public Builder defaultJobOptions(JobsOptions defaultJobOptions) {
      this.defaultJobOptions = defaultJobOptions;
      return this;
    }

    public Builder settings(QueueSettings settings) {
      this.settings = settings;
      return this;
    }

    public Builder limiter(RateLimiterOptions limiter) {
      this.limiter = limiter;
      return this;
    }

    public QueueOptions build() {
      return new QueueOptions(name, prefix, connection, defaultJobOptions, settings, limiter);
    }
  }
}
