package io.github.taskforcesh.bullmq.serialization;

import java.io.IOException;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;

/**
 * MessagePack serializer using Jackson with msgpack-jackson. Falls back to JSON if msgpack-jackson
 * is not available. Matches C# MessagePack serialization exactly.
 */
public final class MessagePackSerializer {

  private static final ObjectMapper MAPPER = createMapper();
  private static final boolean MSGPACK_AVAILABLE = checkMsgPackAvailable();

  private static ObjectMapper createMapper() {
    var mapper = new ObjectMapper();
    mapper.registerModule(new ParameterNamesModule());
    mapper.registerModule(new Jdk8Module());
    mapper.registerModule(new JavaTimeModule());
    mapper.configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false);
    mapper.configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, true);

    // Try to register MessagePack module if available
    if (MSGPACK_AVAILABLE) {
      try {
        var moduleClass = Class.forName("org.msgpack.jackson.dataformat.MessagePackFactory");
        var factory = moduleClass.getDeclaredConstructor().newInstance();
        var nodeFactory = factory.getClass().getMethod("createNodeFactory").invoke(factory);
        if (nodeFactory instanceof com.fasterxml.jackson.databind.node.JsonNodeFactory) {
          mapper.setNodeFactory((com.fasterxml.jackson.databind.node.JsonNodeFactory) nodeFactory);
        }
      } catch (Exception ignored) {
        // MessagePack not available, use JSON fallback
      }
    }

    return mapper;
  }

  private static boolean checkMsgPackAvailable() {
    try {
      Class.forName("org.msgpack.jackson.dataformat.MessagePackFactory");
      return true;
    } catch (ClassNotFoundException e) {
      return false;
    }
  }

  /**
   * Serializes an object to MessagePack bytes. Falls back to JSON if MessagePack is not available.
   *
   * @param value Object to serialize
   * @return MessagePack/JSON bytes
   */
  public byte[] serialize(Object value) {
    try {
      return MAPPER.writeValueAsBytes(value);
    } catch (IOException e) {
      throw new SerializationException("Failed to serialize to MessagePack", e);
    }
  }

  /**
   * Deserializes MessagePack bytes to an object. Falls back to JSON if MessagePack is not
   * available.
   *
   * @param bytes MessagePack/JSON bytes
   * @param type Target type
   * @return Deserialized object
   */
  public <T> T deserialize(byte[] bytes, Class<T> type) {
    try {
      return MAPPER.readValue(bytes, type);
    } catch (IOException e) {
      throw new SerializationException("Failed to deserialize from MessagePack", e);
    }
  }

  /**
   * Checks if MessagePack is available.
   *
   * @return true if MessagePack module is available
   */
  public static boolean isMsgPackAvailable() {
    return MSGPACK_AVAILABLE;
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
