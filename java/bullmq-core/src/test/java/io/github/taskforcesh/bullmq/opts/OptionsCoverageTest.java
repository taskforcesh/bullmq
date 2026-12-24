package io.github.taskforcesh.bullmq.opts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

/** Covers option value objects, builder setters and repeated option accessors. */
class OptionsCoverageTest {

  @Test
  void queueOptionsBuilderSetsEveryFieldAndExposesGetters() {
    ConnectionOptions connection = ConnectionOptions.builder().build();
    JobsOptions jobOptions = JobsOptions.builder().build();
    QueueSettings settings = QueueSettings.builder().build();
    RateLimiterOptions limiter =
        RateLimiterOptions.builder().max(5).duration(1000).groupKey("g").build();

    QueueOptions options =
        QueueOptions.builder()
            .name("jobs")
            .prefix("custom")
            .connection(connection)
            .defaultJobOptions(jobOptions)
            .settings(settings)
            .limiter(limiter)
            .build();

    assertThat(options.getName()).isEqualTo("jobs");
    assertThat(options.getPrefix()).isEqualTo("custom");
    assertThat(options.getConnection()).isSameAs(connection);
    assertThat(options.getDefaultJobOptions()).isSameAs(jobOptions);
    assertThat(options.getSettings()).isSameAs(settings);
    assertThat(options.getLimiter()).isSameAs(limiter);

    QueueOptions defaults = QueueOptions.builder().build();
    assertThat(defaults.getPrefix()).isEqualTo("bull");
    assertThat(defaults.getName()).isNull();
  }

  @Test
  void queueSettingsBuilderUsesDefaultsAndOverridesAllValues() {
    QueueSettings defaults = QueueSettings.builder().build();
    assertThat(defaults.lockDuration).isEqualTo(30000L);
    assertThat(defaults.stalledInterval).isEqualTo(30000L);
    assertThat(defaults.maxStalledCount).isEqualTo(2);
    assertThat(defaults.guardInterval).isEqualTo(5000L);

    QueueSettings custom =
        QueueSettings.builder()
            .lockDuration(1)
            .stalledInterval(2)
            .maxStalledCount(3)
            .guardInterval(4)
            .build();
    assertThat(custom.lockDuration).isEqualTo(1L);
    assertThat(custom.stalledInterval).isEqualTo(2L);
    assertThat(custom.maxStalledCount).isEqualTo(3);
    assertThat(custom.guardInterval).isEqualTo(4L);
  }

  @Test
  void connectionOptionsBuilderCoversAllSettersAndRetryStrategy() {
    Duration timeout = Duration.ofSeconds(3);
    ConnectionOptions.RetryStrategy retry =
        new ConnectionOptions.RetryStrategy(4, Duration.ofMillis(100));
    var sentinel = new ConnectionOptions.SentinelNode("sentinel-host", 26379);
    var cluster = new ConnectionOptions.ClusterNode("cluster-host", 7000);

    ConnectionOptions options =
        ConnectionOptions.builder()
            .host("redis-host")
            .port(6380)
            .password("secret")
            .database(2)
            .clientName("java-client")
            .timeout(timeout)
            .useSsl(true)
            .sentinelMaster("mymaster")
            .sentinelNodes(List.of(sentinel))
            .clusterNodes(List.of(cluster))
            .enableOfflineQueue(false)
            .enableReadyCheck(false)
            .maxRetriesPerRequest(7)
            .retryStrategy(retry)
            .build();

    assertThat(options.getHost()).isEqualTo("redis-host");
    assertThat(options.getPort()).isEqualTo(6380);
    assertThat(options.getPassword()).isEqualTo("secret");
    assertThat(options.getDatabase()).isEqualTo(2);
    assertThat(options.getClientName()).isEqualTo("java-client");
    assertThat(options.getTimeout()).isEqualTo(timeout);
    assertThat(options.isUseSsl()).isTrue();
    assertThat(options.getSentinelMaster()).isEqualTo("mymaster");
    assertThat(options.getSentinelNodes()).containsExactly(sentinel);
    assertThat(options.getClusterNodes()).containsExactly(cluster);
    assertThat(options.enableOfflineQueue).isFalse();
    assertThat(options.enableReadyCheck).isFalse();
    assertThat(options.maxRetriesPerRequest).isEqualTo(7);
    assertThat(options.retryStrategy).isSameAs(retry);
    assertThat(retry.maxRetries).isEqualTo(4);
    assertThat(retry.retryDelay).isEqualTo(Duration.ofMillis(100));
    assertThat(sentinel.getHost()).isEqualTo("sentinel-host");
    assertThat(sentinel.getPort()).isEqualTo(26379);
    assertThat(cluster.getHost()).isEqualTo("cluster-host");
    assertThat(cluster.getPort()).isEqualTo(7000);
  }

  @Test
  void queueBaseOptionsGettersAndBuilder() {
    ConnectionOptions connection = ConnectionOptions.builder().build();
    JobsOptions jobOptions = JobsOptions.builder().build();
    QueueSettings settings = QueueSettings.builder().build();

    QueueBaseOptions options =
        QueueBaseOptions.builder()
            .name("base")
            .prefix("p")
            .connection(connection)
            .defaultJobOptions(jobOptions)
            .settings(settings)
            .build();

    assertThat(options.getName()).isEqualTo("base");
    assertThat(options.getPrefix()).isEqualTo("p");
    assertThat(options.getConnection()).isSameAs(connection);
    assertThat(options.getDefaultJobOptions()).isSameAs(jobOptions);
    assertThat(options.getSettings()).isSameAs(settings);
  }

  @Test
  void keepJobsFactoriesBuilderAndFlags() {
    KeepJobs ageAndCount = KeepJobs.ageAndCount(60, 10);
    assertThat(ageAndCount.hasAge()).isTrue();
    assertThat(ageAndCount.hasCount()).isTrue();
    assertThat(ageAndCount.hasLimit()).isFalse();
    assertThat(ageAndCount.toString()).contains("age=60", "count=10");

    KeepJobs all = KeepJobs.ageCountAndLimit(30, 5, 100);
    assertThat(all.age).isEqualTo(30L);
    assertThat(all.count).isEqualTo(5);
    assertThat(all.limit).isEqualTo(100);
    assertThat(all.hasLimit()).isTrue();

    KeepJobs built = KeepJobs.builder().count(1).age(2L).limit(3).build();
    assertThat(built.count).isEqualTo(1);
    assertThat(built.age).isEqualTo(2L);
    assertThat(built.limit).isEqualTo(3);
  }

  @Test
  void deduplicationAccessorsAndBuilder() {
    DeduplicationOptions options =
        DeduplicationOptions.builder()
            .id("dedup")
            .ttl(99L)
            .extend(true)
            .replace(false)
            .reschedule(true)
            .keepLastIfActive(false)
            .build();
    assertThat(options.id()).isEqualTo("dedup");
    assertThat(options.ttl()).isEqualTo(99L);
    assertThat(options.extend()).isTrue();
    assertThat(options.replace()).isFalse();
    assertThat(options.reschedule()).isTrue();
    assertThat(options.keepLastIfActive()).isFalse();
  }

  @Test
  void repeatOptionsParsingRejectsInvalidJsonAndSupportsEveryAndCron() {
    assertThat(RepeatOptions.every(1000).getEvery()).isEqualTo(1000L);
    assertThat(RepeatOptions.cron("0 * * * *").getCron()).isEqualTo("0 * * * *");
    assertThatThrownBy(() -> RepeatOptions.fromJson("{not-json"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Failed to parse RepeatOptions");
  }

  @Test
  void queueEventsOptionsBuilderSetsConnection() {
    ConnectionOptions connection = ConnectionOptions.builder().build();
    QueueEventsOptions options =
        QueueEventsOptions.builder()
            .name("events")
            .connection(connection)
            .lastEventId("1-0")
            .build();
    assertThat(options.name).isEqualTo("events");
    assertThat(options.connection).isSameAs(connection);
    assertThat(options.lastEventId).isEqualTo("1-0");
  }

  @Test
  void rateLimiterOptionsGroupKeyAccessorAndBuilder() {
    RateLimiterOptions defaults = RateLimiterOptions.builder().max(1).duration(2).build();
    assertThat(defaults.key()).isEqualTo("default");
    assertThat(defaults.maxJobs()).isEqualTo(1);
    assertThat(defaults.windowMs()).isEqualTo(2);

    RateLimiterOptions grouped =
        RateLimiterOptions.builder().max(10).duration(20).groupKey("tenant").build();
    assertThat(grouped.key()).isEqualTo("tenant");
  }
}
