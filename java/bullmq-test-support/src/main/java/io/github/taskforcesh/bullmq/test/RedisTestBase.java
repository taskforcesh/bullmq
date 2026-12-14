package io.github.taskforcesh.bullmq.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Base class for integration tests using Testcontainers Redis.
 * Extends this class to get a shared Redis container for the test class.
 */
@Testcontainers
public abstract class RedisTestBase {

    @Container
    protected static final RedisTestContainer REDIS = new RedisTestContainer().withReuse(true);

    @BeforeAll
    static void startRedis() {
        REDIS.start();
    }

    @AfterAll
    static void stopRedis() {
        REDIS.stop();
    }

    /**
     * Gets the Redis host for this test.
     *
     * @return Redis host
     */
    protected String getRedisHost() {
        return REDIS.getRedisHost();
    }

    /**
     * Gets the Redis port for this test.
     *
     * @return Redis port
     */
    protected int getRedisPort() {
        return REDIS.getRedisPort();
    }

    /**
     * Gets the Redis URI for connection.
     *
     * @return Redis URI
     */
    protected String getRedisUri() {
        return REDIS.getRedisUri();
    }
}