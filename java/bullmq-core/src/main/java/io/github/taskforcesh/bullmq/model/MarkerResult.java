package io.github.taskforcesh.bullmq.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Result of a BZPOPMIN operation on the marker key. Matches C# MarkerResult structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class MarkerResult {

  @JsonProperty("member")
  public final String member;

  @JsonProperty("score")
  public final double score;

  public MarkerResult(String member, double score) {
    this.member = member;
    this.score = score;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String member;
    private double score;

    public Builder member(String member) {
      this.member = member;
      return this;
    }

    public Builder score(double score) {
      this.score = score;
      return this;
    }

    public MarkerResult build() {
      return new MarkerResult(member, score);
    }
  }

  @Override
  public String toString() {
    return "MarkerResult{" + "member='" + member + '\'' + ", score=" + score + '}';
  }
}
