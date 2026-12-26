package io.github.taskforcesh.bullmq.serialization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializable;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.jsontype.TypeSerializer;

/** Edge-case tests for {@link JsonSerializer} exception branches and mapper access. */
class JsonSerializerEdgeTest {

  private final JsonSerializer serializer = new JsonSerializer();

  private static final class FailingJson implements JsonSerializable {
    @Override
    public void serialize(JsonGenerator gen, SerializerProvider serializers) throws IOException {
      throw new IOException("boom");
    }

    @Override
    public void serializeWithType(
        JsonGenerator gen, SerializerProvider serializers, TypeSerializer typeSer)
        throws IOException {
      throw new IOException("boom");
    }
  }

  @Test
  void serializeWrapsIoFailure() {
    assertThatThrownBy(() -> serializer.serialize(new FailingJson()))
        .isInstanceOf(JsonSerializer.SerializationException.class)
        .hasMessageContaining("Failed to serialize to JSON");
  }

  @Test
  void serializeToBytesWrapsIoFailure() {
    assertThatThrownBy(() -> serializer.serializeToBytes(new FailingJson()))
        .isInstanceOf(JsonSerializer.SerializationException.class)
        .hasMessageContaining("Failed to serialize to JSON bytes");
  }

  @Test
  void deserializeWrapsInvalidInput() {
    assertThatThrownBy(() -> serializer.deserialize("{bad", Map.class))
        .isInstanceOf(JsonSerializer.SerializationException.class)
        .hasMessageContaining("Failed to deserialize from JSON");
    assertThatThrownBy(
            () -> serializer.deserialize("{bad".getBytes(StandardCharsets.UTF_8), Map.class))
        .isInstanceOf(JsonSerializer.SerializationException.class)
        .hasMessageContaining("Failed to deserialize from JSON bytes");
  }

  @Test
  void deserializeToMapWrapsInvalidInputAndMapperIsExposed() {
    assertThatThrownBy(() -> serializer.deserializeToMap("{bad"))
        .isInstanceOf(JsonSerializer.SerializationException.class)
        .hasMessageContaining("Failed to deserialize to Map");
    assertThat(serializer.getMapper()).isNotNull();
  }
}
