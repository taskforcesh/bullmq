package io.github.taskforcesh.bullmq.serialization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializable;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.jsontype.TypeSerializer;

import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.KeepJobs;

/** Edge-case tests for {@link OptsCodec} normalization and serialization failures. */
class OptsCodecEdgeTest {

  private final OptsCodec codec = new OptsCodec();

  @Test
  void decodesArbitraryMessagePackType() {
    byte[] encoded = codec.encode(Map.of("value", 42));

    Map<String, Object> decoded = codec.decodeToMap(encoded);

    assertThat(decoded).containsEntry("value", 42L);
  }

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
  void jsonHelpersWrapFailures() {
    assertThatThrownBy(() -> codec.encodeJson(new FailingJson()))
        .isInstanceOf(OptsCodec.SerializationException.class)
        .hasMessageContaining("Failed to encode to JSON");
    assertThatThrownBy(() -> codec.decodeJson("{bad", Map.class))
        .isInstanceOf(OptsCodec.SerializationException.class)
        .hasMessageContaining("Failed to decode from JSON");
  }

  @SuppressWarnings("unchecked")
  @Test
  void storageMapNormalizesComplexOptions() {
    JobsOptions opts =
        JobsOptions.builder()
            .priority(3)
            .delay(10L)
            .attempts(2)
            .backoff(5L)
            .lifo(true)
            .removeOnComplete(KeepJobs.builder().count(5).age(100L).limit(3).build())
            .removeOnFail(KeepJobs.age(50L))
            .deduplication(
                DeduplicationOptions.builder()
                    .id("dedup-id")
                    .ttl(1000L)
                    .extend(true)
                    .replace(true)
                    .reschedule(true)
                    .keepLastIfActive(true)
                    .build())
            .failParentOnFailure(true)
            .continueParentOnFailure(true)
            .ignoreDependencyOnFailure(true)
            .removeDependencyOnFailure(true)
            .build();

    Map<String, Object> storage = codec.toStorageMap(opts);

    assertThat(storage).containsEntry("backoff", 5L);
    assertThat(storage).containsEntry("lifo", true);
    assertThat((Map<String, Object>) storage.get("removeOnComplete"))
        .containsEntry("count", 5)
        .containsEntry("age", 100L)
        .containsEntry("limit", 3);
    assertThat((Map<String, Object>) storage.get("removeOnFail"))
        .containsEntry("age", 50L)
        .doesNotContainKeys("count", "limit");
    assertThat((Map<String, Object>) storage.get("deduplication"))
        .containsEntry("id", "dedup-id")
        .containsEntry("ttl", 1000L)
        .containsEntry("extend", true)
        .containsEntry("replace", true)
        .containsEntry("reschedule", true)
        .containsEntry("keepLastIfActive", true);

    JobsOptions decoded = codec.decodeJobOpts(codec.encodeJobOpts(opts));

    assertThat(decoded.backoff).isEqualTo(5L);
    assertThat(decoded.removeOnComplete).isInstanceOf(KeepJobs.class);
    KeepJobs complete = (KeepJobs) decoded.removeOnComplete;
    assertThat(complete.count).isEqualTo(5);
    assertThat(complete.age).isEqualTo(100L);
    assertThat(complete.limit).isEqualTo(3);
    assertThat(decoded.deduplication).isNotNull();
    assertThat(decoded.deduplication.id).isEqualTo("dedup-id");
    assertThat(decoded.deduplication.ttl).isEqualTo(1000L);
    assertThat(decoded.deduplication.extend).isTrue();
    assertThat(decoded.deduplication.replace).isTrue();
    assertThat(decoded.deduplication.reschedule).isTrue();
    assertThat(decoded.deduplication.keepLastIfActive).isTrue();
    assertThat(decoded.continueParentOnFailure).isTrue();
    assertThat(decoded.ignoreDependencyOnFailure).isTrue();
    assertThat(decoded.removeDependencyOnFailure).isTrue();
  }

  @Test
  void decodesStringValuedPrimitivesAndScalarOptions() {
    Map<String, Object> raw = new LinkedHashMap<>();
    raw.put("backoff", "fixed");
    raw.put("lifo", "true");
    raw.put("removeOnComplete", true);
    raw.put("removeOnFail", false);
    raw.put("stackTraceLimit", "7");
    raw.put("sizeLimit", "1024");
    raw.put("continueParentOnFailure", "true");
    raw.put("ignoreDependencyOnFailure", "false");
    raw.put("removeDependencyOnFailure", "true");
    Map<String, Object> dedup = new LinkedHashMap<>();
    dedup.put("id", "d1");
    dedup.put("ttl", "250");
    dedup.put("extend", "true");
    dedup.put("replace", "false");
    dedup.put("reschedule", "true");
    dedup.put("keepLastIfActive", "true");
    raw.put("deduplication", dedup);

    JobsOptions decoded = codec.decodeJobOpts(codec.encode(raw));

    assertThat(decoded.backoff).isEqualTo("fixed");
    assertThat(decoded.lifo).isTrue();
    assertThat(decoded.removeOnComplete).isEqualTo(true);
    assertThat(decoded.removeOnFail).isEqualTo(false);
    assertThat(decoded.stackTraceLimit).isEqualTo(7);
    assertThat(decoded.sizeLimit).isEqualTo(1024L);
    assertThat(decoded.continueParentOnFailure).isTrue();
    assertThat(decoded.ignoreDependencyOnFailure).isFalse();
    assertThat(decoded.removeDependencyOnFailure).isTrue();
    assertThat(decoded.deduplication.ttl).isEqualTo(250L);
    assertThat(decoded.deduplication.extend).isTrue();
    assertThat(decoded.deduplication.replace).isFalse();
    assertThat(decoded.deduplication.reschedule).isTrue();
    assertThat(decoded.deduplication.keepLastIfActive).isTrue();
  }
}
