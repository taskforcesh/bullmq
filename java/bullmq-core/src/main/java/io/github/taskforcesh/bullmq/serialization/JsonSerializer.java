package io.github.taskforcesh.bullmq.serialization;

import java.io.IOException;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;

/** JSON serializer using Jackson. Matches C# JSON serialization exactly. */
public final class JsonSerializer {

  private static final ObjectMapper MAPPER = createMapper();

  private static ObjectMapper createMapper() {
    var mapper = new ObjectMapper();
    mapper.registerModule(new ParameterNamesModule());
    mapper.registerModule(new Jdk8Module());
    mapper.registerModule(new JavaTimeModule());
    mapper.configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false);
    mapper.configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, true);
    return mapper;
  }

  /**
   * Serializes an object to JSON string.
   *
   * @param value Object to serialize
   * @return JSON string
   */
  public String serialize(Object value) {
    try {
      return MAPPER.writeValueAsString(value);
    } catch (IOException e) {
      throw new SerializationException("Failed to serialize to JSON", e);
    }
  }

  /**
   * Serializes an object to JSON bytes.
   *
   * @param value Object to serialize
   * @return JSON bytes
   */
  public byte[] serializeToBytes(Object value) {
    try {
      return MAPPER.writeValueAsBytes(value);
    } catch (IOException e) {
      throw new SerializationException("Failed to serialize to JSON bytes", e);
    }
  }

  /**
   * Deserializes JSON string to an object.
   *
   * @param json JSON string
   * @param type Target type
   * @return Deserialized object
   */
  public <T> T deserialize(String json, Class<T> type) {
    try {
      return MAPPER.readValue(json, type);
    } catch (IOException e) {
      throw new SerializationException("Failed to deserialize from JSON", e);
    }
  }

  /**
   * Deserializes JSON bytes to an object.
   *
   * @param bytes JSON bytes
   * @param type Target type
   * @return Deserialized object
   */
  public <T> T deserialize(byte[] bytes, Class<T> type) {
    try {
      return MAPPER.readValue(bytes, type);
    } catch (IOException e) {
      throw new SerializationException("Failed to deserialize from JSON bytes", e);
    }
  }

  /**
   * Deserializes JSON string to a Map.
   *
   * @param json JSON string
   * @return Deserialized map
   */
  @SuppressWarnings("unchecked")
  public java.util.Map<String, Object> deserializeToMap(String json) {
    try {
      return MAPPER.readValue(json, java.util.Map.class);
    } catch (IOException e) {
      throw new SerializationException("Failed to deserialize to Map", e);
    }
  }

  /** Gets the underlying ObjectMapper for advanced usage. */
  public ObjectMapper getMapper() {
    return MAPPER;
  }

  /** Serialization exception. */
  public static class SerializationException extends RuntimeException {
    public SerializationException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
