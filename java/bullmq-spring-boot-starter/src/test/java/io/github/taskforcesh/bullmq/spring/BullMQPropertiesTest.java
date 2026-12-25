package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;
import io.github.taskforcesh.bullmq.opts.RateLimiterOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

class BullMQPropertiesTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
          .withUserConfiguration(PropertiesConfiguration.class);

  @Test
  void bindsDefaults() {
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          BullMQProperties properties = context.getBean(BullMQProperties.class);
          assertThat(properties.getPrefix()).isEqualTo("bull");
          assertThat(properties.getRedis().getHost()).isEqualTo("localhost");
          assertThat(properties.getRedis().getPort()).isEqualTo(6379);
          assertThat(properties.getRedis().getDatabase()).isZero();
          assertThat(properties.getRedis().getTimeout()).isEqualTo(Duration.ofSeconds(5));
          assertThat(properties.getRedis().getRetryStrategy()).isNull();
          assertThat(properties.getWorker().getConcurrency()).isEqualTo(1);
          assertThat(properties.getWorker().getLockDuration()).isEqualTo(30000);
          assertThat(properties.getWorker().isAutorun()).isTrue();
          assertThat(properties.getEvents().getBlockingTimeout()).isEqualTo(10000);
          assertThat(properties.getEvents().isAutorun()).isTrue();
          assertThat(properties.getLifecycle().getShutdownTimeout())
              .isEqualTo(Duration.ofSeconds(30));
          assertThat(properties.getLifecycle().isForceOnTimeout()).isTrue();
          assertThat(properties.getQueues()).isEmpty();
        });
  }

  @Test
  void bindsCustomValues() {
    runner
        .withPropertyValues(
            "bullmq.prefix=custom",
            "bullmq.redis.host=redis.internal",
            "bullmq.redis.port=6380",
            "bullmq.redis.password=secret",
            "bullmq.redis.database=2",
            "bullmq.redis.client-name=test-client",
            "bullmq.redis.timeout=2s",
            "bullmq.redis.use-ssl=true",
            "bullmq.redis.enable-offline-queue=false",
            "bullmq.redis.enable-ready-check=false",
            "bullmq.redis.max-retries-per-request=5",
            "bullmq.redis.retry-strategy.max-retries=2",
            "bullmq.redis.retry-strategy.retry-delay=250ms",
            "bullmq.redis.sentinel-master=mymaster",
            "bullmq.redis.sentinel-nodes[0].host=sentinel1",
            "bullmq.redis.sentinel-nodes[0].port=26379",
            "bullmq.redis.cluster-nodes[0].host=node1",
            "bullmq.redis.cluster-nodes[0].port=7000",
            "bullmq.worker.concurrency=4",
            "bullmq.worker.lock-duration=45000",
            "bullmq.worker.lock-renewal-interval=15000",
            "bullmq.worker.stalled-interval=25000",
            "bullmq.worker.max-stalled-count=3",
            "bullmq.worker.guard-interval=6000",
            "bullmq.worker.drain-delay=7000",
            "bullmq.worker.skip-stalled-check=true",
            "bullmq.worker.autorun=false",
            "bullmq.worker.maximum-rate-limit-delay=12000",
            "bullmq.worker.limiter.max=10",
            "bullmq.worker.limiter.duration=1000",
            "bullmq.worker.limiter.group-key=tenant",
            "bullmq.events.blocking-timeout=5000",
            "bullmq.events.autorun=false",
            "bullmq.events.last-event-id=123-0",
            "bullmq.lifecycle.shutdown-timeout=10s",
            "bullmq.lifecycle.force-on-timeout=false",
            "bullmq.queues.emails.default-job-options.attempts=3",
            "bullmq.queues.emails.default-job-options.delay=500",
            "bullmq.queues.emails.default-job-options.priority=5",
            "bullmq.queues.emails.default-job-options.lifo=true",
            "bullmq.queues.emails.default-job-options.keep-logs=10",
            "bullmq.queues.emails.default-job-options.stack-trace-limit=20",
            "bullmq.queues.emails.default-job-options.size-limit=1024",
            "bullmq.queues.emails.settings.lock-duration=20000",
            "bullmq.queues.emails.settings.stalled-interval=15000",
            "bullmq.queues.emails.settings.max-stalled-count=4",
            "bullmq.queues.emails.settings.guard-interval=3000",
            "bullmq.queues.emails.limiter.max=2",
            "bullmq.queues.emails.limiter.duration=500",
            "bullmq.queues.emails.limiter.group-key=group")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              BullMQProperties properties = context.getBean(BullMQProperties.class);
              assertThat(properties.getPrefix()).isEqualTo("custom");
              assertThat(properties.getRedis().getHost()).isEqualTo("redis.internal");
              assertThat(properties.getRedis().getPort()).isEqualTo(6380);
              assertThat(properties.getRedis().getPassword()).isEqualTo("secret");
              assertThat(properties.getRedis().getDatabase()).isEqualTo(2);
              assertThat(properties.getRedis().getClientName()).isEqualTo("test-client");
              assertThat(properties.getRedis().getTimeout()).isEqualTo(Duration.ofSeconds(2));
              assertThat(properties.getRedis().isUseSsl()).isTrue();
              assertThat(properties.getRedis().isEnableOfflineQueue()).isFalse();
              assertThat(properties.getRedis().isEnableReadyCheck()).isFalse();
              assertThat(properties.getRedis().getMaxRetriesPerRequest()).isEqualTo(5);
              assertThat(properties.getRedis().getSentinelMaster()).isEqualTo("mymaster");
              assertThat(properties.getRedis().getSentinelNodes()).hasSize(1);
              assertThat(properties.getRedis().getSentinelNodes().get(0).getHost())
                  .isEqualTo("sentinel1");
              assertThat(properties.getRedis().getSentinelNodes().get(0).getPort())
                  .isEqualTo(26379);
              assertThat(properties.getRedis().getClusterNodes()).hasSize(1);
              assertThat(properties.getRedis().getClusterNodes().get(0).getHost())
                  .isEqualTo("node1");
              assertThat(properties.getRedis().getClusterNodes().get(0).getPort()).isEqualTo(7000);

              ConnectionOptions connection = properties.getRedis().toConnectionOptions();
              assertThat(connection.getHost()).isEqualTo("redis.internal");
              assertThat(connection.getRetryStrategy()).isNotNull();
              assertThat(connection.getRetryStrategy().maxRetries).isEqualTo(2);
              assertThat(connection.getRetryStrategy().retryDelay)
                  .isEqualTo(Duration.ofMillis(250));
              assertThat(connection.getSentinelNodes()).hasSize(1);
              assertThat(connection.getClusterNodes()).hasSize(1);

              BullMQProperties.WorkerConfig worker = properties.getWorker();
              assertThat(worker.getConcurrency()).isEqualTo(4);
              assertThat(worker.getLockDuration()).isEqualTo(45000);
              assertThat(worker.getLockRenewalInterval()).isEqualTo(15000);
              assertThat(worker.getStalledInterval()).isEqualTo(25000);
              assertThat(worker.getMaxStalledCount()).isEqualTo(3);
              assertThat(worker.getGuardInterval()).isEqualTo(6000);
              assertThat(worker.getDrainDelay()).isEqualTo(7000);
              assertThat(worker.isSkipStalledCheck()).isTrue();
              assertThat(worker.isAutorun()).isFalse();
              assertThat(worker.getMaximumRateLimitDelay()).isEqualTo(12000);
              assertThat(worker.getLimiter().getMax()).isEqualTo(10);
              assertThat(worker.getLimiter().getDuration()).isEqualTo(1000);
              assertThat(worker.getLimiter().getGroupKey()).isEqualTo("tenant");

              WorkerOptions options = worker.toWorkerOptions(connection, null);
              assertThat(options.concurrency).isEqualTo(4);
              assertThat(options.lockDuration).isEqualTo(45000);
              assertThat(options.lockRenewalInterval).isEqualTo(15000);
              assertThat(options.lockDuration).isEqualTo(45000);
              assertThat(options.skipStalledCheck).isTrue();
              assertThat(options.autorun).isFalse();
              assertThat(options.maximumRateLimitDelay).isEqualTo(12000);
              assertThat(options.limiter).isNotNull();
              assertThat(options.limiter.maxJobs()).isEqualTo(10);
              assertThat(options.limiter.windowMs()).isEqualTo(1000);
              assertThat(options.limiter.key()).isEqualTo("tenant");

              BullMQProperties.EventsConfig events = properties.getEvents();
              assertThat(events.getBlockingTimeout()).isEqualTo(5000);
              assertThat(events.isAutorun()).isFalse();
              assertThat(events.getLastEventId()).isEqualTo("123-0");
              QueueEventsOptions eventsOptions = events.toQueueEventsOptions("emails", connection);
              assertThat(eventsOptions.name).isEqualTo("emails");
              assertThat(eventsOptions.blockingTimeout).isEqualTo(5000);
              assertThat(eventsOptions.autorun).isFalse();
              assertThat(eventsOptions.lastEventId).isEqualTo("123-0");

              assertThat(properties.getLifecycle().getShutdownTimeout())
                  .isEqualTo(Duration.ofSeconds(10));
              assertThat(properties.getLifecycle().isForceOnTimeout()).isFalse();

              assertThat(properties.getQueues()).containsOnlyKeys("emails");
              BullMQProperties.QueueConfig emails = properties.getQueues().get("emails");
              assertThat(emails.getDefaultJobOptions().getAttempts()).isEqualTo(3);
              assertThat(emails.getDefaultJobOptions().getDelay()).isEqualTo(500);
              assertThat(emails.getDefaultJobOptions().getPriority()).isEqualTo(5);
              assertThat(emails.getDefaultJobOptions().getLifo()).isTrue();
              assertThat(emails.getDefaultJobOptions().getKeepLogs()).isEqualTo(10);
              assertThat(emails.getDefaultJobOptions().getStackTraceLimit()).isEqualTo(20);
              assertThat(emails.getDefaultJobOptions().getSizeLimit()).isEqualTo(1024);
              assertThat(emails.getDefaultJobOptions().toJobsOptions().attempts).isEqualTo(3);
              assertThat(emails.getSettings().getLockDuration()).isEqualTo(20000);
              assertThat(emails.getSettings().getStalledInterval()).isEqualTo(15000);
              assertThat(emails.getSettings().getMaxStalledCount()).isEqualTo(4);
              assertThat(emails.getSettings().getGuardInterval()).isEqualTo(3000);
              assertThat(emails.getSettings().toQueueSettings().lockDuration).isEqualTo(20000);
              assertThat(emails.getLimiter().isConfigured()).isTrue();
              RateLimiterOptions limiter = emails.getLimiter().toRateLimiterOptions();
              assertThat(limiter.maxJobs()).isEqualTo(2);
              assertThat(limiter.windowMs()).isEqualTo(500);
              assertThat(limiter.key()).isEqualTo("group");
            });
  }

  @Test
  void bindsMultipleQueuesAndRemovesEntries() {
    runner
        .withPropertyValues(
            "bullmq.queues.alpha.default-job-options.attempts=1",
            "bullmq.queues.beta.default-job-options.attempts=2",
            "bullmq.queues.beta.limiter.max=0",
            "bullmq.queues.beta.limiter.duration=0")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              BullMQProperties properties = context.getBean(BullMQProperties.class);
              assertThat(properties.getQueues()).containsOnlyKeys("alpha", "beta");
              assertThat(properties.getQueues().get("alpha").getDefaultJobOptions().getAttempts())
                  .isEqualTo(1);
              assertThat(properties.getQueues().get("beta").getDefaultJobOptions().getAttempts())
                  .isEqualTo(2);
              assertThat(properties.getQueues().get("beta").getLimiter().isConfigured()).isFalse();
              assertThat(properties.getQueues().get("beta").getLimiter().toRateLimiterOptions())
                  .isNull();
            });
  }

  @Test
  void rejectsInvalidPort() {
    runner
        .withPropertyValues("bullmq.redis.port=70000")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining("port");
            });
  }

  @Test
  void rejectsBlankHostAndInvalidConcurrency() {
    runner
        .withPropertyValues("bullmq.redis.host=")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(allMessages(context.getStartupFailure())).contains("host");
            });
    runner
        .withPropertyValues("bullmq.worker.concurrency=0")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(allMessages(context.getStartupFailure())).contains("concurrency");
            });
  }

  @Test
  void rejectsInvalidQueueSettings() {
    runner
        .withPropertyValues("bullmq.queues.q.settings.lock-duration=0")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(allMessages(context.getStartupFailure())).contains("lockDuration");
            });
    runner
        .withPropertyValues("bullmq.queues.q.default-job-options.attempts=-1")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(allMessages(context.getStartupFailure())).contains("attempts");
            });
  }

  private static String allMessages(Throwable throwable) {
    StringBuilder builder = new StringBuilder();
    Throwable current = throwable;
    while (current != null) {
      builder.append(current.getMessage()).append('\n');
      current = current.getCause();
    }
    return builder.toString();
  }

  @Test
  void ignoresEmptyDefaultsWhenConverting() {
    BullMQProperties.JobDefaults defaults = new BullMQProperties.JobDefaults();
    assertThat(defaults.toJobsOptions()).isNull();
    BullMQProperties.LimiterConfig limiter = new BullMQProperties.LimiterConfig();
    assertThat(limiter.isConfigured()).isFalse();
    assertThat(limiter.toRateLimiterOptions()).isNull();
    BullMQProperties.QueueSettingsConfig settings = new BullMQProperties.QueueSettingsConfig();
    assertThat(settings.toQueueSettings().lockDuration).isEqualTo(30000);
  }

  @Test
  void convertsSentinelAndClusterNodes() {
    BullMQProperties.RedisProperties redis = new BullMQProperties.RedisProperties();
    BullMQProperties.RedisProperties.SentinelNodeProperties sentinel =
        new BullMQProperties.RedisProperties.SentinelNodeProperties();
    sentinel.setHost("s1");
    sentinel.setPort(26380);
    BullMQProperties.RedisProperties.ClusterNodeProperties cluster =
        new BullMQProperties.RedisProperties.ClusterNodeProperties();
    cluster.setHost("c1");
    cluster.setPort(7001);
    redis.setSentinelNodes(List.of(sentinel));
    redis.setClusterNodes(List.of(cluster));
    ConnectionOptions options = redis.toConnectionOptions();
    assertThat(options.getSentinelNodes().get(0).getHost()).isEqualTo("s1");
    assertThat(options.getSentinelNodes().get(0).getPort()).isEqualTo(26380);
    assertThat(options.getClusterNodes().get(0).getHost()).isEqualTo("c1");
    assertThat(options.getClusterNodes().get(0).getPort()).isEqualTo(7001);
  }

  @Test
  void convertsAllJobDefaultsAndFallsBackToQueueLimiter() {
    BullMQProperties.JobDefaults defaults = new BullMQProperties.JobDefaults();
    defaults.setAttempts(3);
    defaults.setDelay(100L);
    defaults.setPriority(4);
    defaults.setLifo(true);
    defaults.setRemoveOnComplete(Boolean.TRUE);
    defaults.setRemoveOnFail(Boolean.FALSE);
    defaults.setBackoff("exponential");
    defaults.setKeepLogs(5);
    defaults.setStackTraceLimit(10);
    defaults.setSizeLimit(2048L);

    assertThat(defaults.getAttempts()).isEqualTo(3);
    assertThat(defaults.getDelay()).isEqualTo(100L);
    assertThat(defaults.getPriority()).isEqualTo(4);
    assertThat(defaults.getLifo()).isTrue();
    assertThat(defaults.getRemoveOnComplete()).isEqualTo(Boolean.TRUE);
    assertThat(defaults.getRemoveOnFail()).isEqualTo(Boolean.FALSE);
    assertThat(defaults.getBackoff()).isEqualTo("exponential");
    assertThat(defaults.getKeepLogs()).isEqualTo(5);
    assertThat(defaults.getStackTraceLimit()).isEqualTo(10);
    assertThat(defaults.getSizeLimit()).isEqualTo(2048L);

    var options = defaults.toJobsOptions();
    assertThat(options).isNotNull();
    assertThat(options.attempts).isEqualTo(3);
    assertThat(options.delay).isEqualTo(100L);
    assertThat(options.priority).isEqualTo(4);
    assertThat(options.lifo).isTrue();
    assertThat(options.removeOnComplete).isEqualTo(Boolean.TRUE);
    assertThat(options.removeOnFail).isEqualTo(Boolean.FALSE);
    assertThat(options.backoff).isEqualTo("exponential");
    assertThat(options.keepLogs).isEqualTo(5);
    assertThat(options.stackTraceLimit).isEqualTo(10);
    assertThat(options.sizeLimit).isEqualTo(2048L);

    BullMQProperties.WorkerConfig worker = new BullMQProperties.WorkerConfig();
    ConnectionOptions connection = new ConnectionOptions.Builder().build();
    RateLimiterOptions fallback = RateLimiterOptions.builder().max(3).duration(200).build();
    assertThat(worker.toWorkerOptions(connection, fallback).limiter).isSameAs(fallback);

    BullMQProperties.LimiterConfig inactive = new BullMQProperties.LimiterConfig();
    inactive.setMax(1);
    inactive.setDuration(0);
    worker.setLimiter(inactive);
    assertThat(worker.toWorkerOptions(connection, fallback).limiter).isSameAs(fallback);

    BullMQProperties.LimiterConfig active = new BullMQProperties.LimiterConfig();
    active.setMax(2);
    active.setDuration(50);
    worker.setLimiter(active);
    assertThat(worker.toWorkerOptions(connection, fallback).limiter.maxJobs()).isEqualTo(2);
  }

  @Configuration
  @EnableConfigurationProperties(BullMQProperties.class)
  static class PropertiesConfiguration {}
}
