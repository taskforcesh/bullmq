package io.github.taskforcesh.bullmq.backend.redis;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import io.lettuce.core.RedisException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.codec.RedisCodec;

/**
 * Typed script executor for Lettuce with EVALSHA and NOSCRIPT fallback. Provides type-safe script
 * execution returning RedisResult, List, Map, etc.
 */
public final class LettuceScriptExecutor {

  private final RedisConnection connection;
  private final LuaScriptRegistry registry;

  public LettuceScriptExecutor(RedisConnection connection, LuaScriptRegistry registry) {
    this.connection = connection;
    this.registry = registry;
  }

  /** Executes a script returning a single value. */
  public <T> T evalSha(
      String scriptName, RedisCodec<byte[], T> codec, List<byte[]> keys, List<byte[]> args) {
    var script = registry.require(scriptName);
    return evalShaInternal(script, codec, keys, args);
  }

  /** Executes a script returning a List. */
  public <T> List<T> evalShaList(
      String scriptName, RedisCodec<byte[], T> codec, List<byte[]> keys, List<byte[]> args) {
    var script = registry.require(scriptName);
    return evalShaListInternal(script, codec, keys, args);
  }

  /** Executes a script returning a Map. */
  public <K, V> Map<K, V> evalShaMap(
      String scriptName, RedisCodec<K, V> codec, List<byte[]> keys, List<byte[]> args) {
    var script = registry.require(scriptName);
    return evalShaMapInternal(script, codec, keys, args);
  }

  /** Executes a script returning a raw Redis result (Object). */
  public Object evalShaRaw(String scriptName, List<byte[]> keys, List<byte[]> args) {
    var script = registry.require(scriptName);
    return evalShaRawInternal(script, keys, args);
  }

  /**
   * Executes a script whose reply is an integer, using {@link ScriptOutputType#INTEGER}. Use this
   * instead of {@link #evalShaRaw} for scripts such as {@code updateData}, {@code extendLock} or
   * {@code moveToFinished} that return integer status codes: {@code MULTI} would return a {@link
   * Long} but the dedicated integer type fails loudly if the script contract changes.
   */
  public long evalShaInteger(String scriptName, List<byte[]> keys, List<byte[]> args) {
    var script = registry.require(scriptName);
    try {
      Object result = connection.evalSha(script.sha1, ScriptOutputType.INTEGER, keys, args);
      return result == null ? 0L : ((Number) result).longValue();
    } catch (RedisException e) {
      if (e.getMessage() != null && e.getMessage().contains("NOSCRIPT")) {
        registry.invalidate(script.name);
        Object result = connection.eval(script.content, ScriptOutputType.INTEGER, keys, args);
        return result == null ? 0L : ((Number) result).longValue();
      }
      throw e;
    }
  }

  /**
   * Executes a script returning the full raw result, without unwrapping the first element of a
   * multi-bulk reply. Use this for scripts that return several values or nested arrays (for example
   * {@code getCounts} or {@code getJobs}).
   */
  public Object evalShaRawFull(String scriptName, List<byte[]> keys, List<byte[]> args) {
    var script = registry.require(scriptName);
    return evalShaFullInternal(script, keys, args);
  }

  /** Executes a script with string keys/args returning the full raw result. */
  public Object evalShaRawFullString(String scriptName, List<String> keys, List<String> args) {
    return evalShaRawFull(
        scriptName,
        keys.stream().map(s -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toList(),
        args.stream().map(s -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toList());
  }

  /** Executes a script with string keys/args returning raw result. */
  public Object evalShaRawString(String scriptName, List<String> keys, List<String> args) {
    return evalShaRaw(
        scriptName,
        keys.stream().map(s -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toList(),
        args.stream().map(s -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toList());
  }

  /** Executes a script with string keys/args returning List<String>. */
  public List<String> evalShaStringList(String scriptName, List<String> keys, List<String> args) {
    var script = registry.require(scriptName);
    var result =
        evalShaRawInternal(
            script,
            keys.stream().map(s -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toList(),
            args.stream().map(s -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toList());
    return convertToStringList(result);
  }

  /** Executes a script with string keys/args returning List<Long>. */
  public List<Long> evalShaLongList(String scriptName, List<String> keys, List<String> args) {
    var script = registry.require(scriptName);
    var result =
        evalShaRawInternal(
            script,
            keys.stream().map(s -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toList(),
            args.stream().map(s -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toList());
    return convertToLongList(result);
  }

  /** Executes a script with string keys/args returning Map<String, String>. */
  public Map<String, String> evalShaStringMap(
      String scriptName, List<String> keys, List<String> args) {
    var script = registry.require(scriptName);
    var result =
        evalShaRawInternal(
            script,
            keys.stream().map(s -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toList(),
            args.stream().map(s -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toList());
    return convertToStringMap(result);
  }

  // Internal execution methods with NOSCRIPT fallback

  private <T> T evalShaInternal(
      LuaScriptRegistry.LuaScript script,
      RedisCodec<byte[], T> codec,
      List<byte[]> keys,
      List<byte[]> args) {
    var result = evalShaWithFallback(script, codec, keys, args);
    // With ScriptOutputType.MULTI, result is a List; extract first element for single-value scripts
    if (result instanceof List<?> list && !list.isEmpty()) {
      result = list.get(0);
    }
    if (result instanceof byte[] bytes) {
      return codec.decodeValue(ByteBuffer.wrap(bytes));
    }
    return codec.decodeValue((ByteBuffer) result);
  }

  private <T> List<T> evalShaListInternal(
      LuaScriptRegistry.LuaScript script,
      RedisCodec<byte[], T> codec,
      List<byte[]> keys,
      List<byte[]> args) {
    var result = evalShaWithFallback(script, codec, keys, args);
    // With ScriptOutputType.MULTI, result is already a List
    if (result instanceof List) {
      return decodeList(result, codec);
    }
    // Single value wrapped in list
    return decodeList(List.of(result), codec);
  }

  private <K, V> Map<K, V> evalShaMapInternal(
      LuaScriptRegistry.LuaScript script,
      RedisCodec<K, V> codec,
      List<byte[]> keys,
      List<byte[]> args) {
    var result = evalShaWithFallback(script, codec, keys, args);
    return decodeMap(result, codec);
  }

  private Object evalShaRawInternal(
      LuaScriptRegistry.LuaScript script, List<byte[]> keys, List<byte[]> args) {
    Object result = evalShaFullInternal(script, keys, args);
    // With ScriptOutputType.MULTI, result is a List; extract first element for single-value scripts
    if (result instanceof List<?> list && !list.isEmpty()) {
      return list.get(0);
    }
    return result;
  }

  private Object evalShaFullInternal(
      LuaScriptRegistry.LuaScript script, List<byte[]> keys, List<byte[]> args) {
    try {
      return connection.evalSha(script.sha1, ScriptOutputType.MULTI, keys, args);
    } catch (RedisException e) {
      if (e.getMessage() != null && e.getMessage().contains("NOSCRIPT")) {
        registry.invalidate(script.name);
        return connection.eval(script.content, ScriptOutputType.MULTI, keys, args);
      }
      throw e;
    }
  }

  private Object evalShaWithFallback(
      LuaScriptRegistry.LuaScript script,
      RedisCodec<?, ?> codec,
      List<byte[]> keys,
      List<byte[]> args) {
    try {
      return connection.evalSha(script.sha1, ScriptOutputType.MULTI, keys, args);
    } catch (RedisException e) {
      if (e.getMessage() != null && e.getMessage().contains("NOSCRIPT")) {
        registry.invalidate(script.name);
        return connection.eval(script.content, ScriptOutputType.MULTI, keys, args);
      }
      throw e;
    }
  }

  // Result conversion utilities

  @SuppressWarnings("unchecked")
  private <T> List<T> decodeList(Object result, RedisCodec<byte[], T> codec) {
    if (result == null) {
      return List.of();
    }
    if (result instanceof List<?> list) {
      return (List<T>)
          list.stream()
              .map(
                  item -> {
                    if (item instanceof byte[] bytes) {
                      return codec.decodeValue(ByteBuffer.wrap(bytes));
                    }
                    // For nested structures, return as-is (should not happen with ByteArrayCodec)
                    return (T) item;
                  })
              .toList();
    }
    if (result instanceof byte[] bytes) {
      return List.of(codec.decodeValue(ByteBuffer.wrap(bytes)));
    }
    return List.of();
  }

  @SuppressWarnings("unchecked")
  private <K, V> Map<K, V> decodeMap(Object result, RedisCodec<K, V> codec) {
    if (result == null) {
      return Map.of();
    }
    if (result instanceof Map<?, ?> map) {
      var decoded = new java.util.HashMap<K, V>();
      for (var entry : map.entrySet()) {
        K key =
            entry.getKey() instanceof byte[] kBytes
                ? codec.decodeKey(ByteBuffer.wrap(kBytes))
                : (K) entry.getKey();
        V value =
            entry.getValue() instanceof byte[] vBytes
                ? codec.decodeValue(ByteBuffer.wrap(vBytes))
                : (V) entry.getValue();
        decoded.put(key, value);
      }
      return decoded;
    }
    return Map.of();
  }

  private List<String> convertToStringList(Object result) {
    if (result == null) return List.of();
    if (result instanceof List<?> list) {
      return list.stream().map(this::toStringSafe).toList();
    }
    return List.of(toStringSafe(result));
  }

  private List<Long> convertToLongList(Object result) {
    if (result == null) return List.of();
    if (result instanceof List<?> list) {
      return list.stream().map(this::toLongSafe).toList();
    }
    return List.of(toLongSafe(result));
  }

  private Map<String, String> convertToStringMap(Object result) {
    if (result == null) return Map.of();
    if (result instanceof Map<?, ?> map) {
      var decoded = new java.util.HashMap<String, String>();
      for (var entry : map.entrySet()) {
        decoded.put(toStringSafe(entry.getKey()), toStringSafe(entry.getValue()));
      }
      return decoded;
    }
    return Map.of();
  }

  private String toStringSafe(Object obj) {
    if (obj == null) return null;
    if (obj instanceof byte[] bytes) {
      return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }
    return obj.toString();
  }

  private Long toLongSafe(Object obj) {
    if (obj == null) return null;
    if (obj instanceof Number num) {
      return num.longValue();
    }
    if (obj instanceof byte[] bytes) {
      return Long.parseLong(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
    }
    return Long.parseLong(obj.toString());
  }

  /** Async execution using Lettuce's async API. */
  public <T> CompletionStage<T> evalShaAsync(
      String scriptName, RedisCodec<byte[], T> codec, List<byte[]> keys, List<byte[]> args) {
    var script = registry.require(scriptName);
    return CompletableFuture.supplyAsync(() -> evalShaInternal(script, codec, keys, args));
  }

  /** Gets the underlying connection. */
  public RedisConnection getConnection() {
    return connection;
  }

  /** Gets the script registry. */
  public LuaScriptRegistry getRegistry() {
    return registry;
  }
}
