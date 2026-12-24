package io.github.taskforcesh.bullmq.serialization;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

/** Edge-case tests for {@link MessagePackSerializer} array, fallback and binary decoding. */
class MessagePackSerializerEdgeTest {

  private final MessagePackSerializer serializer = new MessagePackSerializer();

  @Test
  void serializesObjectArrayAndDecodesItAsList() {
    byte[] bytes = serializer.serialize(new Object[] {"a", 1L, true});

    assertThat(serializer.deserialize(bytes, List.class)).containsExactly("a", 1L, true);
  }

  @Test
  void serializesUnknownObjectUsingToStringFallback() {
    Object custom =
        new Object() {
          @Override
          public String toString() {
            return "custom-value";
          }
        };

    byte[] bytes = serializer.serialize(custom);

    assertThat(serializer.deserialize(bytes, String.class)).isEqualTo("custom-value");
  }

  @Test
  void decodesUnsupportedMessagePackValueViaToString() {
    // bin8 length 1 containing 'A' -> msgpack BinaryValue, handled by convertValue fallback.
    byte[] binary = new byte[] {(byte) 0xc4, 0x01, 0x41};

    Object decoded = serializer.deserialize(binary, Object.class);

    assertThat(decoded).isInstanceOf(String.class);
    assertThat(decoded.toString()).isNotBlank();
  }
}
