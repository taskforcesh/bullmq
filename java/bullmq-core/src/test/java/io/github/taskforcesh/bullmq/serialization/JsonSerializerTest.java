package io.github.taskforcesh.bullmq.serialization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.serialization.JsonSerializer.SerializationException;

/** Unit tests for {@link JsonSerializer} covering job payload fields and edge cases. */
class JsonSerializerTest {

  private final JsonSerializer serializer = new JsonSerializer();

  @Test
  void serializesAndDeserializesJobPayloadFields() {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("data", "{\"to\":\"user@example.com\",\"subject\":\"Olá\"}");
    payload.put("progress", 50);
    payload.put("returnvalue", "{\"sent\":true}");
    payload.put("stacktrace", List.of("Error: boom", "    at Job.run(Job.java:1)"));

    String json = serializer.serialize(payload);

    assertThat(json).contains("\"progress\":50");
    Map<String, Object> decoded = serializer.deserializeToMap(json);
    assertThat(decoded)
        .containsEntry("data", payload.get("data"))
        .containsEntry("progress", 50)
        .containsEntry("returnvalue", payload.get("returnvalue"))
        .containsEntry("stacktrace", List.of("Error: boom", "    at Job.run(Job.java:1)"));
  }

  @Test
  void serializesToBytesUsingUtf8() {
    var payload = Map.of("name", "ação", "n", 1);

    byte[] bytes = serializer.serializeToBytes(payload);

    assertThat(bytes).isEqualTo(serializer.serialize(payload).getBytes(StandardCharsets.UTF_8));
    @SuppressWarnings("unchecked")
    Map<String, Object> decoded = serializer.deserialize(bytes, Map.class);
    assertThat(decoded).containsEntry("name", "ação").containsEntry("n", 1);
  }

  @Test
  void serializesNullAndEscapesControlCharacters() {
    assertThat(serializer.serialize(null)).isEqualTo("null");
    assertThat(serializer.serialize(Map.of("line", "a\nb"))).isEqualTo("{\"line\":\"a\\nb\"}");
  }

  @Test
  void deserializesTypedRecords() {
    var job = new Payload("job-1", 3);

    String json = serializer.serialize(job);
    Payload decoded = serializer.deserialize(json, Payload.class);

    assertThat(decoded).isEqualTo(job);
  }

  @Test
  void wrapsInvalidJson() {
    assertThatThrownBy(() -> serializer.deserialize("{invalid", Map.class))
        .isInstanceOf(SerializationException.class);
  }

  /** Simple payload for typed deserialization. */
  public record Payload(String name, int attempts) {}
}
