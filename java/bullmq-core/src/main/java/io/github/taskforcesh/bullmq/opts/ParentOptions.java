package io.github.taskforcesh.bullmq.opts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Parent job options. Matches C# ParentOptions structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class ParentOptions {

  @JsonProperty("id")
  public final String id;

  @JsonProperty("queue")
  public final String queue;

  @JsonProperty("failParentOnFailure")
  public final Boolean failParentOnFailure;

  @JsonProperty("continueParentOnFailure")
  public final Boolean continueParentOnFailure;

  @JsonProperty("ignoreDependencyOnFailure")
  public final Boolean ignoreDependencyOnFailure;

  @JsonProperty("removeDependencyOnFailure")
  public final Boolean removeDependencyOnFailure;

  public ParentOptions(
      String id,
      String queue,
      Boolean failParentOnFailure,
      Boolean continueParentOnFailure,
      Boolean ignoreDependencyOnFailure,
      Boolean removeDependencyOnFailure) {
    this.id = id;
    this.queue = queue;
    this.failParentOnFailure = failParentOnFailure;
    this.continueParentOnFailure = continueParentOnFailure;
    this.ignoreDependencyOnFailure = ignoreDependencyOnFailure;
    this.removeDependencyOnFailure = removeDependencyOnFailure;
  }

  public String id() {
    return id;
  }

  public String queue() {
    return queue;
  }

  public Boolean failParentOnFailure() {
    return failParentOnFailure;
  }

  public Boolean continueParentOnFailure() {
    return continueParentOnFailure;
  }

  public Boolean ignoreDependencyOnFailure() {
    return ignoreDependencyOnFailure;
  }

  public Boolean removeDependencyOnFailure() {
    return removeDependencyOnFailure;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String id;
    private String queue;
    private Boolean failParentOnFailure = false;
    private Boolean continueParentOnFailure = false;
    private Boolean ignoreDependencyOnFailure = false;
    private Boolean removeDependencyOnFailure = false;

    public Builder id(String id) {
      this.id = id;
      return this;
    }

    public Builder queue(String queue) {
      this.queue = queue;
      return this;
    }

    public Builder failParentOnFailure(Boolean failParentOnFailure) {
      this.failParentOnFailure = failParentOnFailure;
      return this;
    }

    public Builder continueParentOnFailure(Boolean continueParentOnFailure) {
      this.continueParentOnFailure = continueParentOnFailure;
      return this;
    }

    public Builder ignoreDependencyOnFailure(Boolean ignoreDependencyOnFailure) {
      this.ignoreDependencyOnFailure = ignoreDependencyOnFailure;
      return this;
    }

    public Builder removeDependencyOnFailure(Boolean removeDependencyOnFailure) {
      this.removeDependencyOnFailure = removeDependencyOnFailure;
      return this;
    }

    public ParentOptions build() {
      return new ParentOptions(
          id,
          queue,
          failParentOnFailure,
          continueParentOnFailure,
          ignoreDependencyOnFailure,
          removeDependencyOnFailure);
    }
  }
}
