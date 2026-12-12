package io.github.taskforcesh.bullmq.spring;

import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.QueueOptions;
import io.github.taskforcesh.bullmq.opts.QueueSettings;
import io.github.taskforcesh.bullmq.opts.RateLimiterOptions;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

/**
 * BullMQ configuration properties for Spring Boot.
 * Supports multiple queues with individual configurations.
 */
@ConfigurationProperties(prefix = "bullmq")
public class BullMQProperties {

    @NestedConfigurationProperty
    private ConnectionOptions redis = new ConnectionOptions(
        "localhost", 6379, null, 0, "bullmq-java",
        Duration.ofSeconds(5), false, null, null, null,
        true, true, 3, null
    );

    private String prefix = "bull";

    private Map<String, QueueConfig> queues = new LinkedHashMap<>();

    public ConnectionOptions getRedis() {
        return redis;
    }

    public void setRedis(ConnectionOptions redis) {
        this.redis = redis;
    }

    public String getPrefix() {
        return prefix;
    }

    public void setPrefix(String prefix) {
        this.prefix = prefix;
    }

    public Map<String, QueueConfig> getQueues() {
        return queues;
    }

    public void setQueues(Map<String, QueueConfig> queues) {
        this.queues = queues;
    }

    public static class QueueConfig {
        @NestedConfigurationProperty
        private JobsOptions defaultJobOptions;

        @NestedConfigurationProperty
        private QueueSettings settings;

        @NestedConfigurationProperty
        private RateLimiterOptions limiter;

        private Map<String, Object> defaultJobOptionsMap = new HashMap<>();

        public JobsOptions getDefaultJobOptions() {
            return defaultJobOptions;
        }

        public void setDefaultJobOptions(JobsOptions defaultJobOptions) {
            this.defaultJobOptions = defaultJobOptions;
        }

        public QueueSettings getSettings() {
            return settings;
        }

        public void setSettings(QueueSettings settings) {
            this.settings = settings;
        }

        public RateLimiterOptions getLimiter() {
            return limiter;
        }

        public void setLimiter(RateLimiterOptions limiter) {
            this.limiter = limiter;
        }

        public Map<String, Object> getDefaultJobOptionsMap() {
            return defaultJobOptionsMap;
        }

        public void setDefaultJobOptionsMap(Map<String, Object> defaultJobOptionsMap) {
            this.defaultJobOptionsMap = defaultJobOptionsMap;
        }
    }
}