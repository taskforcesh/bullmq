package io.github.taskforcesh.bullmq.backend.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.MoveToActiveOptions;
import io.github.taskforcesh.bullmq.backend.redis.LuaScriptRegistry.LuaScript;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.model.NextJobData;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.github.taskforcesh.bullmq.test.RedisTestBase;

/**
 * Integration tests for the M2 Redis/Lua protocol engine against a real Redis 7.2 container:
 * connection lifecycle, script loading, EVALSHA execution with NOSCRIPT fallback, typed reply
 * decoding and {@link BackendBuilder} wiring.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisProtocolIntegrationTest extends RedisTestBase {

  private static final String QUEUE_NAME = "m2-protocol-test";
  private static final String PREFIX = "bull";
  private static final String BASE_KEY = PREFIX + ":" + QUEUE_NAME + ":";

  private RedisConnection connection;
  private LuaScriptRegistry registry;
  private LettuceScriptExecutor executor;
  private RedisBackend backend;

  @BeforeAll
  void setup() {
    var connectionOptions =
        ConnectionOptions.builder()
            .host(getRedisHost())
            .port(getRedisPort())
            .timeout(Duration.ofSeconds(30))
            .build();
    var queueOptions =
        QueueBaseOptions.builder()
            .name(QUEUE_NAME)
            .prefix(PREFIX)
            .connection(connectionOptions)
            .build();

    connection =
        RedisConnection.builder()
            .host(getRedisHost())
            .port(getRedisPort())
            .clientName("m2-protocol-test")
            .timeout(Duration.ofSeconds(5))
            .build();
    connection.connect();
    connection.connectBlocking();

    registry = new LuaScriptRegistry();
    executor = new LettuceScriptExecutor(connection, registry);
    backend =
        (RedisBackend)
            BackendBuilder.create(connectionOptions, queueOptions)
                .buildAndWaitReady(Duration.ofSeconds(30), Duration.ofSeconds(1));
  }

  @AfterAll
  void teardown() {
    if (backend != null) {
      backend.close();
    }
    if (connection != null) {
      connection.close();
    }
  }

  @BeforeEach
  void flush() {
    connection.flushAll();
  }

  private AddJobOptions standardJob(String name, String data) {
    return new AddJobOptions(
        name, data, null, null, 0, 0, 0, 1, null, false, null, null, 0, 0, 0, null, null, null, 0);
  }

  private List<String> getStateKeys() {
    return List.of(
        BASE_KEY + "completed",
        BASE_KEY + "failed",
        BASE_KEY + "delayed",
        BASE_KEY + "active",
        BASE_KEY + "wait",
        BASE_KEY + "paused",
        BASE_KEY + "waiting-children",
        BASE_KEY + "prioritized");
  }

  @Test
  void connectionLifecyclePingBlockingAndClose() {
    assertThat(connection.ping()).isTrue();
    assertThat(connection.isCluster()).isFalse();
    assertThat(connection.blockingConnection().isOpen()).isTrue();

    // connect()/connectBlocking() are idempotent.
    connection.connect();
    connection.connectBlocking();
    connection.waitUntilReady(Duration.ofSeconds(5), Duration.ofMillis(100));

    var disposable =
        RedisConnection.builder()
            .host(getRedisHost())
            .port(getRedisPort())
            .timeout(Duration.ofSeconds(5))
            .build();
    disposable.connect();
    disposable.connectBlocking();
    assertThat(disposable.ping()).isTrue();

    disposable.close();
    disposable.close(); // idempotent
    assertThat(disposable.ping()).isFalse();
    assertThatThrownBy(disposable::blockingConnection).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void backendBuilderCreatesRedisBackendWithReadyConnections() {
    var connectionOptions =
        ConnectionOptions.builder()
            .host(getRedisHost())
            .port(getRedisPort())
            .timeout(Duration.ofSeconds(30))
            .build();
    var queueOptions =
        QueueBaseOptions.builder()
            .name(QUEUE_NAME + "-builder")
            .prefix(PREFIX)
            .connection(connectionOptions)
            .build();

    var built =
        BackendBuilder.create(connectionOptions, queueOptions)
            .buildAndWaitReady(Duration.ofSeconds(30), Duration.ofSeconds(1));

    try {
      assertThat(built).isInstanceOf(RedisBackend.class);
      var redisBackend = (RedisBackend) built;
      assertThat(redisBackend.getConnection().ping()).isTrue();
      assertThat(redisBackend.getConnection().blockingConnection().isOpen()).isTrue();
    } finally {
      built.close();
    }
  }

  @Test
  void scriptLoadMatchesRegistrySha1() {
    LuaScript script = registry.require("getCounts");

    var loadedSha = connection.scriptLoad(script.content);

    assertThat(loadedSha).isEqualTo(script.sha1);
    assertThat(loadedSha).hasSize(40);
  }

  @Test
  void executesMoveToActiveViaEvalSha() {
    var jobId = backend.addJob(standardJob("active-job", "{\"x\":1}")).toCompletableFuture().join();

    var options =
        new MoveToActiveOptions(
            QUEUE_NAME,
            PREFIX + ":" + QUEUE_NAME,
            System.currentTimeMillis(),
            0,
            30_000L,
            "token-1",
            null,
            0,
            0);
    NextJobData next = backend.moveToActive(options).toCompletableFuture().join();

    assertThat(next).isNotNull();
    assertThat(next.id).isEqualTo(jobId);
    assertThat(next.name).isEqualTo("active-job");
    assertThat(next.data).isEqualTo("{\"x\":1}");
    assertThat(backend.getState(jobId).toCompletableFuture().join()).isEqualTo(JobState.ACTIVE);

    var lock =
        connection.strings().get((BASE_KEY + jobId + ":lock").getBytes(StandardCharsets.UTF_8));
    assertThat(new String(lock, StandardCharsets.UTF_8)).isEqualTo("token-1");
  }

  @Test
  void moveToActiveReturnsEmptyWhenQueueIsEmpty() {
    var options =
        new MoveToActiveOptions(
            QUEUE_NAME,
            PREFIX + ":" + QUEUE_NAME,
            System.currentTimeMillis(),
            0,
            30_000L,
            "token-1",
            null,
            0,
            0);

    NextJobData next = backend.moveToActive(options).toCompletableFuture().join();

    assertThat(next).isNotNull();
    assertThat(next.id).isNull();
  }

  @Test
  void typedExecutorDecodesListsIntegersAndMapReplies() {
    var jobId = backend.addJob(standardJob("typed-job", "{\"v\":1}")).toCompletableFuture().join();

    // List<Long> reply
    List<Long> counts =
        executor.evalShaLongList(
            "getCounts", List.of(BASE_KEY), List.of("wait", "active", "completed"));
    assertThat(counts).containsExactly(1L, 0L, 0L);

    // List<String> reply
    List<String> stringCounts =
        executor.evalShaStringList(
            "getCounts", List.of(BASE_KEY), List.of("wait", "active", "completed"));
    assertThat(stringCounts).containsExactly("1", "0", "0");

    // Full raw reply (no first-element unwrapping)
    Object full =
        executor.evalShaRawFull(
            "getCounts", List.of(BASE_KEY.getBytes()), List.of("wait".getBytes()));
    assertThat(full).isInstanceOf(List.class);
    assertThat((List<?>) full).hasSize(1);

    // Integer reply: 0 = updated, -1 = missing job
    var newData = "{\"v\":2}";
    long updated =
        executor.evalShaInteger(
            "updateData",
            List.of((BASE_KEY + jobId).getBytes(StandardCharsets.UTF_8)),
            List.of(newData.getBytes(StandardCharsets.UTF_8)));
    assertThat(updated).isZero();

    JobData stored = backend.getJob(jobId).toCompletableFuture().join();
    assertThat(stored.data).isEqualTo(newData);

    long missing =
        executor.evalShaInteger(
            "updateData",
            List.of((BASE_KEY + "missing").getBytes(StandardCharsets.UTF_8)),
            List.of(newData.getBytes(StandardCharsets.UTF_8)));
    assertThat(missing).isEqualTo(-1L);

    // String reply
    assertThat(executor.evalShaString("getState", getStateKeys(), List.of(jobId)))
        .isEqualTo("waiting");
  }

  @Test
  void fallsBackToEvalWhenScriptCacheIsFlushed() {
    var jobId = backend.addJob(standardJob("noscript-job", "{}")).toCompletableFuture().join();

    registry.markLoaded("getState");
    assertThat(executor.evalShaString("getState", getStateKeys(), List.of(jobId)))
        .isEqualTo("waiting");

    connection.scriptFlush();
    registry.markLoaded("getState");

    // The first call after the flush must transparently fall back to EVAL and invalidate the
    // cached script marker.
    assertThat(executor.evalShaString("getState", getStateKeys(), List.of(jobId)))
        .isEqualTo("waiting");
    assertThat(registry.isLoaded("getState")).isFalse();

    // Integer reply path also recovers from NOSCRIPT.
    connection.scriptFlush();
    long result =
        executor.evalShaInteger(
            "updateData",
            List.of((BASE_KEY + jobId).getBytes(StandardCharsets.UTF_8)),
            List.of("{\"ok\":true}".getBytes(StandardCharsets.UTF_8)));
    assertThat(result).isZero();
    assertThat(backend.getJob(jobId).toCompletableFuture().join().data).isEqualTo("{\"ok\":true}");
  }
}
