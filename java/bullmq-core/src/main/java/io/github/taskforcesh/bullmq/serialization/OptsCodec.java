package io.github.taskforcesh.bullmq.serialization;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;

import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.KeepJobs;

/**
 * MessagePack codec for job options with reference (Node.js/C#) parity.
 *
 * <p>Only a small set of option names are shortened when persisted: {@code de}, {@code fpof},
 * {@code cpof}, {@code idof}, {@code rdof} and {@code kl}. Every other option is stored under its
 * long name. The storage map always carries {@code attempts} and {@code delay}, even when zero,
 * matching the reference runtimes.
 *
 * <p>MessagePack is handled by {@link MessagePackSerializer} (msgpack-core) instead of
 * jackson-dataformat-msgpack, whose parser is tightly coupled to the Jackson core version.
 */
public final class OptsCodec {

  private static final ObjectMapper JSON_MAPPER = createJsonMapper();
  private static final MessagePackSerializer MSGPACK = new MessagePackSerializer();

  private static ObjectMapper createJsonMapper() {
    var mapper = new ObjectMapper();
    mapper.registerModule(new ParameterNamesModule());
    mapper.registerModule(new Jdk8Module());
    mapper.registerModule(new JavaTimeModule());
    mapper.configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false);
    mapper.configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, true);
    return mapper;
  }

  /**
   * Encodes an object to MessagePack bytes.
   *
   * @param value Object to encode
   * @return MessagePack bytes
   */
  public byte[] encode(Object value) {
    return MSGPACK.serialize(value);
  }

  /**
   * Decodes MessagePack bytes to an object.
   *
   * @param bytes MessagePack bytes
   * @param type Target type (currently {@link Map} or {@link java.util.List})
   * @return Decoded object
   */
  public <T> T decode(byte[] bytes, Class<T> type) {
    return MSGPACK.deserialize(bytes, type);
  }

  /**
   * Decodes MessagePack bytes to a map.
   *
   * @param bytes MessagePack bytes
   * @return Decoded map
   */
  @SuppressWarnings("unchecked")
  public Map<String, Object> decodeToMap(byte[] bytes) {
    return (Map<String, Object>) MSGPACK.deserialize(bytes, Map.class);
  }

  /**
   * Encodes an object to JSON string.
   *
   * @param value Object to encode
   * @return JSON string
   */
  public String encodeJson(Object value) {
    try {
      return JSON_MAPPER.writeValueAsString(value);
    } catch (IOException e) {
      throw new SerializationException("Failed to encode to JSON", e);
    }
  }

  /**
   * Decodes JSON string to an object.
   *
   * @param json JSON string
   * @param type Target type
   * @return Decoded object
   */
  public <T> T decodeJson(String json, Class<T> type) {
    try {
      return JSON_MAPPER.readValue(json, type);
    } catch (IOException e) {
      throw new SerializationException("Failed to decode from JSON", e);
    }
  }

  /**
   * Builds the storage options map (long forms) from strongly-typed options, matching the reference
   * runtimes: {@code attempts} and {@code delay} are always present, other options only when
   * non-default.
   *
   * @param opts Job options
   * @return ordered map of storage option names to values
   */
  public Map<String, Object> toStorageMap(JobsOptions opts) {
    var map = new LinkedHashMap<String, Object>();

    map.put("attempts", opts.attempts != null ? opts.attempts : 0);
    map.put("delay", opts.delay != null ? opts.delay : 0L);

    if (opts.priority != null && opts.priority != 0) {
      map.put("priority", opts.priority);
    }
    if (opts.backoff != null) {
      map.put("backoff", normalizeBackoff(opts.backoff));
    }
    if (Boolean.TRUE.equals(opts.lifo)) {
      map.put("lifo", true);
    }
    if (opts.removeOnComplete != null) {
      map.put("removeOnComplete", normalizeRemove(opts.removeOnComplete));
    }
    if (opts.removeOnFail != null) {
      map.put("removeOnFail", normalizeRemove(opts.removeOnFail));
    }
    if (opts.keepLogs != null) {
      map.put("keepLogs", opts.keepLogs);
    }
    if (opts.deduplication != null) {
      map.put("deduplication", deduplicationToMap(opts.deduplication));
    }
    if (Boolean.TRUE.equals(opts.failParentOnFailure)) {
      map.put("failParentOnFailure", true);
    }
    if (Boolean.TRUE.equals(opts.continueParentOnFailure)) {
      map.put("continueParentOnFailure", true);
    }
    if (Boolean.TRUE.equals(opts.ignoreDependencyOnFailure)) {
      map.put("ignoreDependencyOnFailure", true);
    }
    if (Boolean.TRUE.equals(opts.removeDependencyOnFailure)) {
      map.put("removeDependencyOnFailure", true);
    }

    return map;
  }

  /** Long option name to short persisted name. */
  private static final Map<String, String> ENCODE_MAP =
      Map.of(
          "deduplication", "de",
          "failParentOnFailure", "fpof",
          "continueParentOnFailure", "cpof",
          "ignoreDependencyOnFailure", "idof",
          "removeDependencyOnFailure", "rdof",
          "keepLogs", "kl");

  /** Short persisted name to long option name. */
  private static final Map<String, String> DECODE_MAP =
      Map.of(
          "de", "deduplication",
          "fpof", "failParentOnFailure",
          "cpof", "continueParentOnFailure",
          "idof", "ignoreDependencyOnFailure",
          "rdof", "removeDependencyOnFailure",
          "kl", "keepLogs");

  /** Applies short-form encoding to the keys of an options map. */
  public Map<String, Object> encodeOptsKeys(Map<String, Object> opts) {
    var encoded = new LinkedHashMap<String, Object>();
    for (var entry : opts.entrySet()) {
      encoded.put(ENCODE_MAP.getOrDefault(entry.getKey(), entry.getKey()), entry.getValue());
    }
    return encoded;
  }

  /** Applies short-form decoding to the keys of an options map. */
  public Map<String, Object> decodeOptsKeys(Map<String, Object> opts) {
    var decoded = new LinkedHashMap<String, Object>();
    for (var entry : opts.entrySet()) {
      decoded.put(DECODE_MAP.getOrDefault(entry.getKey(), entry.getKey()), entry.getValue());
    }
    return decoded;
  }

  /**
   * Encodes job options to MessagePack bytes using the reference short names and defaults.
   *
   * @param opts Job options
   * @return MessagePack bytes
   */
  public byte[] encodeJobOpts(JobsOptions opts) {
    return encode(encodeOptsKeys(toStorageMap(opts)));
  }

  /**
   * Decodes job options from MessagePack bytes, accepting both long and short names.
   *
   * @param bytes MessagePack bytes
   * @return Job options
   */
  public JobsOptions decodeJobOpts(byte[] bytes) {
    return mapToJobsOptions(decodeOptsKeys(decodeToMap(bytes)));
  }

  /** Converts a (long-name) map to JobsOptions. */
  @SuppressWarnings("unchecked")
  private JobsOptions mapToJobsOptions(Map<String, Object> map) {
    var builder = JobsOptions.builder();

    if (map.containsKey("priority")) builder.priority(number(map.get("priority")).intValue());
    if (map.containsKey("delay")) builder.delay(number(map.get("delay")).longValue());
    if (map.containsKey("attempts")) builder.attempts(number(map.get("attempts")).intValue());
    if (map.containsKey("backoff")) builder.backoff(mapToBackoff(map.get("backoff")));
    if (map.containsKey("lifo")) builder.lifo(booleanValue(map.get("lifo")));
    if (map.containsKey("removeOnComplete"))
      builder.removeOnComplete(mapToRemove(map.get("removeOnComplete")));
    if (map.containsKey("removeOnFail")) builder.removeOnFail(mapToRemove(map.get("removeOnFail")));
    if (map.containsKey("keepLogs")) builder.keepLogs(number(map.get("keepLogs")).intValue());
    if (map.containsKey("stackTraceLimit"))
      builder.stackTraceLimit(number(map.get("stackTraceLimit")).intValue());
    if (map.containsKey("sizeLimit")) builder.sizeLimit(number(map.get("sizeLimit")).longValue());
    if (map.containsKey("deduplication"))
      builder.deduplication(
          mapToDeduplicationOptions((Map<String, Object>) map.get("deduplication")));
    if (map.containsKey("failParentOnFailure"))
      builder.failParentOnFailure(booleanValue(map.get("failParentOnFailure")));
    if (map.containsKey("continueParentOnFailure"))
      builder.continueParentOnFailure(booleanValue(map.get("continueParentOnFailure")));
    if (map.containsKey("ignoreDependencyOnFailure"))
      builder.ignoreDependencyOnFailure(booleanValue(map.get("ignoreDependencyOnFailure")));
    if (map.containsKey("removeDependencyOnFailure"))
      builder.removeDependencyOnFailure(booleanValue(map.get("removeDependencyOnFailure")));

    return builder.build();
  }

  private Object normalizeBackoff(Object backoff) {
    if (backoff instanceof BackoffOptions bo) {
      var map = new LinkedHashMap<String, Object>();
      map.put("type", bo.type);
      map.put("delay", bo.delay);
      if (bo.jitter != 0) {
        map.put("jitter", bo.jitter);
      }
      return map;
    }
    return backoff;
  }

  private Object normalizeRemove(Object remove) {
    if (remove instanceof KeepJobs keep) {
      var map = new LinkedHashMap<String, Object>();
      if (keep.count != null) map.put("count", keep.count);
      if (keep.age != null) map.put("age", keep.age);
      if (keep.limit != null) map.put("limit", keep.limit);
      return map;
    }
    return remove;
  }

  private Map<String, Object> deduplicationToMap(DeduplicationOptions dedup) {
    var map = new LinkedHashMap<String, Object>();
    map.put("id", dedup.id);
    if (dedup.ttl != null) map.put("ttl", dedup.ttl);
    if (dedup.extend != null) map.put("extend", dedup.extend);
    if (dedup.replace != null) map.put("replace", dedup.replace);
    if (dedup.reschedule != null) map.put("reschedule", dedup.reschedule);
    if (dedup.keepLastIfActive != null) map.put("keepLastIfActive", dedup.keepLastIfActive);
    return map;
  }

  @SuppressWarnings("unchecked")
  private Object mapToBackoff(Object value) {
    if (!(value instanceof Map<?, ?> map)) {
      return value;
    }
    var builder = BackoffOptions.builder();
    if (map.containsKey("type")) builder.type((String) map.get("type"));
    if (map.containsKey("delay")) builder.delay(number(map.get("delay")).longValue());
    if (map.containsKey("jitter")) builder.jitter(number(map.get("jitter")).doubleValue());
    return builder.build();
  }

  @SuppressWarnings("unchecked")
  private Object mapToRemove(Object value) {
    if (!(value instanceof Map<?, ?> map)) {
      return value;
    }
    var builder = KeepJobs.builder();
    if (map.containsKey("count")) builder.count(number(map.get("count")).intValue());
    if (map.containsKey("age")) builder.age(number(map.get("age")).longValue());
    if (map.containsKey("limit")) builder.limit(number(map.get("limit")).intValue());
    return builder.build();
  }

  @SuppressWarnings("unchecked")
  private DeduplicationOptions mapToDeduplicationOptions(Map<String, Object> map) {
    var builder = DeduplicationOptions.builder();
    if (map.containsKey("id")) builder.id((String) map.get("id"));
    if (map.containsKey("ttl")) builder.ttl(number(map.get("ttl")).longValue());
    if (map.containsKey("extend")) builder.extend(booleanValue(map.get("extend")));
    if (map.containsKey("replace")) builder.replace(booleanValue(map.get("replace")));
    if (map.containsKey("reschedule")) builder.reschedule(booleanValue(map.get("reschedule")));
    if (map.containsKey("keepLastIfActive"))
      builder.keepLastIfActive(booleanValue(map.get("keepLastIfActive")));
    return builder.build();
  }

  private static Number number(Object value) {
    if (value instanceof Number n) {
      return n;
    }
    return Long.parseLong(String.valueOf(value));
  }

  private static Boolean booleanValue(Object value) {
    if (value instanceof Boolean b) {
      return b;
    }
    return Boolean.parseBoolean(String.valueOf(value));
  }

  /** Serialization exception. */
  public static class SerializationException extends RuntimeException {
    public SerializationException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
