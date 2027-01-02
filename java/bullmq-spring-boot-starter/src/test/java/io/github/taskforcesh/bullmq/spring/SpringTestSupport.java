package io.github.taskforcesh.bullmq.spring;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.taskforcesh.bullmq.test.RedisTestContainer;

/**
 * Base class for Spring Boot integration tests. Starts one shared Redis container per JVM and
 * registers the BullMQ Redis properties dynamically.
 */
@Testcontainers(disabledWithoutDocker = true)
public abstract class SpringTestSupport {

  private static final class SharedRedis {
    static final RedisTestContainer CONTAINER = new RedisTestContainer().withReuse(true);

    static {
      CONTAINER.start();
    }
  }

  protected static final RedisTestContainer REDIS = SharedRedis.CONTAINER;

  @DynamicPropertySource
  static void redisProperties(DynamicPropertyRegistry registry) {
    registry.add("bullmq.redis.host", REDIS::getRedisHost);
    registry.add("bullmq.redis.port", REDIS::getRedisPort);
  }
}
