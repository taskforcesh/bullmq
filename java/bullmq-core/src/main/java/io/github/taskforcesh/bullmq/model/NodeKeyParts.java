package io.github.taskforcesh.bullmq.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Node key parts for relayer. Matches C# NodeKeyParts structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class NodeKeyParts {

  @JsonProperty("prefix")
  public final String prefix;

  @JsonProperty("name")
  public final String name;

  @JsonProperty("id")
  public final String id;

  public NodeKeyParts(String prefix, String name, String id) {
    this.prefix = prefix;
    this.name = name;
    this.id = id;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String prefix;
    private String name;
    private String id;

    public Builder prefix(String prefix) {
      this.prefix = prefix;
      return this;
    }

    public Builder name(String name) {
      this.name = name;
      return this;
    }

    public Builder id(String id) {
      this.id = id;
      return this;
    }

    public NodeKeyParts build() {
      return new NodeKeyParts(prefix, name, id);
    }
  }

  @Override
  public String toString() {
    return "NodeKeyParts{"
        + "prefix='"
        + prefix
        + '\''
        + ", name='"
        + name
        + '\''
        + ", id='"
        + id
        + '\''
        + '}';
  }
}
