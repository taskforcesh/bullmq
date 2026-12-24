package io.github.taskforcesh.bullmq.serialization;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.msgpack.core.MessagePack;
import org.msgpack.core.MessagePacker;
import org.msgpack.core.MessageUnpacker;
import org.msgpack.value.ArrayValue;
import org.msgpack.value.MapValue;
import org.msgpack.value.Value;

/**
 * MessagePack serializer using msgpack-core directly. Matches C# MessagePack serialization exactly.
 */
public final class MessagePackSerializer {

  /**
   * Serializes an object to MessagePack bytes.
   *
   * @param value Object to serialize (supports: Map, List, String, Number, Boolean, null)
   * @return MessagePack bytes
   */
  public byte[] serialize(Object value) {
    try {
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      MessagePacker packer = MessagePack.newDefaultPacker(baos);
      packValue(packer, value);
      packer.close();
      return baos.toByteArray();
    } catch (IOException e) {
      throw new SerializationException("Failed to serialize to MessagePack", e);
    }
  }

  /**
   * Deserializes MessagePack bytes to an object.
   *
   * @param bytes MessagePack bytes
   * @param type Target type (currently supports List.class, Map.class, String.class)
   * @return Deserialized object
   */
  @SuppressWarnings("unchecked")
  public <T> T deserialize(byte[] bytes, Class<T> type) {
    try {
      MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes);
      Value value = unpacker.unpackValue();
      unpacker.close();
      return (T) convertValue(value);
    } catch (IOException | org.msgpack.core.MessagePackException e) {
      throw new SerializationException("Failed to deserialize from MessagePack", e);
    }
  }

  /** Checks if MessagePack is available (always true with msgpack-core). */
  public static boolean isMsgPackAvailable() {
    return true;
  }

  /** Serialization exception. */
  public static class SerializationException extends RuntimeException {
    public SerializationException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  // Private helper methods

  private void packValue(MessagePacker packer, Object value) throws IOException {
    if (value == null) {
      packer.packNil();
    } else if (value instanceof String) {
      packer.packString((String) value);
    } else if (value instanceof Boolean) {
      packer.packBoolean((Boolean) value);
    } else if (value instanceof Number) {
      if (value instanceof Long
          || value instanceof Integer
          || value instanceof Short
          || value instanceof Byte) {
        packer.packLong(((Number) value).longValue());
      } else {
        packer.packDouble(((Number) value).doubleValue());
      }
    } else if (value instanceof Map) {
      Map<?, ?> map = (Map<?, ?>) value;
      packMapHeader(packer, map.size());
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        packValue(packer, entry.getKey());
        packValue(packer, entry.getValue());
      }
    } else if (value instanceof List) {
      List<?> list = (List<?>) value;
      packer.packArrayHeader(list.size());
      for (Object item : list) {
        packValue(packer, item);
      }
    } else if (value instanceof Object[]) {
      Object[] array = (Object[]) value;
      packer.packArrayHeader(array.length);
      for (Object item : array) {
        packValue(packer, item);
      }
    } else {
      // Fallback: serialize as string
      packer.packString(value.toString());
    }
  }

  /**
   * Writes a map header using the same canonical form as the Node.js {@code msgpackr} packer
   * configured by BullMQ ({@code useRecords: false}): map16 for up to 65535 entries and map32 above
   * that. This keeps option blobs byte-for-byte identical to the Node.js runtime.
   */
  private static void packMapHeader(MessagePacker packer, int size) throws IOException {
    if (size <= 0xFFFF) {
      packer.writePayload(new byte[] {(byte) 0xDE, (byte) (size >>> 8), (byte) size});
    } else {
      packer.writePayload(
          new byte[] {
            (byte) 0xDF,
            (byte) (size >>> 24),
            (byte) (size >>> 16),
            (byte) (size >>> 8),
            (byte) size
          });
    }
  }

  private Object convertValue(Value value) {
    if (value.isNilValue()) {
      return null;
    } else if (value.isStringValue()) {
      return value.asStringValue().asString();
    } else if (value.isIntegerValue()) {
      return value.asIntegerValue().toLong();
    } else if (value.isFloatValue()) {
      return value.asFloatValue().toDouble();
    } else if (value.isBooleanValue()) {
      return value.asBooleanValue().getBoolean();
    } else if (value.isArrayValue()) {
      ArrayValue array = value.asArrayValue();
      List<Object> list = new ArrayList<>(array.size());
      for (Value v : array) {
        list.add(convertValue(v));
      }
      return list;
    } else if (value.isMapValue()) {
      MapValue map = value.asMapValue();
      Map<Object, Object> result = new LinkedHashMap<>();
      for (Value key : map.keySet()) {
        Value val = map.map().get(key);
        result.put(convertValue(key), convertValue(val));
      }
      return result;
    } else {
      return value.toString();
    }
  }
}
