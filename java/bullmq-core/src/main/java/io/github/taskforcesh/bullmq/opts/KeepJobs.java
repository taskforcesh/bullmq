package io.github.taskforcesh.bullmq.opts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** KeepJobs options for removeOnComplete/removeOnFail. Matches C# KeepJobs structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class KeepJobs {

  @JsonProperty("count")
  public final Integer count;

  @JsonProperty("age")
  public final Long age;

  @JsonProperty("limit")
  public final Integer limit;

  private KeepJobs(Integer count, Long age, Integer limit) {
    this.count = count;
    this.age = age;
    this.limit = limit;
  }

  public static KeepJobs count(int count) {
    return new KeepJobs(count, null, null);
  }

  public static KeepJobs age(long age) {
    return new KeepJobs(null, age, null);
  }

  public static KeepJobs ageAndCount(long age, int count) {
    return new KeepJobs(count, age, null);
  }

  public static KeepJobs ageCountAndLimit(long age, int count, int limit) {
    return new KeepJobs(count, age, limit);
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private Integer count;
    private Long age;
    private Integer limit;

    public Builder count(Integer count) {
      this.count = count;
      return this;
    }

    public Builder age(Long age) {
      this.age = age;
      return this;
    }

    public Builder limit(Integer limit) {
      this.limit = limit;
      return this;
    }

    public KeepJobs build() {
      return new KeepJobs(count, age, limit);
    }
  }

  public boolean hasCount() {
    return count != null;
  }

  public boolean hasAge() {
    return age != null;
  }

  public boolean hasLimit() {
    return limit != null;
  }

  @Override
  public String toString() {
    return "KeepJobs{" + "count=" + count + ", age=" + age + ", limit=" + limit + '}';
  }
}
