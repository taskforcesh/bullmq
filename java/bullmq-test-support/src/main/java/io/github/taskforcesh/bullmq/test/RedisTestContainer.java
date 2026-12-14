package io.github.taskforcesh.bullmq.test;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Testcontainer for Redis with AOF persistence enabled. Uses redis:7.2-alpine with --appendonly yes
 * for durability.
 */
public class RedisTestContainer extends GenericContainer<RedisTestContainer> {

  private static final String REDIS_IMAGE = "redis:7.2-alpine";
  private static final int REDIS_PORT = 6379;

  /** Creates a new RedisTestContainer with default configuration. */
  public RedisTestContainer() {
    this(DockerImageName.parse(REDIS_IMAGE));
  }

  /**
   * Creates a new RedisTestContainer with a custom Docker image name.
   *
   * @param dockerImageName the Docker image name to use
   */
  public RedisTestContainer(DockerImageName dockerImageName) {
    super(dockerImageName);
    initialize();
  }

  /**
   * Creates a new RedisTestContainer with a custom image name string.
   *
   * @param imageName the Docker image name string (e.g., "redis:7.2-alpine")
   */
  public RedisTestContainer(String imageName) {
    this(DockerImageName.parse(imageName));
  }

  private void initialize() {
    withExposedPorts(REDIS_PORT);
    withCommand("redis-server", "--appendonly", "yes");
    waitingFor(Wait.forListeningPort());
    withReuse(true);
  }

  /**
   * Gets the Redis host address.
   *
   * @return the host address
   */
  public String getRedisHost() {
    return getHost();
  }

  /**
   * Gets the mapped Redis port.
   *
   * @return the mapped port
   */
  public int getRedisPort() {
    return getMappedPort(REDIS_PORT);
  }

  /**
   * Gets the Redis URI for connection.
   *
   * @return the Redis URI (e.g., redis://localhost:6379)
   */
  public String getRedisUri() {
    return String.format("redis://%s:%d", getRedisHost(), getRedisPort());
  }
}
