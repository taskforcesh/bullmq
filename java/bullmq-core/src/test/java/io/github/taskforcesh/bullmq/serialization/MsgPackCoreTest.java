package io.github.taskforcesh.bullmq.serialization;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.msgpack.core.MessagePack;
import org.msgpack.core.MessageUnpacker;
import org.msgpack.value.Value;

/**
 * Wire-format compatibility tests: bytes produced by {@link MessagePackSerializer} must be valid
 * MessagePack readable by the reference msgpack-core implementation.
 */
class MsgPackCoreTest {

  private final MessagePackSerializer serializer = new MessagePackSerializer();

  @Test
  void arrayPayloadDecodesWithRawMsgpackCore() throws IOException {
    List<Object> args = new ArrayList<>();
    args.add("bull");
    args.add("test-id");
    args.add("test-job");
    args.add(1_700_000_000_000L);
    args.add("");
    args.add(null);
    args.add(false);

    byte[] bytes = serializer.serialize(args);

    try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes)) {
      assertThat(unpacker.unpackArrayHeader()).isEqualTo(7);
      assertThat(unpacker.unpackString()).isEqualTo("bull");
      assertThat(unpacker.unpackString()).isEqualTo("test-id");
      assertThat(unpacker.unpackString()).isEqualTo("test-job");
      assertThat(unpacker.unpackLong()).isEqualTo(1_700_000_000_000L);
      assertThat(unpacker.unpackString()).isEmpty();
      Value nil = unpacker.unpackValue();
      assertThat(nil.isNilValue()).isTrue();
      assertThat(unpacker.unpackBoolean()).isFalse();
      assertThat(unpacker.hasNext()).isFalse();
    }
  }

  @Test
  void mapPayloadDecodesWithRawMsgpackCore() throws IOException {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("name", "job");
    payload.put("attempts", 3L);
    payload.put("kl", 7);

    byte[] bytes = serializer.serialize(payload);

    try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes)) {
      assertThat(unpacker.unpackMapHeader()).isEqualTo(3);
      assertThat(unpacker.unpackString()).isEqualTo("name");
      assertThat(unpacker.unpackString()).isEqualTo("job");
      assertThat(unpacker.unpackString()).isEqualTo("attempts");
      Value attempts = unpacker.unpackValue();
      assertThat(attempts.isIntegerValue()).isTrue();
      assertThat(attempts.asIntegerValue().toLong()).isEqualTo(3L);
      assertThat(unpacker.unpackString()).isEqualTo("kl");
      assertThat(unpacker.unpackLong()).isEqualTo(7L);
      assertThat(unpacker.hasNext()).isFalse();
    }
  }
}
