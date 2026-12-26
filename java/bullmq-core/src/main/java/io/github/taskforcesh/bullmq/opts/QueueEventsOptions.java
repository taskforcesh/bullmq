package io.github.taskforcesh.bullmq.opts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** QueueEvents options. Matches C# QueueEventsOptions structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class QueueEventsOptions {

  @JsonProperty("name")
  public final String name;

  @JsonProperty("connection")
  public final ConnectionOptions connection;

  @JsonProperty("lastEventId")
  public final String lastEventId;

  @JsonProperty("autorun")
  public final boolean autorun;

  @JsonProperty("blockingTimeout")
  public final long blockingTimeout;

  @JsonProperty("metrics")
  public final QueueEventsMetricsOptions metrics;

  @JsonProperty("telemetry")
  public final TelemetryOptions telemetry;

  public QueueEventsOptions(
      String name,
      ConnectionOptions connection,
      String lastEventId,
      boolean autorun,
      QueueEventsMetricsOptions metrics,
      TelemetryOptions telemetry) {
    this(name, connection, lastEventId, autorun, 10000, metrics, telemetry);
  }

  public QueueEventsOptions(
      String name,
      ConnectionOptions connection,
      String lastEventId,
      boolean autorun,
      long blockingTimeout,
      QueueEventsMetricsOptions metrics,
      TelemetryOptions telemetry) {
    this.name = name;
    this.connection = connection;
    this.lastEventId = lastEventId;
    this.autorun = autorun;
    this.blockingTimeout = blockingTimeout;
    this.metrics = metrics;
    this.telemetry = telemetry;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String name;
    private ConnectionOptions connection;
    private String lastEventId;
    private boolean autorun = true;
    private long blockingTimeout = 10000;
    private QueueEventsMetricsOptions metrics;
    private TelemetryOptions telemetry;

    public Builder name(String name) {
      this.name = name;
      return this;
    }

    public Builder connection(ConnectionOptions connection) {
      this.connection = connection;
      return this;
    }

    public Builder lastEventId(String lastEventId) {
      this.lastEventId = lastEventId;
      return this;
    }

    public Builder autorun(boolean autorun) {
      this.autorun = autorun;
      return this;
    }

    public Builder blockingTimeout(long blockingTimeout) {
      this.blockingTimeout = blockingTimeout;
      return this;
    }

    public Builder metrics(QueueEventsMetricsOptions metrics) {
      this.metrics = metrics;
      return this;
    }

    public Builder telemetry(TelemetryOptions telemetry) {
      this.telemetry = telemetry;
      return this;
    }

    public QueueEventsOptions build() {
      return new QueueEventsOptions(
          name, connection, lastEventId, autorun, blockingTimeout, metrics, telemetry);
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static final class QueueEventsMetricsOptions {
    @JsonProperty("enabled")
    public final boolean enabled;

    public QueueEventsMetricsOptions(boolean enabled) {
      this.enabled = enabled;
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static final class TelemetryOptions {
    @JsonProperty("enabled")
    public final boolean enabled;

    @JsonProperty("metadata")
    public final String metadata;

    public TelemetryOptions(boolean enabled, String metadata) {
      this.enabled = enabled;
      this.metadata = metadata;
    }
  }
}
