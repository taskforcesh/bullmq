package io.github.taskforcesh.bullmq.redis;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.protocol.ProtocolVersion;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Owns (or borrows) a Lettuce Redis connection and provides the single
 * entry point used by the Redis backend to execute the shared Lua commands.
 *
 * When constructed from an existing {@code StatefulRedisConnection} the
 * connection is treated as borrowed and is not disposed on {@code close()}.
 *
 * Supports both command connections and dedicated blocking connections
 * for {@code BZPOPMIN}/{@code XREAD BLOCK} operations.
 */
public final class RedisConnection implements AutoCloseable {

    private final boolean ownsConnection;
    private final boolean blocking;
    private final StatefulRedisConnection<byte[], byte[]> connection;
    private final RedisCommands<byte[], byte[]> syncCommands;
    private final ClientResources clientResources;
    private final RedisClient redisClient;

    private RedisConnection(StatefulRedisConnection<byte[], byte[]> connection,
                            boolean ownsConnection,
                            boolean blocking,
                            ClientResources clientResources,
                            RedisClient redisClient) {
        this.connection = connection;
        this.ownsConnection = ownsConnection;
        this.blocking = blocking;
        this.clientResources = clientResources;
        this.redisClient = redisClient;
        this.syncCommands = connection.sync();
    }

    /**
     * Creates a new Redis connection from a Redis URI string.
     *
     * @param uri the Redis URI (e.g., "redis://localhost:6379")
     * @param blocking whether this is a dedicated blocking connection
     * @return a CompletableFuture completing with the RedisConnection
     */
    public static CompletionStage<RedisConnection> createAsync(String uri, boolean blocking) {
        return createAsync(RedisURI.create(uri), blocking);
    }

    /**
     * Creates a new Redis connection from a RedisURI.
     *
     * @param redisUri the Redis URI
     * @param blocking whether this is a dedicated blocking connection
     * @return a CompletableFuture completing with the RedisConnection
     */
    public static CompletionStage<RedisConnection> createAsync(RedisURI redisUri, boolean blocking) {
        ClientResources resources = DefaultClientResources.builder().build();
        RedisClient client = RedisClient.create(resources, redisUri);

        // Configure timeouts for blocking connections
        if (blocking) {
            client.setOptions(io.lettuce.core.ClientOptions.builder()
                .commandTimeout(Duration.ofMinutes(5))
                .protocolVersion(ProtocolVersion.RESP3)
                .build());
        }

        return client.connectAsync(ByteArrayCodec.INSTANCE, redisUri)
            .thenApply(conn -> new RedisConnection(conn, true, blocking, resources, client))
            .toCompletableFuture();
    }

    /**
     * Creates a Redis connection from an existing Lettuce connection (borrowed).
     *
     * @param connection the existing connection
     * @param blocking whether this is a blocking connection
     * @return a new RedisConnection that does not own the connection
     */
    public static RedisConnection fromExisting(StatefulRedisConnection<byte[], byte[]> connection, boolean blocking) {
        return new RedisConnection(connection, false, blocking, null, null);
    }

    /**
     * Gets the synchronous Redis commands interface.
     *
     * @return the sync commands
     */
    public RedisCommands<byte[], byte[]> sync() {
        return syncCommands;
    }

    /**
     * Gets the underlying Lettuce connection.
     *
     * @return the stateful connection
     */
    public StatefulRedisConnection<byte[], byte[]> getConnection() {
        return connection;
    }

    /**
     * Pings the server to confirm the connection is ready.
     *
     * @return a completion stage that completes when the ping succeeds
     */
    public CompletionStage<Void> waitUntilReadyAsync() {
        return CompletableFuture.runAsync(() -> {
            syncCommands.ping();
        });
    }

    /**
     * Sets a human-readable client name on the underlying connection.
     *
     * @param name the client name
     * @return a completion stage
     */
    public CompletionStage<Void> setClientNameAsync(String name) {
        return CompletableFuture.runAsync(() -> {
            syncCommands.clientSetname(name);
        });
    }

    /**
     * Evaluates a Lua script by SHA1, falling back to EVAL on NOSCRIPT.
     *
     * @param script the Lua script to execute
     * @param keys the KEYS array
     * @param args the ARGV array
     * @return a completion stage with the result
     */
    public <T> CompletionStage<T> evalShaAsync(LuaScript script, byte[][] keys, byte[][] args) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                // Try EVALSHA first
                return (T) syncCommands.evalsha(script.content().getBytes(), keys.length, keys, args);
            } catch (Exception e) {
                // Fall back to EVAL if NOSCRIPT
                if (e.getMessage() != null && e.getMessage().contains("NOSCRIPT")) {
                    return (T) syncCommands.eval(script.content(), keys.length, keys, args);
                }
                throw e;
            }
        });
    }

    /**
     * Evaluates a Lua script directly with EVAL.
     *
     * @param script the Lua script content
     * @param keys the KEYS array
     * @param args the ARGV array
     * @return a completion stage with the result
     */
    public <T> CompletionStage<T> evalAsync(String script, byte[][] keys, byte[][] args) {
        return CompletableFuture.supplyAsync(() ->
            (T) syncCommands.eval(script, keys.length, keys, args)
        );
    }

    /**
     * Executes a blocking BZPOPMIN command.
     *
     * @param key the sorted set key
     * @param timeoutSeconds the timeout in seconds
     * @return a completion stage with the result (key, member, score) or null
     */
    public CompletionStage<byte[][]> bzpopminAsync(byte[] key, double timeoutSeconds) {
        return CompletableFuture.supplyAsync(() -> {
            // Lettuce doesn't have direct BZPOPMIN with timeout in sync API
            // Use the async API with a timeout
            var future = connection.async().bzpopmin(Duration.ofSeconds((long) timeoutSeconds), key);
            try {
                return future.get();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    /**
     * Executes a blocking XREAD command.
     *
     * @param streams the stream keys
     * @param ids the stream IDs to read from
     * @param timeoutMs the timeout in milliseconds
     * @param count the maximum count per stream
     * @return a completion stage with the stream results
     */
    public CompletionStage<io.lettuce.core.StreamReadResult<byte[], byte[]>> xreadAsync(
            byte[][] streams, byte[][] ids, long timeoutMs, long count) {
        return CompletableFuture.supplyAsync(() -> {
            var args = io.lettuce.core.XReadArgs.Builder
                .block(Duration.ofMillis(timeoutMs))
                .count(count)
                .build();
            var future = connection.async().xread(args, streams, ids);
            try {
                return future.get();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    /**
     * Checks if this is a blocking connection.
     *
     * @return true if blocking connection
     */
    public boolean isBlocking() {
        return blocking;
    }

    @Override
    public void close() {
        close(true);
    }

    /**
     * Closes the connection.
     *
     * @param allowCommandsToComplete if false, aborts in-flight blocking commands immediately
     */
    public void close(boolean allowCommandsToComplete) {
        if (ownsConnection) {
            if (!allowCommandsToComplete) {
                // Force close - abort any blocking operations
                connection.close();
            } else {
                connection.closeAsync().awaitUninterruptibly();
            }
            if (redisClient != null) {
                redisClient.shutdownAsync().awaitUninterruptibly();
            }
            if (clientResources != null) {
                clientResources.shutdownAsync().awaitUninterruptibly();
            }
        }
    }
}