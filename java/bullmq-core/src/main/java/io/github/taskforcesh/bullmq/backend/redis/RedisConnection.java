package io.github.taskforcesh.bullmq.backend.redis;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import io.lettuce.core.*;
import io.lettuce.core.api.StatefulConnection;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection;
import io.lettuce.core.cluster.api.sync.RedisClusterCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;

/**
 * Redis connection wrapper for Lettuce. Manages command connection + dedicated blocking connection
 * for BZPOPMIN/XREAD BLOCK.
 */
public final class RedisConnection implements AutoCloseable {

  private final RedisClient client;
  private final RedisClusterClient clusterClient;
  private final boolean isCluster;
  private final ClientResources clientResources;
  private final String clientName;
  private final Duration timeout;

  private volatile StatefulConnection<byte[], byte[]> commandConnection;
  private volatile StatefulConnection<byte[], byte[]> blockingConnection;
  private volatile RedisCommands<byte[], byte[]> syncCommands;
  private volatile RedisClusterCommands<byte[], byte[]> clusterSyncCommands;

  /** Creates a standalone Redis connection. */
  public RedisConnection(RedisURI redisUri, String clientName, Duration timeout) {
    this(redisUri, clientName, timeout, DefaultClientResources.create());
  }

  /** Creates a standalone Redis connection with custom ClientResources. */
  public RedisConnection(
      RedisURI redisUri, String clientName, Duration timeout, ClientResources clientResources) {
    this.client = RedisClient.create(clientResources, redisUri);
    this.clusterClient = null;
    this.isCluster = false;
    this.clientResources = clientResources;
    this.clientName = clientName;
    this.timeout = timeout;
  }

  /** Creates a Redis Cluster connection. */
  public RedisConnection(List<RedisURI> redisUris, String clientName, Duration timeout) {
    this(redisUris, clientName, timeout, DefaultClientResources.create());
  }

  /** Creates a Redis Cluster connection with custom ClientResources. */
  public RedisConnection(
      List<RedisURI> redisUris,
      String clientName,
      Duration timeout,
      ClientResources clientResources) {
    this.client = null;
    this.clusterClient = RedisClusterClient.create(clientResources, redisUris);
    this.isCluster = true;
    this.clientResources = clientResources;
    this.clientName = clientName;
    this.timeout = timeout;
  }

  /** Opens the command connection. */
  public void connect() {
    if (isCluster) {
      var clusterConn = clusterClient.connect(ByteArrayCodec.INSTANCE);
      this.commandConnection = clusterConn;
      this.clusterSyncCommands = clusterConn.sync();
    } else {
      var standaloneConn = client.connect(ByteArrayCodec.INSTANCE);
      this.commandConnection = standaloneConn;
      this.syncCommands = standaloneConn.sync();
    }
    configureConnection(commandConnection);
  }

  /** Opens the dedicated blocking connection for BZPOPMIN/XREAD BLOCK. */
  public void connectBlocking() {
    if (blockingConnection != null && blockingConnection.isOpen()) {
      return;
    }
    if (isCluster) {
      var clusterConn = clusterClient.connect(ByteArrayCodec.INSTANCE);
      this.blockingConnection = clusterConn;
    } else {
      var standaloneConn = client.connect(ByteArrayCodec.INSTANCE);
      this.blockingConnection = standaloneConn;
    }
    configureConnection(blockingConnection);
  }

  /** Configures a connection with client name and timeouts. */
  private void configureConnection(StatefulConnection<byte[], byte[]> conn) {
    conn.setAutoFlushCommands(true);
    if (clientName != null && !clientName.isEmpty()) {
      try {
        if (isCluster) {
          ((StatefulRedisClusterConnection<byte[], byte[]>) conn)
              .sync()
              .clientSetname(clientName.getBytes());
        } else {
          ((StatefulRedisConnection<byte[], byte[]>) conn)
              .sync()
              .clientSetname(clientName.getBytes());
        }
      } catch (Exception ignored) {
        // Client name setting may fail on some Redis versions
      }
    }
  }

  /** Gets the synchronous Redis commands for regular operations. */
  public RedisCommands<byte[], byte[]> sync() {
    if (syncCommands == null) {
      throw new IllegalStateException("Command connection not initialized. Call connect() first.");
    }
    return syncCommands;
  }

  /** Gets the synchronous Redis cluster commands. */
  public RedisClusterCommands<byte[], byte[]> clusterSync() {
    if (clusterSyncCommands == null) {
      throw new IllegalStateException(
          "Cluster command connection not initialized. Call connect() first.");
    }
    return clusterSyncCommands;
  }

  /** Gets the blocking connection for long-running operations. */
  public StatefulConnection<byte[], byte[]> blockingConnection() {
    if (blockingConnection == null || !blockingConnection.isOpen()) {
      throw new IllegalStateException(
          "Blocking connection not initialized. Call connectBlocking() first.");
    }
    return blockingConnection;
  }

  /** Gets the blocking connection's sync commands. */
  @SuppressWarnings("unchecked")
  public RedisCommands<byte[], byte[]> blockingSync() {
    if (isCluster) {
      return (RedisCommands<byte[], byte[]>)
          ((StatefulRedisClusterConnection<byte[], byte[]>) blockingConnection()).sync();
    } else {
      return ((StatefulRedisConnection<byte[], byte[]>) blockingConnection()).sync();
    }
  }

  /**
   * Loads a script into Redis and returns its SHA1.
   *
   * @param script Lua script content
   * @return SHA1 digest
   */
  public String scriptLoad(String script) {
    if (isCluster) {
      return clusterSyncCommands.scriptLoad(script);
    } else {
      return syncCommands.scriptLoad(script);
    }
  }

  /**
   * Executes a script by SHA1 with keys and args.
   *
   * @param sha1 Script SHA1
   * @param keys Keys array
   * @param args Args array
   * @return Result
   */
  public Object evalSha(String sha1, List<byte[]> keys, List<byte[]> args) {
    if (isCluster) {
      return clusterSyncCommands.evalsha(
          sha1, ScriptOutputType.VALUE, keys.toArray(new byte[0][]), args.toArray(new byte[0][]));
    } else {
      return syncCommands.evalsha(
          sha1, ScriptOutputType.VALUE, keys.toArray(new byte[0][]), args.toArray(new byte[0][]));
    }
  }

  /**
   * Executes a script directly with EVAL.
   *
   * @param script Lua script content
   * @param keys Keys array
   * @param args Args array
   * @return Result
   */
  public Object eval(String script, List<byte[]> keys, List<byte[]> args) {
    if (isCluster) {
      return clusterSyncCommands.eval(
          script, ScriptOutputType.VALUE, keys.toArray(new byte[0][]), args.toArray(new byte[0][]));
    } else {
      return syncCommands.eval(
          script, ScriptOutputType.VALUE, keys.toArray(new byte[0][]), args.toArray(new byte[0][]));
    }
  }

  /** Executes a script by SHA1 on the blocking connection. */
  public Object evalShaBlocking(String sha1, List<byte[]> keys, List<byte[]> args) {
    return blockingSync()
        .evalsha(
            sha1, ScriptOutputType.VALUE, keys.toArray(new byte[0][]), args.toArray(new byte[0][]));
  }

  /** Pings the server to check connectivity. */
  public boolean ping() {
    try {
      var result = isCluster ? clusterSyncCommands.ping() : syncCommands.ping();
      return "PONG".equals(result);
    } catch (Exception e) {
      return false;
    }
  }

  /** Waits until Redis is ready (ping succeeds). */
  public void waitUntilReady(Duration timeout, Duration interval) {
    var deadline = System.currentTimeMillis() + timeout.toMillis();
    var lastException = new AtomicReference<Exception>();

    while (System.currentTimeMillis() < deadline) {
      try {
        if (ping()) {
          return;
        }
      } catch (Exception e) {
        lastException.set(e);
      }
      try {
        Thread.sleep(interval.toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while waiting for Redis", e);
      }
    }
    throw new IllegalStateException("Redis not ready within " + timeout, lastException.get());
  }

  /**
   * Executes a command with NOSCRIPT fallback. Tries EVALSHA first, falls back to EVAL on NOSCRIPT
   * error.
   */
  public Object evalShaWithFallback(
      String sha1, String script, List<byte[]> keys, List<byte[]> args) {
    try {
      return evalSha(sha1, keys, args);
    } catch (RedisException e) {
      if (e.getMessage() != null && e.getMessage().contains("NOSCRIPT")) {
        // Script was flushed, reload and retry with EVAL
        return eval(script, keys, args);
      }
      throw e;
    }
  }

  /** Checks if this is a cluster connection. */
  public boolean isCluster() {
    return isCluster;
  }

  /** Gets the command connection (for advanced usage). */
  public StatefulConnection<byte[], byte[]> commandConnection() {
    return commandConnection;
  }

  /** Gets the script registry. */
  public LuaScriptRegistry getRegistry() {
    // This is a placeholder - the registry is managed externally
    // The LettuceScriptExecutor holds its own reference to the registry
    throw new UnsupportedOperationException("Registry is managed by LettuceScriptExecutor");
  }

  @Override
  public void close() {
    var exceptions = new ArrayList<Exception>();

    if (blockingConnection != null) {
      try {
        blockingConnection.close();
      } catch (Exception e) {
        exceptions.add(e);
      }
    }

    if (commandConnection != null) {
      try {
        commandConnection.close();
      } catch (Exception e) {
        exceptions.add(e);
      }
    }

    if (client != null) {
      try {
        client.shutdown();
      } catch (Exception e) {
        exceptions.add(e);
      }
    }

    if (clusterClient != null) {
      try {
        clusterClient.shutdown();
      } catch (Exception e) {
        exceptions.add(e);
      }
    }

    try {
      clientResources.shutdown();
    } catch (Exception e) {
      exceptions.add(e);
    }

    if (!exceptions.isEmpty()) {
      throw new IllegalStateException("Errors closing Redis connections", exceptions.get(0));
    }
  }

  /** Builder for RedisConnection. */
  public static class Builder {
    private String host = "localhost";
    private int port = 6379;
    private String password = null;
    private int database = 0;
    private String clientName = "bullmq-java";
    private Duration timeout = Duration.ofSeconds(5);
    private ClientResources clientResources = null;
    private List<RedisURI> clusterUris = null;
    private boolean useSsl = false;

    public Builder host(String host) {
      this.host = host;
      return this;
    }

    public Builder port(int port) {
      this.port = port;
      return this;
    }

    public Builder password(String password) {
      this.password = password;
      return this;
    }

    public Builder database(int database) {
      this.database = database;
      return this;
    }

    public Builder clientName(String clientName) {
      this.clientName = clientName;
      return this;
    }

    public Builder timeout(Duration timeout) {
      this.timeout = timeout;
      return this;
    }

    public Builder clientResources(ClientResources clientResources) {
      this.clientResources = clientResources;
      return this;
    }

    public Builder clusterUris(List<RedisURI> clusterUris) {
      this.clusterUris = clusterUris;
      return this;
    }

    public Builder useSsl(boolean useSsl) {
      this.useSsl = useSsl;
      return this;
    }

    public RedisConnection build() {
      RedisURI.Builder uriBuilder =
          RedisURI.Builder.redis(host, port).withDatabase(database).withTimeout(timeout);
      if (password != null) {
        uriBuilder.withPassword(password);
      }
      if (useSsl) {
        uriBuilder.withSsl(true);
      }

      if (clusterUris != null && !clusterUris.isEmpty()) {
        var conn =
            new RedisConnection(
                clusterUris,
                clientName,
                timeout,
                clientResources != null ? clientResources : DefaultClientResources.create());
        return conn;
      } else {
        var conn =
            new RedisConnection(
                uriBuilder.build(),
                clientName,
                timeout,
                clientResources != null ? clientResources : DefaultClientResources.create());
        return conn;
      }
    }
  }

  /** Static builder method. */
  public static Builder builder() {
    return new Builder();
  }
}
