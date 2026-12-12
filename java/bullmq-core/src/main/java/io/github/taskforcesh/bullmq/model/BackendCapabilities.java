package io.github.taskforcesh.bullmq.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Backend capabilities. Matches C# BackendCapabilities structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class BackendCapabilities {

  @JsonProperty("scripts")
  public final boolean scripts;

  @JsonProperty("lua5.2")
  public final boolean lua52;

  @JsonProperty("cluster")
  public final boolean cluster;

  @JsonProperty("streams")
  public final boolean streams;

  @JsonProperty("functions")
  public final boolean functions;

  public BackendCapabilities(
      boolean scripts, boolean lua52, boolean cluster, boolean streams, boolean functions) {
    this.scripts = scripts;
    this.lua52 = lua52;
    this.cluster = cluster;
    this.streams = streams;
    this.functions = functions;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private boolean scripts = true;
    private boolean lua52 = true;
    private boolean cluster = false;
    private boolean streams = true;
    private boolean functions = false;

    public Builder scripts(boolean scripts) {
      this.scripts = scripts;
      return this;
    }

    public Builder lua52(boolean lua52) {
      this.lua52 = lua52;
      return this;
    }

    public Builder cluster(boolean cluster) {
      this.cluster = cluster;
      return this;
    }

    public Builder streams(boolean streams) {
      this.streams = streams;
      return this;
    }

    public Builder functions(boolean functions) {
      this.functions = functions;
      return this;
    }

    public BackendCapabilities build() {
      return new BackendCapabilities(scripts, lua52, cluster, streams, functions);
    }
  }

  @Override
  public String toString() {
    return "BackendCapabilities{"
        + "scripts="
        + scripts
        + ", lua52="
        + lua52
        + ", cluster="
        + cluster
        + ", streams="
        + streams
        + ", functions="
        + functions
        + '}';
  }
}
