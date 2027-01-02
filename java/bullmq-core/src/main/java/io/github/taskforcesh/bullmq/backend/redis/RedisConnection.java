package io.github.taskforcesh.bullmq.backend.redis;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulConnection;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.api.sync.RedisHashCommands;
import io.lettuce.core.api.sync.RedisKeyCommands;
import io.lettuce.core.api.sync.RedisListCommands;
import io.lettuce.core.api.sync.RedisScriptingCommands;
import io.lettuce.core.api.sync.RedisServerCommands;
import io.lettuce.core.api.sync.RedisSetCommands;
import io.lettuce.core.api.sync.RedisSortedSetCommands;
import io.lettuce.core.api.sync.RedisStreamCommands;
import io.lettuce.core.api.sync.RedisStringCommands;
import io.lettuce.core.cluster.ClusterClientOptions;
import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection;
import io.lettuce.core.cluster.api.sync.RedisClusterCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import io.lettuce.core.resource.Delay;

/**
 * Redis connection wrapper for Lettuce. Manages the command connection plus a dedicated blocking
 * connection for BZPOPMIN/XREAD BLOCK.
 *
 * <p>Command access is exposed through the individual command interfaces ({@link RedisKeyCommands},
 * {@link RedisHashCommands}, ...) so the same call sites work for standalone and cluster
 * connections: both {@code RedisCommands} and {@code RedisClusterCommands} implement them.
 */
public final class RedisConnection implements AutoCloseable {

  private final RedisClient client;
  private final RedisClusterClient clusterClient;
  private final boolean isCluster;
  private final ClientResources clientResources;
  private final String clientName;
  private final Duration timeout;
  private final RedisURI redisUri;
  private final List<RedisURI> redisUris;
  private final ConnectionConfig config;
  private final ClientOptions clientOptions;

  private volatile StatefulConnection<byte[], byte[]> commandConnection;
  private volatile StatefulConnection<byte[], byte[]> blockingConnection;
  private volatile RedisCommands<byte[], byte[]> syncCommands;
  private volatile RedisClusterCommands<byte[], byte[]> clusterSyncCommands;

  private final Object connectLock = new Object();
  private final Object blockingConnectLock = new Object();
  private final AtomicBoolean closed = new AtomicBoolean(false);

  /** Creates a standalone Redis connection. */
  public RedisConnection(RedisURI redisUri, String clientName, Duration timeout) {
    this(
        redisUri,
        clientName,
        timeout,
        DefaultClientResources.create(),
        ConnectionConfig.defaults());
  }

  /** Creates a standalone Redis connection with custom ClientResources. */
  public RedisConnection(
      RedisURI redisUri, String clientName, Duration timeout, ClientResources clientResources) {
    this(redisUri, clientName, timeout, clientResources, ConnectionConfig.defaults());
  }

  private RedisConnection(
      RedisURI redisUri,
      String clientName,
      Duration timeout,
      ClientResources clientResources,
      ConnectionConfig config) {
    if (timeout == null || timeout.isNegative() || timeout.isZero()) {
      throw new IllegalArgumentException("timeout must be positive");
    }
    this.client = RedisClient.create(clientResources, redisUri);
    this.clusterClient = null;
    this.isCluster = false;
    this.clientResources = clientResources;
    this.clientName = clientName;
    this.timeout = timeout;
    this.redisUri = redisUri;
    this.redisUris = null;
    this.config = config;
    this.clientOptions = config.toClientOptions(false);
    this.client.setOptions(clientOptions);
  }

  /** Creates a Redis Cluster connection. */
  public RedisConnection(List<RedisURI> redisUris, String clientName, Duration timeout) {
    this(
        redisUris,
        clientName,
        timeout,
        DefaultClientResources.create(),
        ConnectionConfig.defaults());
  }

  /** Creates a Redis Cluster connection with custom ClientResources. */
  public RedisConnection(
      List<RedisURI> redisUris,
      String clientName,
      Duration timeout,
      ClientResources clientResources) {
    this(redisUris, clientName, timeout, clientResources, ConnectionConfig.defaults());
  }

  private RedisConnection(
      List<RedisURI> redisUris,
      String clientName,
      Duration timeout,
      ClientResources clientResources,
      ConnectionConfig config) {
    if (timeout == null || timeout.isNegative() || timeout.isZero()) {
      throw new IllegalArgumentException("timeout must be positive");
    }
    this.client = null;
    this.clusterClient = RedisClusterClient.create(clientResources, redisUris);
    this.isCluster = true;
    this.clientResources = clientResources;
    this.clientName = clientName;
    this.timeout = timeout;
    this.redisUri = null;
    this.redisUris = List.copyOf(redisUris);
    this.config = config;
    this.clientOptions = config.toClientOptions(true);
    this.clusterClient.setOptions((ClusterClientOptions) clientOptions);
  }

  /**
   * Opens a new independent blocking connection to the same Redis server or cluster. Used by
   * long-lived blocking readers such as {@link io.github.taskforcesh.bullmq.QueueEvents} so closing
   * one reader never interrupts the command or blocking connection of the owning queue.
   *
   * @param clientNameSuffix suffix appended to the configured client name
   * @return a new connected {@code RedisConnection} with its blocking connection open
   */
  public RedisConnection newDedicatedConnection(String clientNameSuffix) {
    String name =
        (clientName != null ? clientName : "bullmq")
            + (clientNameSuffix != null ? clientNameSuffix : "");
    ClientResources resources = createClientResources(config);
    RedisConnection dedicated =
        isCluster
            ? new RedisConnection(redisUris, name, timeout, resources, config)
            : new RedisConnection(redisUri, name, timeout, resources, config);
    dedicated.connectBlocking();
    return dedicated;
  }

  /** Returns the Lettuce client options applied to this connection (used by tests). */
  ClientOptions clientOptions() {
    return clientOptions;
  }

  ClientOptions.DisconnectedBehavior disconnectedBehavior() {
    return clientOptions.getDisconnectedBehavior();
  }

  /** Returns whether this connection has been closed. */
  public boolean isClosed() {
    return closed.get();
  }

  /** Closes only the blocking connection, interrupting any in-flight blocking command. */
  public void closeBlocking() {
    synchronized (blockingConnectLock) {
      if (blockingConnection != null) {
        try {
          blockingConnection.close();
        } catch (Exception ignored) {
          // Best effort: the connection may already be broken.
        }
        blockingConnection = null;
      }
    }
  }

  /**
   * Opens the command connection. Idempotent and synchronized: repeated calls (for example from the
   * Spring starter) reuse the existing connection instead of leaking a new one.
   */
  public void connect() {
    if (closed.get()) {
      throw new IllegalStateException("Redis connection is closed");
    }
    if (commandConnection != null && commandConnection.isOpen()) {
      return;
    }
    synchronized (connectLock) {
      if (commandConnection != null && commandConnection.isOpen()) {
        return;
      }
      if (isCluster) {
        var clusterConn = clusterClient.connect(ByteArrayCodec.INSTANCE);
        configureConnection(clusterConn);
        this.clusterSyncCommands = clusterConn.sync();
        this.commandConnection = clusterConn;
      } else {
        var standaloneConn = client.connect(ByteArrayCodec.INSTANCE);
        configureConnection(standaloneConn);
        this.syncCommands = standaloneConn.sync();
        this.commandConnection = standaloneConn;
      }
    }
  }

  /** Opens the dedicated blocking connection for BZPOPMIN/XREAD BLOCK. */
  public void connectBlocking() {
    if (closed.get()) {
      throw new IllegalStateException("Redis connection is closed");
    }
    if (blockingConnection != null && blockingConnection.isOpen()) {
      return;
    }
    synchronized (blockingConnectLock) {
      if (blockingConnection != null && blockingConnection.isOpen()) {
        return;
      }
      configureConnection(openConnection());
    }
  }

  private StatefulConnection<byte[], byte[]> openConnection() {
    StatefulConnection<byte[], byte[]> conn =
        isCluster
            ? clusterClient.connect(ByteArrayCodec.INSTANCE)
            : client.connect(ByteArrayCodec.INSTANCE);
    this.blockingConnection = conn;
    return conn;
  }

  /** Configures a connection with client name and auto-flush. */
  private void configureConnection(StatefulConnection<byte[], byte[]> conn) {
    conn.setAutoFlushCommands(true);
    if (clientName != null && !clientName.isEmpty()) {
      try {
        clientSetname(conn, clientName);
      } catch (Exception ignored) {
        // Client name setting may fail on some Redis versions/proxies
      }
    }
  }

  private void clientSetname(StatefulConnection<byte[], byte[]> conn, String name) {
    byte[] encoded = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    if (conn instanceof StatefulRedisClusterConnection<byte[], byte[]> clusterConn) {
      clusterConn.sync().clientSetname(encoded);
    } else {
      ((StatefulRedisConnection<byte[], byte[]>) conn).sync().clientSetname(encoded);
    }
  }

  private void requireConnected() {
    if (commandConnection == null) {
      throw new IllegalStateException("Command connection not initialized. Call connect() first.");
    }
  }

  // ------------------------------------------------------------------
  // Typed command access (works for standalone and cluster connections)
  // ------------------------------------------------------------------

  public RedisKeyCommands<byte[], byte[]> keys() {
    requireConnected();
    return isCluster ? clusterSyncCommands : syncCommands;
  }

  public RedisHashCommands<byte[], byte[]> hashes() {
    requireConnected();
    return isCluster ? clusterSyncCommands : syncCommands;
  }

  public RedisListCommands<byte[], byte[]> lists() {
    requireConnected();
    return isCluster ? clusterSyncCommands : syncCommands;
  }

  public RedisSortedSetCommands<byte[], byte[]> zsets() {
    requireConnected();
    return isCluster ? clusterSyncCommands : syncCommands;
  }

  public RedisSetCommands<byte[], byte[]> sets() {
    requireConnected();
    return isCluster ? clusterSyncCommands : syncCommands;
  }

  public RedisStringCommands<byte[], byte[]> strings() {
    requireConnected();
    return isCluster ? clusterSyncCommands : syncCommands;
  }

  public RedisStreamCommands<byte[], byte[]> streams() {
    requireConnected();
    return isCluster ? clusterSyncCommands : syncCommands;
  }

  public RedisServerCommands<byte[], byte[]> server() {
    requireConnected();
    return isCluster ? clusterSyncCommands : syncCommands;
  }

  public RedisScriptingCommands<byte[], byte[]> scripting() {
    requireConnected();
    return isCluster ? clusterSyncCommands : syncCommands;
  }

  /** FLUSHALL helper (tests/admin). */
  public String flushAll() {
    return server().flushall();
  }

  /** SCRIPT FLUSH helper (tests/admin). */
  public String scriptFlush() {
    return scripting().scriptFlush();
  }

  /** EXPIRE helper. */
  public boolean expire(byte[] key, long seconds) {
    return keys().expire(key, seconds);
  }

  /**
   * Returns the standalone command connection for MULTI/EXEC flows, or {@code null} in cluster mode
   * (where cross-queue transactions are not atomic).
   */
  public StatefulRedisConnection<byte[], byte[]> standaloneCommandConnection() {
    requireConnected();
    return isCluster ? null : (StatefulRedisConnection<byte[], byte[]>) commandConnection;
  }

  /** Gets the blocking connection for long-running operations. */
  public StatefulConnection<byte[], byte[]> blockingConnection() {
    if (blockingConnection == null || !blockingConnection.isOpen()) {
      throw new IllegalStateException(
          "Blocking connection not initialized. Call connectBlocking() first.");
    }
    return blockingConnection;
  }

  /** Gets the blocking connection's command interfaces (for BZPOPMIN/XREAD BLOCK). */
  public RedisStreamCommands<byte[], byte[]> blockingStreams() {
    var conn = blockingConnection();
    if (conn instanceof StatefulRedisClusterConnection<byte[], byte[]> clusterConn) {
      return clusterConn.sync();
    }
    return ((StatefulRedisConnection<byte[], byte[]>) conn).sync();
  }

  /** Gets the blocking connection's list commands (for BZPOPMIN). */
  public RedisListCommands<byte[], byte[]> blockingLists() {
    var conn = blockingConnection();
    if (conn instanceof StatefulRedisClusterConnection<byte[], byte[]> clusterConn) {
      return clusterConn.sync();
    }
    return ((StatefulRedisConnection<byte[], byte[]>) conn).sync();
  }

  /** Gets the blocking connection's sorted set commands (for BZPOPMIN on the marker key). */
  public RedisSortedSetCommands<byte[], byte[]> blockingZsets() {
    var conn = blockingConnection();
    if (conn instanceof StatefulRedisClusterConnection<byte[], byte[]> clusterConn) {
      return clusterConn.sync();
    }
    return ((StatefulRedisConnection<byte[], byte[]>) conn).sync();
  }

  /**
   * Loads a script into Redis and returns its SHA1.
   *
   * @param script Lua script content
   * @return SHA1 digest
   */
  public String scriptLoad(String script) {
    requireConnected();
    return isCluster ? clusterSyncCommands.scriptLoad(script) : syncCommands.scriptLoad(script);
  }

  /**
   * Executes a script by SHA1 with keys and args, using the given reply type.
   *
   * @param sha1 Script SHA1
   * @param type Reply type expected from the script
   * @param keys Keys array
   * @param args Args array
   * @return Raw reply
   */
  public Object evalSha(String sha1, ScriptOutputType type, List<byte[]> keys, List<byte[]> args) {
    requireConnected();
    byte[][] keyArray = keys.toArray(new byte[0][]);
    byte[][] argArray = args.toArray(new byte[0][]);
    return isCluster
        ? clusterSyncCommands.evalsha(sha1, type, keyArray, argArray)
        : syncCommands.evalsha(sha1, type, keyArray, argArray);
  }

  /**
   * Executes a script directly with EVAL, using the given reply type.
   *
   * @param script Lua script content
   * @param type Reply type expected from the script
   * @param keys Keys array
   * @param args Args array
   * @return Raw reply
   */
  public Object eval(String script, ScriptOutputType type, List<byte[]> keys, List<byte[]> args) {
    requireConnected();
    byte[][] keyArray = keys.toArray(new byte[0][]);
    byte[][] argArray = args.toArray(new byte[0][]);
    return isCluster
        ? clusterSyncCommands.eval(script, type, keyArray, argArray)
        : syncCommands.eval(script, type, keyArray, argArray);
  }

  /** Executes a script by SHA1 on the blocking connection. */
  public Object evalShaBlocking(
      String sha1, ScriptOutputType type, List<byte[]> keys, List<byte[]> args) {
    var conn = blockingConnection();
    byte[][] keyArray = keys.toArray(new byte[0][]);
    byte[][] argArray = args.toArray(new byte[0][]);
    if (conn instanceof StatefulRedisClusterConnection<byte[], byte[]> clusterConn) {
      return clusterConn.sync().evalsha(sha1, type, keyArray, argArray);
    }
    return ((StatefulRedisConnection<byte[], byte[]>) conn)
        .sync()
        .evalsha(sha1, type, keyArray, argArray);
  }

  /** Pings the server to check connectivity. */
  public boolean ping() {
    try {
      requireConnected();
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

  /** Checks if this is a cluster connection. */
  public boolean isCluster() {
    return isCluster;
  }

  /** Gets the command connection (for advanced usage). */
  public StatefulConnection<byte[], byte[]> commandConnection() {
    return commandConnection;
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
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

  /** Mapped subset of {@link ConnectionOptions} applied to Lettuce clients. */
  record ConnectionConfig(
      boolean enableOfflineQueue,
      boolean enableReadyCheck,
      ConnectionOptions.RetryStrategy retryStrategy) {

    ConnectionConfig {
      if (retryStrategy != null) {
        if (retryStrategy.maxRetries < 0) {
          throw new IllegalArgumentException("retryStrategy.maxRetries must be zero or positive");
        }
        if (retryStrategy.retryDelay == null
            || retryStrategy.retryDelay.isNegative()
            || retryStrategy.retryDelay.isZero()) {
          throw new IllegalArgumentException("retryStrategy.retryDelay must be positive");
        }
      }
    }

    static ConnectionConfig defaults() {
      return new ConnectionConfig(true, true, null);
    }

    boolean autoReconnect() {
      return retryStrategy == null || retryStrategy.maxRetries > 0;
    }

    ClientOptions toClientOptions(boolean cluster) {
      var disconnectedBehavior =
          enableOfflineQueue
              ? ClientOptions.DisconnectedBehavior.ACCEPT_COMMANDS
              : ClientOptions.DisconnectedBehavior.REJECT_COMMANDS;
      if (cluster) {
        return ClusterClientOptions.builder()
            .disconnectedBehavior(disconnectedBehavior)
            .pingBeforeActivateConnection(enableReadyCheck)
            .autoReconnect(autoReconnect())
            .build();
      }
      return ClientOptions.builder()
          .disconnectedBehavior(disconnectedBehavior)
          .pingBeforeActivateConnection(enableReadyCheck)
          .autoReconnect(autoReconnect())
          .build();
    }
  }

  private static ClientResources createClientResources(ConnectionConfig config) {
    if (config.retryStrategy() == null) {
      return DefaultClientResources.create();
    }
    return DefaultClientResources.builder()
        .reconnectDelay(reconnectDelay(config.retryStrategy()))
        .build();
  }

  /**
   * Builds a fixed-delay reconnect strategy bounded by {@code maxRetries}. Lettuce has no reconnect
   * stop callback, so attempts beyond the bound are postponed for the largest timer-safe duration.
   */
  static Delay reconnectDelay(ConnectionOptions.RetryStrategy retryStrategy) {
    Duration delay = retryStrategy.retryDelay;
    int maxAttempts = retryStrategy.maxRetries;
    return new Delay() {
      @Override
      public Duration createDelay(long attempt) {
        if (maxAttempts > 0 && attempt > maxAttempts) {
          return Duration.ofMillis(2_000_000_000L);
        }
        return delay;
      }
    };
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
    private String sentinelMaster = null;
    private List<RedisURI> sentinelUris = null;
    private boolean enableOfflineQueue = true;
    private boolean enableReadyCheck = true;
    private ConnectionOptions.RetryStrategy retryStrategy = null;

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

    public Builder sentinelMaster(String sentinelMaster) {
      this.sentinelMaster = sentinelMaster;
      return this;
    }

    public Builder sentinelUris(List<RedisURI> sentinelUris) {
      this.sentinelUris = sentinelUris;
      return this;
    }

    public Builder enableOfflineQueue(boolean enableOfflineQueue) {
      this.enableOfflineQueue = enableOfflineQueue;
      return this;
    }

    public Builder enableReadyCheck(boolean enableReadyCheck) {
      this.enableReadyCheck = enableReadyCheck;
      return this;
    }

    public Builder retryStrategy(ConnectionOptions.RetryStrategy retryStrategy) {
      this.retryStrategy = retryStrategy;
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

      var config = new ConnectionConfig(enableOfflineQueue, enableReadyCheck, retryStrategy);
      var resources = clientResources != null ? clientResources : createClientResources(config);

      if (clusterUris != null && !clusterUris.isEmpty()) {
        return new RedisConnection(clusterUris, clientName, timeout, resources, config);
      }
      if (sentinelMaster != null && sentinelUris != null && !sentinelUris.isEmpty()) {
        var sentinelBuilder =
            RedisURI.Builder.sentinel(host, port, sentinelMaster).withTimeout(timeout);
        for (var sentinel : sentinelUris) {
          sentinelBuilder.withSentinel(sentinel.getHost(), sentinel.getPort());
        }
        if (password != null) {
          sentinelBuilder.withPassword(password);
        }
        if (useSsl) {
          sentinelBuilder.withSsl(true);
        }
        return new RedisConnection(sentinelBuilder.build(), clientName, timeout, resources, config);
      }
      return new RedisConnection(uriBuilder.build(), clientName, timeout, resources, config);
    }
  }

  /** Static builder method. */
  public static Builder builder() {
    return new Builder();
  }
}
