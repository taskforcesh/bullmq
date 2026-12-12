package io.github.taskforcesh.bullmq.backend;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import io.github.taskforcesh.bullmq.backend.redis.LettuceScriptExecutor;
import io.github.taskforcesh.bullmq.backend.redis.LuaScriptRegistry;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.backend.redis.RedisConnection;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;

/** Factory for creating queue backend instances. */
public final class BackendBuilder {

  private final ConnectionOptions connectionOptions;
  private final QueueBaseOptions queueOptions;

  public BackendBuilder(ConnectionOptions connectionOptions, QueueBaseOptions queueOptions) {
    this.connectionOptions = connectionOptions;
    this.queueOptions = queueOptions;
  }

  /** Creates a RedisBackend with command and blocking connections. */
  public IQueueBackend build() {
    var redisConnection = createRedisConnection();
    var luaScriptRegistry = new LuaScriptRegistry();
    var scriptExecutor = new LettuceScriptExecutor(redisConnection, luaScriptRegistry);

    var backend =
        new RedisBackend(
            redisConnection,
            luaScriptRegistry,
            scriptExecutor,
            queueOptions.getName(),
            queueOptions.getPrefix());

    return backend;
  }

  /** Creates the Redis connection based on options. */
  private RedisConnection createRedisConnection() {
    var builder =
        RedisConnection.builder()
            .host(connectionOptions.getHost())
            .port(connectionOptions.getPort())
            .database(connectionOptions.getDatabase())
            .clientName(connectionOptions.getClientName())
            .timeout(connectionOptions.getTimeout())
            .useSsl(connectionOptions.isUseSsl());

    if (connectionOptions.getPassword() != null && !connectionOptions.getPassword().isEmpty()) {
      builder.password(connectionOptions.getPassword());
    }

    if (connectionOptions.getSentinelMaster() != null) {
      // Sentinel support would go here
    }

    if (connectionOptions.getClusterNodes() != null
        && !connectionOptions.getClusterNodes().isEmpty()) {
      var uris =
          connectionOptions.getClusterNodes().stream()
              .map(
                  node ->
                      io.lettuce.core.RedisURI.Builder.redis(node.getHost(), node.getPort())
                          .withDatabase(connectionOptions.getDatabase())
                          .withTimeout(connectionOptions.getTimeout())
                          .build())
              .toList();
      builder.clusterUris(uris);
    }

    return builder.build();
  }

  /** Creates a backend and waits until Redis is ready. */
  public IQueueBackend buildAndWaitReady(Duration timeout, Duration interval) {
    var backend = build();
    backend.connect();
    backend.connectBlocking();
    backend.waitUntilReady(timeout, interval);
    return backend;
  }

  /** Creates a backend asynchronously. */
  public CompletionStage<IQueueBackend> buildAsync() {
    return CompletableFuture.supplyAsync(this::build);
  }

  /** Creates a backend and waits until Redis is ready asynchronously. */
  public CompletionStage<IQueueBackend> buildAndWaitReadyAsync(
      Duration timeout, Duration interval) {
    return CompletableFuture.supplyAsync(() -> buildAndWaitReady(timeout, interval));
  }

  /** Static factory method. */
  public static BackendBuilder create(
      ConnectionOptions connectionOptions, QueueBaseOptions queueOptions) {
    return new BackendBuilder(connectionOptions, queueOptions);
  }
}
