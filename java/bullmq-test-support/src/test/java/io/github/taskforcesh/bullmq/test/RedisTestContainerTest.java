package io.github.taskforcesh.bullmq.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link RedisTestContainer} configuration (no Docker daemon required). */
class RedisTestContainerTest {

  @Test
  void defaultConfigurationExposesRedisPortAndEnablesAof() {
    var container = new RedisTestContainer();

    assertTrue(container.getExposedPorts().contains(6379));
    assertEquals(
        List.of("redis-server", "--appendonly", "yes"), List.of(container.getCommandParts()));
  }

  @Test
  void customImageKeepsDefaultConfiguration() {
    var container = new RedisTestContainer("redis:7.4-alpine");

    assertTrue(container.getExposedPorts().contains(6379));
    assertEquals(
        List.of("redis-server", "--appendonly", "yes"), List.of(container.getCommandParts()));
  }
}
