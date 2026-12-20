package io.github.taskforcesh.bullmq.opts;

import java.io.IOException;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/**
 * Repeat options for job schedulers. Matches C# RepeatOptions structure exactly. Supports cron
 * expressions and fixed intervals.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class RepeatOptions {

  @JsonProperty("every")
  private final Long every;

  @JsonProperty("cron")
  private final String cron;

  @JsonProperty("tz")
  private final String tz;

  @JsonProperty("limit")
  private final Integer limit;

  @JsonProperty("startDate")
  private final Long startDate;

  @JsonProperty("endDate")
  private final Long endDate;

  @JsonProperty("immediately")
  private final Boolean immediately;

  @JsonProperty("offset")
  private final Long offset;

  private RepeatOptions(Builder builder) {
    this.every = builder.every;
    this.cron = builder.cron;
    this.tz = builder.tz;
    this.limit = builder.limit;
    this.startDate = builder.startDate;
    this.endDate = builder.endDate;
    this.immediately = builder.immediately;
    this.offset = builder.offset;
  }

  private RepeatOptions(
      Long every,
      String cron,
      String tz,
      Integer limit,
      Long startDate,
      Long endDate,
      Boolean immediately,
      Long offset) {
    this.every = every;
    this.cron = cron;
    this.tz = tz;
    this.limit = limit;
    this.startDate = startDate;
    this.endDate = endDate;
    this.immediately = immediately;
    this.offset = offset;
  }

  /**
   * Jackson creator so {@link #fromJson(String)} can reconstruct instances produced by {@link
   * #toJson()}. The primary constructor takes a {@link Builder}, which Jackson cannot use.
   */
  @com.fasterxml.jackson.annotation.JsonCreator
  static RepeatOptions fromJsonFields(
      @JsonProperty("every") Long every,
      @JsonProperty("cron") String cron,
      @JsonProperty("tz") String tz,
      @JsonProperty("limit") Integer limit,
      @JsonProperty("startDate") Long startDate,
      @JsonProperty("endDate") Long endDate,
      @JsonProperty("immediately") Boolean immediately,
      @JsonProperty("offset") Long offset) {
    return new RepeatOptions(every, cron, tz, limit, startDate, endDate, immediately, offset);
  }

  public Long getEvery() {
    return every;
  }

  public String getCron() {
    return cron;
  }

  public String getTz() {
    return tz;
  }

  public Integer getLimit() {
    return limit;
  }

  public Long getStartDate() {
    return startDate;
  }

  public Long getEndDate() {
    return endDate;
  }

  public Boolean getImmediately() {
    return immediately;
  }

  public Long getOffset() {
    return offset;
  }

  /** Converts to JSON string for storage in Redis. */
  public String toJson() {
    try {
      return OBJECT_MAPPER.writeValueAsString(this);
    } catch (IOException e) {
      throw new IllegalStateException("Failed to serialize RepeatOptions", e);
    }
  }

  /** Parses RepeatOptions from JSON string. */
  public static RepeatOptions fromJson(String json) {
    try {
      return OBJECT_MAPPER.readValue(json, RepeatOptions.class);
    } catch (IOException e) {
      throw new IllegalArgumentException("Failed to parse RepeatOptions from JSON: " + json, e);
    }
  }

  /** Creates a repeat options for fixed interval (every N milliseconds). */
  public static RepeatOptions every(long everyMs) {
    return builder().every(everyMs).build();
  }

  /** Creates a repeat options for cron expression. */
  public static RepeatOptions cron(String cronExpression) {
    return builder().cron(cronExpression).build();
  }

  /** Creates a builder for RepeatOptions. */
  public static Builder builder() {
    return new Builder();
  }

  public static final class Builder {
    private Long every;
    private String cron;
    private String tz;
    private Integer limit;
    private Long startDate;
    private Long endDate;
    private Boolean immediately;
    private Long offset;

    private Builder() {}

    public Builder every(long everyMs) {
      this.every = everyMs;
      return this;
    }

    public Builder cron(String cronExpression) {
      this.cron = cronExpression;
      return this;
    }

    public Builder tz(String timezone) {
      this.tz = timezone;
      return this;
    }

    public Builder limit(int limit) {
      this.limit = limit;
      return this;
    }

    public Builder startDate(long startDateMs) {
      this.startDate = startDateMs;
      return this;
    }

    public Builder endDate(long endDateMs) {
      this.endDate = endDateMs;
      return this;
    }

    public Builder immediately(Boolean immediately) {
      this.immediately = immediately;
      return this;
    }

    public Builder offset(Long offsetMs) {
      this.offset = offsetMs;
      return this;
    }

    public RepeatOptions build() {
      return new RepeatOptions(this);
    }
  }

  private static final ObjectMapper OBJECT_MAPPER =
      new ObjectMapper()
          .configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false)
          .setSerializationInclusion(JsonInclude.Include.NON_NULL);

  @Override
  public String toString() {
    return "RepeatOptions{"
        + "every="
        + every
        + ", cron='"
        + cron
        + '\''
        + ", tz='"
        + tz
        + '\''
        + ", limit="
        + limit
        + ", startDate="
        + startDate
        + ", endDate="
        + endDate
        + ", immediately="
        + immediately
        + ", offset="
        + offset
        + '}';
  }
}
