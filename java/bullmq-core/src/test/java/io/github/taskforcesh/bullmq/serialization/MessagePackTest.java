package io.github.taskforcesh.bullmq.serialization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.serialization.MessagePackSerializer.SerializationException;

/** Unit tests for {@link MessagePackSerializer} covering job fields and reference types. */
class MessagePackTest {

  private final MessagePackSerializer serializer = new MessagePackSerializer();

  @Test
  void isAlwaysAvailable() {
    assertThat(MessagePackSerializer.isMsgPackAvailable()).isTrue();
  }

  @Test
  void roundTripsJobFieldsWithReferenceMessagePackTypes() {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("data", "{\"to\":\"user@example.com\",\"subject\":\"Olá\"}");
    payload.put("progress", 0L);
    payload.put("returnvalue", "{\"sent\":true}");
    payload.put("stacktrace", List.of("Error: boom", "    at Job.run(Job.java:1)"));
    payload.put("lifo", false);
    payload.put("attempts", 3);
    payload.put("ratio", 1.5d);
    payload.put("empty", null);

    byte[] bytes = serializer.serialize(payload);
    @SuppressWarnings("unchecked")
    Map<String, Object> decoded = serializer.deserialize(bytes, Map.class);

    assertThat(decoded)
        .containsEntry("data", payload.get("data"))
        .containsEntry("progress", 0L)
        .containsEntry("returnvalue", payload.get("returnvalue"))
        .containsEntry("stacktrace", List.of("Error: boom", "    at Job.run(Job.java:1)"))
        .containsEntry("lifo", false)
        .containsEntry("attempts", 3L)
        .containsEntry("ratio", 1.5d)
        .containsEntry("empty", null);
  }

  @Test
  void roundTripsReferenceJobArgsArray() {
    List<Object> args = new ArrayList<>();
    args.add("bull");
    args.add("test-id");
    args.add("test-job");
    args.add(1_700_000_000_000L);
    args.add("");
    args.add(null);
    args.add("{\"key\":\"value\"}");
    args.add(false);
    args.add(0);
    args.add(1.25d);

    byte[] result = serializer.serialize(args);

    // MessagePack array of 10 elements starts with fixarray 0xa? (0x9a), never '['.
    assertThat(result[0] & 0xff).isEqualTo(0x9a);

    @SuppressWarnings("unchecked")
    List<Object> decoded = serializer.deserialize(result, List.class);
    assertThat(decoded)
        .hasSize(10)
        .containsExactly(
            "bull",
            "test-id",
            "test-job",
            1_700_000_000_000L,
            "",
            null,
            "{\"key\":\"value\"}",
            false,
            0L,
            1.25d);
  }

  @Test
  void roundTripsEmptyContainersAndUnicode() {
    assertThat(serializer.serialize(Map.of())).containsExactly(0xDE, 0x00, 0x00);
    @SuppressWarnings("unchecked")
    Map<String, Object> decodedEmpty =
        serializer.deserialize(serializer.serialize(Map.of()), Map.class);
    assertThat(decodedEmpty).isEmpty();

    @SuppressWarnings("unchecked")
    List<Object> decodedList =
        serializer.deserialize(serializer.serialize(List.of(" ação ", "日本語")), List.class);
    assertThat(decodedList).containsExactly(" ação ", "日本語");
  }

  @Test
  void serializationIsDeterministicForSameInput() {
    var payload = new LinkedHashMap<String, Object>();
    payload.put("name", "job");
    payload.put("attempts", 2);

    assertThat(serializer.serialize(payload)).isEqualTo(serializer.serialize(payload));
  }

  @Test
  void wrapsInvalidMessagePackBytes() {
    assertThatThrownBy(() -> serializer.deserialize(new byte[] {(byte) 0xc1}, Object.class))
        .isInstanceOf(SerializationException.class);
  }
}
