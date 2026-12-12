package io.github.taskforcesh.bullmq.serialization;

import java.io.IOException;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;

import io.github.taskforcesh.bullmq.opts.*;

/**
 * MessagePack codec for job options with exact C# parity. Uses short field names: de
 * (deduplication), fpof (failParentOnFailure), cpof (continueParentOnFailure), idof
 * (ignoreDependencyOnFailure), rdof (removeDependencyOnFailure), kl (keepLogs), roc
 * (removeOnComplete), rof (removeOnFail)
 */
public final class OptsCodec {

  private static final ObjectMapper MESSAGE_PACK_MAPPER = createMessagePackMapper();
  private static final ObjectMapper JSON_MAPPER = createJsonMapper();

  private static ObjectMapper createMessagePackMapper() {
    var mapper = new ObjectMapper();
    mapper.registerModule(new ParameterNamesModule());
    mapper.registerModule(new Jdk8Module());
    mapper.registerModule(new JavaTimeModule());
    mapper.configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false);
    mapper.configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, true);
    return mapper;
  }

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
    try {
      return MESSAGE_PACK_MAPPER.writeValueAsBytes(value);
    } catch (IOException e) {
      throw new SerializationException("Failed to encode to MessagePack", e);
    }
  }

  /**
   * Decodes MessagePack bytes to an object.
   *
   * @param bytes MessagePack bytes
   * @param type Target type
   * @return Decoded object
   */
  public <T> T decode(byte[] bytes, Class<T> type) {
    try {
      return MESSAGE_PACK_MAPPER.readValue(bytes, type);
    } catch (IOException e) {
      throw new SerializationException("Failed to decode from MessagePack", e);
    }
  }

  /**
   * Decodes MessagePack bytes to a Map.
   *
   * @param bytes MessagePack bytes
   * @return Decoded map
   */
  @SuppressWarnings("unchecked")
  public Map<String, Object> decodeToMap(byte[] bytes) {
    try {
      return MESSAGE_PACK_MAPPER.readValue(bytes, Map.class);
    } catch (IOException e) {
      throw new SerializationException("Failed to decode from MessagePack to Map", e);
    }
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
   * Encodes job options with C# field name mapping. This ensures exact wire-protocol compatibility
   * with C# BullMQ.
   *
   * @param opts Job options
   * @return MessagePack bytes
   */
  public byte[] encodeJobOpts(JobsOptions opts) {
    // Convert to map with C# short field names
    var map = new java.util.LinkedHashMap<String, Object>();

    if (opts.timestamp != null) map.put("timestamp", opts.timestamp);
    if (opts.priority != null) map.put("priority", opts.priority);
    if (opts.delay != null) map.put("delay", opts.delay);
    if (opts.attempts != null) map.put("attempts", opts.attempts);
    if (opts.backoff != null) map.put("backoff", opts.backoff);
    if (opts.lifo != null) map.put("lifo", opts.lifo);
    if (opts.removeOnComplete != null) map.put("removeOnComplete", opts.removeOnComplete);
    if (opts.removeOnFail != null) map.put("removeOnFail", opts.removeOnFail);
    if (opts.keepLogs != null) map.put("keepLogs", opts.keepLogs);
    if (opts.stackTraceLimit != null) map.put("stackTraceLimit", opts.stackTraceLimit);
    if (opts.sizeLimit != null) map.put("sizeLimit", opts.sizeLimit);
    if (opts.deduplication != null) map.put("de", opts.deduplication); // deduplication
    if (opts.failParentOnFailure != null)
      map.put("fpof", opts.failParentOnFailure); // failParentOnFailure
    if (opts.continueParentOnFailure != null)
      map.put("cpof", opts.continueParentOnFailure); // continueParentOnFailure
    if (opts.ignoreDependencyOnFailure != null)
      map.put("idof", opts.ignoreDependencyOnFailure); // ignoreDependencyOnFailure
    if (opts.removeDependencyOnFailure != null)
      map.put("rdof", opts.removeDependencyOnFailure); // removeDependencyOnFailure
    if (opts.parent != null) map.put("parent", opts.parent);
    if (opts.repeatJobKey != null) map.put("repeatJobKey", opts.repeatJobKey);
    if (opts.prevMillis != null) map.put("prevMillis", opts.prevMillis);
    if (opts.jobId != null) map.put("jobId", opts.jobId);

    return encode(map);
  }

  /**
   * Decodes job options from MessagePack with C# field name mapping.
   *
   * @param bytes MessagePack bytes
   * @return Job options
   */
  public JobsOptions decodeJobOpts(byte[] bytes) {
    var map = decodeToMap(bytes);
    return mapToJobsOptions(map);
  }

  /** Converts a map with C# short field names to JobsOptions. */
  private JobsOptions mapToJobsOptions(Map<String, Object> map) {
    var builder = JobsOptions.builder();

    if (map.containsKey("timestamp"))
      builder.timestamp(((Number) map.get("timestamp")).longValue());
    if (map.containsKey("priority")) builder.priority(((Number) map.get("priority")).intValue());
    if (map.containsKey("delay")) builder.delay(((Number) map.get("delay")).longValue());
    if (map.containsKey("attempts")) builder.attempts(((Number) map.get("attempts")).intValue());
    if (map.containsKey("backoff")) builder.backoff(map.get("backoff"));
    if (map.containsKey("lifo")) builder.lifo((Boolean) map.get("lifo"));
    if (map.containsKey("removeOnComplete")) builder.removeOnComplete(map.get("removeOnComplete"));
    if (map.containsKey("removeOnFail")) builder.removeOnFail(map.get("removeOnFail"));
    if (map.containsKey("keepLogs")) builder.keepLogs(((Number) map.get("keepLogs")).intValue());
    if (map.containsKey("stackTraceLimit"))
      builder.stackTraceLimit(((Number) map.get("stackTraceLimit")).intValue());
    if (map.containsKey("sizeLimit"))
      builder.sizeLimit(((Number) map.get("sizeLimit")).longValue());

    // Short field names
    if (map.containsKey("de"))
      builder.deduplication(mapToDeduplicationOptions((Map<String, Object>) map.get("de")));
    if (map.containsKey("fpof")) builder.failParentOnFailure((Boolean) map.get("fpof"));
    if (map.containsKey("cpof")) builder.continueParentOnFailure((Boolean) map.get("cpof"));
    if (map.containsKey("idof")) builder.ignoreDependencyOnFailure((Boolean) map.get("idof"));
    if (map.containsKey("rdof")) builder.removeDependencyOnFailure((Boolean) map.get("rdof"));
    if (map.containsKey("parent"))
      builder.parent(mapToParentOptions((Map<String, Object>) map.get("parent")));
    if (map.containsKey("repeatJobKey")) builder.repeatJobKey((String) map.get("repeatJobKey"));
    if (map.containsKey("prevMillis"))
      builder.prevMillis(((Number) map.get("prevMillis")).longValue());
    if (map.containsKey("jobId")) builder.jobId((String) map.get("jobId"));

    return builder.build();
  }

  private DeduplicationOptions mapToDeduplicationOptions(Map<String, Object> map) {
    var builder = DeduplicationOptions.builder();
    if (map.containsKey("id")) builder.id((String) map.get("id"));
    if (map.containsKey("ttl")) builder.ttl(((Number) map.get("ttl")).longValue());
    if (map.containsKey("extend")) builder.extend((Boolean) map.get("extend"));
    if (map.containsKey("replace")) builder.replace((Boolean) map.get("replace"));
    if (map.containsKey("reschedule")) builder.reschedule((Boolean) map.get("reschedule"));
    if (map.containsKey("keepLastIfActive"))
      builder.keepLastIfActive((Boolean) map.get("keepLastIfActive"));
    return builder.build();
  }

  private ParentOptions mapToParentOptions(Map<String, Object> map) {
    var builder = ParentOptions.builder();
    if (map.containsKey("id")) builder.id((String) map.get("id"));
    if (map.containsKey("queue")) builder.queue((String) map.get("queue"));
    if (map.containsKey("failParentOnFailure"))
      builder.failParentOnFailure((Boolean) map.get("failParentOnFailure"));
    if (map.containsKey("continueParentOnFailure"))
      builder.continueParentOnFailure((Boolean) map.get("continueParentOnFailure"));
    if (map.containsKey("ignoreDependencyOnFailure"))
      builder.ignoreDependencyOnFailure((Boolean) map.get("ignoreDependencyOnFailure"));
    if (map.containsKey("removeDependencyOnFailure"))
      builder.removeDependencyOnFailure((Boolean) map.get("removeDependencyOnFailure"));
    return builder.build();
  }

  /** Serialization exception. */
  public static class SerializationException extends RuntimeException {
    public SerializationException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
