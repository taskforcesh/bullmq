package io.github.taskforcesh.bullmq.opts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Base queue options. Matches C# QueueBaseOptions structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class QueueBaseOptions {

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

  public QueueBaseOptions(
      String name,
      String prefix,
      ConnectionOptions connection,
      JobsOptions defaultJobOptions,
      QueueSettings settings) {
    this.name = name;
    this.prefix = prefix;
    this.connection = connection;
    this.defaultJobOptions = defaultJobOptions;
    this.settings = settings;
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

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String name;
    private String prefix = "bull";
    private ConnectionOptions connection;
    private JobsOptions defaultJobOptions;
    private QueueSettings settings;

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

    public QueueBaseOptions build() {
      return new QueueBaseOptions(name, prefix, connection, defaultJobOptions, settings);
    }
  }
}
