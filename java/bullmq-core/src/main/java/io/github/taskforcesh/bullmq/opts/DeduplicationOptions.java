package io.github.taskforcesh.bullmq.opts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Deduplication options. Matches C# DeduplicationOptions structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class DeduplicationOptions {

  @JsonProperty("id")
  public final String id;

  @JsonProperty("ttl")
  public final Long ttl;

  @JsonProperty("extend")
  public final Boolean extend;

  @JsonProperty("replace")
  public final Boolean replace;

  @JsonProperty("reschedule")
  public final Boolean reschedule;

  @JsonProperty("keepLastIfActive")
  public final Boolean keepLastIfActive;

  public DeduplicationOptions(
      String id,
      Long ttl,
      Boolean extend,
      Boolean replace,
      Boolean reschedule,
      Boolean keepLastIfActive) {
    this.id = id;
    this.ttl = ttl;
    this.extend = extend;
    this.replace = replace;
    this.reschedule = reschedule;
    this.keepLastIfActive = keepLastIfActive;
  }

  public String id() {
    return id;
  }

  public Long ttl() {
    return ttl;
  }

  public Boolean extend() {
    return extend;
  }

  public Boolean replace() {
    return replace;
  }

  public Boolean reschedule() {
    return reschedule;
  }

  public Boolean keepLastIfActive() {
    return keepLastIfActive;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String id;
    private Long ttl;
    private Boolean extend;
    private Boolean replace;
    private Boolean reschedule;
    private Boolean keepLastIfActive;

    public Builder id(String id) {
      this.id = id;
      return this;
    }

    public Builder ttl(Long ttl) {
      this.ttl = ttl;
      return this;
    }

    public Builder extend(Boolean extend) {
      this.extend = extend;
      return this;
    }

    public Builder replace(Boolean replace) {
      this.replace = replace;
      return this;
    }

    public Builder reschedule(Boolean reschedule) {
      this.reschedule = reschedule;
      return this;
    }

    public Builder keepLastIfActive(Boolean keepLastIfActive) {
      this.keepLastIfActive = keepLastIfActive;
      return this;
    }

    public DeduplicationOptions build() {
      return new DeduplicationOptions(id, ttl, extend, replace, reschedule, keepLastIfActive);
    }
  }
}
