package io.github.taskforcesh.bullmq.opts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Worker options. Matches C# WorkerOptions structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class WorkerOptions {

  @JsonProperty("name")
  public final String name;

  @JsonProperty("connection")
  public final ConnectionOptions connection;

  @JsonProperty("concurrency")
  public final int concurrency;

  @JsonProperty("limiter")
  public final RateLimiterOptions limiter;

  @JsonProperty("lockDuration")
  public final long lockDuration;

  @JsonProperty("stalledInterval")
  public final long stalledInterval;

  @JsonProperty("maxStalledCount")
  public final int maxStalledCount;

  @JsonProperty("guardInterval")
  public final long guardInterval;

  @JsonProperty("drainDelay")
  public final long drainDelay;

  @JsonProperty("skipStalledCheck")
  public final boolean skipStalledCheck;

  @JsonProperty("autorun")
  public final boolean autorun;

  @JsonProperty("lockRenewalInterval")
  public final long lockRenewalInterval;

  @JsonProperty("maximumRateLimitDelay")
  public final long maximumRateLimitDelay;

  @JsonProperty("metrics")
  public final WorkerMetricsOptions metrics;

  @JsonProperty("telemetry")
  public final TelemetryOptions telemetry;

  /** Strategy used for jobs whose backoff type is not a built-in strategy. */
  @com.fasterxml.jackson.annotation.JsonIgnore
  public final io.github.taskforcesh.bullmq.BackoffStrategy backoffStrategy;

  public WorkerOptions(
      String name,
      ConnectionOptions connection,
      int concurrency,
      RateLimiterOptions limiter,
      long lockDuration,
      long stalledInterval,
      int maxStalledCount,
      long guardInterval,
      long drainDelay,
      boolean skipStalledCheck,
      boolean autorun,
      long lockRenewalInterval,
      WorkerMetricsOptions metrics,
      TelemetryOptions telemetry) {
    this(
        name,
        connection,
        concurrency,
        limiter,
        lockDuration,
        stalledInterval,
        maxStalledCount,
        guardInterval,
        drainDelay,
        skipStalledCheck,
        autorun,
        lockRenewalInterval,
        metrics,
        telemetry,
        null);
  }

  public WorkerOptions(
      String name,
      ConnectionOptions connection,
      int concurrency,
      RateLimiterOptions limiter,
      long lockDuration,
      long stalledInterval,
      int maxStalledCount,
      long guardInterval,
      long drainDelay,
      boolean skipStalledCheck,
      boolean autorun,
      long lockRenewalInterval,
      WorkerMetricsOptions metrics,
      TelemetryOptions telemetry,
      io.github.taskforcesh.bullmq.BackoffStrategy backoffStrategy) {
    this(
        name,
        connection,
        concurrency,
        limiter,
        lockDuration,
        stalledInterval,
        maxStalledCount,
        guardInterval,
        drainDelay,
        skipStalledCheck,
        autorun,
        lockRenewalInterval,
        30000,
        metrics,
        telemetry,
        backoffStrategy);
  }

  public WorkerOptions(
      String name,
      ConnectionOptions connection,
      int concurrency,
      RateLimiterOptions limiter,
      long lockDuration,
      long stalledInterval,
      int maxStalledCount,
      long guardInterval,
      long drainDelay,
      boolean skipStalledCheck,
      boolean autorun,
      long lockRenewalInterval,
      long maximumRateLimitDelay,
      WorkerMetricsOptions metrics,
      TelemetryOptions telemetry,
      io.github.taskforcesh.bullmq.BackoffStrategy backoffStrategy) {
    this.name = name;
    this.connection = connection;
    this.concurrency = concurrency;
    this.limiter = limiter;
    this.lockDuration = lockDuration;
    this.stalledInterval = stalledInterval;
    this.maxStalledCount = maxStalledCount;
    this.guardInterval = guardInterval;
    this.drainDelay = drainDelay;
    this.skipStalledCheck = skipStalledCheck;
    this.autorun = autorun;
    this.lockRenewalInterval = lockRenewalInterval;
    this.maximumRateLimitDelay = maximumRateLimitDelay;
    this.metrics = metrics;
    this.telemetry = telemetry;
    this.backoffStrategy = backoffStrategy;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String name;
    private ConnectionOptions connection;
    private int concurrency = 1;
    private RateLimiterOptions limiter;
    private long lockDuration = 30000;
    private long stalledInterval = 30000;
    private int maxStalledCount = 2;
    private long guardInterval = 5000;
    private long drainDelay = 5000;
    private boolean skipStalledCheck = false;
    private boolean autorun = true;
    private long lockRenewalInterval = 10000;
    private long maximumRateLimitDelay = 30000;
    private WorkerMetricsOptions metrics;
    private TelemetryOptions telemetry;
    private io.github.taskforcesh.bullmq.BackoffStrategy backoffStrategy;

    public Builder name(String name) {
      this.name = name;
      return this;
    }

    public Builder connection(ConnectionOptions connection) {
      this.connection = connection;
      return this;
    }

    public Builder concurrency(int concurrency) {
      this.concurrency = concurrency;
      return this;
    }

    public Builder limiter(RateLimiterOptions limiter) {
      this.limiter = limiter;
      return this;
    }

    public Builder lockDuration(long lockDuration) {
      this.lockDuration = lockDuration;
      return this;
    }

    public Builder stalledInterval(long stalledInterval) {
      this.stalledInterval = stalledInterval;
      return this;
    }

    public Builder maxStalledCount(int maxStalledCount) {
      this.maxStalledCount = maxStalledCount;
      return this;
    }

    public Builder guardInterval(long guardInterval) {
      this.guardInterval = guardInterval;
      return this;
    }

    public Builder drainDelay(long drainDelay) {
      this.drainDelay = drainDelay;
      return this;
    }

    public Builder skipStalledCheck(boolean skipStalledCheck) {
      this.skipStalledCheck = skipStalledCheck;
      return this;
    }

    public Builder autorun(boolean autorun) {
      this.autorun = autorun;
      return this;
    }

    public Builder lockRenewalInterval(long lockRenewalInterval) {
      this.lockRenewalInterval = lockRenewalInterval;
      return this;
    }

    public Builder maximumRateLimitDelay(long maximumRateLimitDelay) {
      this.maximumRateLimitDelay = maximumRateLimitDelay;
      return this;
    }

    public Builder metrics(WorkerMetricsOptions metrics) {
      this.metrics = metrics;
      return this;
    }

    public Builder telemetry(TelemetryOptions telemetry) {
      this.telemetry = telemetry;
      return this;
    }

    public Builder backoffStrategy(io.github.taskforcesh.bullmq.BackoffStrategy backoffStrategy) {
      this.backoffStrategy = backoffStrategy;
      return this;
    }

    public WorkerOptions build() {
      return new WorkerOptions(
          name,
          connection,
          concurrency,
          limiter,
          lockDuration,
          stalledInterval,
          maxStalledCount,
          guardInterval,
          drainDelay,
          skipStalledCheck,
          autorun,
          lockRenewalInterval,
          maximumRateLimitDelay,
          metrics,
          telemetry,
          backoffStrategy);
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static final class WorkerMetricsOptions {
    @JsonProperty("enabled")
    public final boolean enabled;

    @JsonProperty("maxDataPoints")
    public final int maxDataPoints;

    public WorkerMetricsOptions(boolean enabled, int maxDataPoints) {
      this.enabled = enabled;
      this.maxDataPoints = maxDataPoints;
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
