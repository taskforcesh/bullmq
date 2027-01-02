package io.github.taskforcesh.bullmq.model;

/** Options for recursive flow retrieval. Mirrors the C# {@code GetFlowOptions} structure. */
public final class GetFlowOptions {

  private final String id;
  private final String queueName;
  private final String prefix;
  private final int depth;
  private final int maxChildren;

  public GetFlowOptions(String id, String queueName, String prefix, int depth, int maxChildren) {
    this.id = id;
    this.queueName = queueName;
    this.prefix = prefix;
    this.depth = depth;
    this.maxChildren = maxChildren;
  }

  public GetFlowOptions(String id, String queueName, String prefix) {
    this(id, queueName, prefix, 10, 20);
  }

  public GetFlowOptions(String id, String queueName) {
    this(id, queueName, null, 10, 20);
  }

  public String getId() {
    return id;
  }

  public String getQueueName() {
    return queueName;
  }

  public String getPrefix() {
    return prefix;
  }

  public int getDepth() {
    return depth;
  }

  public int getMaxChildren() {
    return maxChildren;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static final class Builder {
    private String id;
    private String queueName;
    private String prefix;
    private int depth = 10;
    private int maxChildren = 20;

    public Builder id(String id) {
      this.id = id;
      return this;
    }

    public Builder queueName(String queueName) {
      this.queueName = queueName;
      return this;
    }

    public Builder prefix(String prefix) {
      this.prefix = prefix;
      return this;
    }

    public Builder depth(int depth) {
      this.depth = depth;
      return this;
    }

    public Builder maxChildren(int maxChildren) {
      this.maxChildren = maxChildren;
      return this;
    }

    public GetFlowOptions build() {
      return new GetFlowOptions(id, queueName, prefix, depth, maxChildren);
    }
  }
}
