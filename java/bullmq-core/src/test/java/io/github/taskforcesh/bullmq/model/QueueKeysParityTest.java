package io.github.taskforcesh.bullmq.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Verifies that Java QueueKeys output matches the C# reference specification. Source:
 * dotnet/src/BullMQ/QueueKeys.cs
 */
class QueueKeysParityTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void allKeyTypesMatchCSharpSpec() throws Exception {
    // Load the golden fixture transcribed from C# spec
    InputStream is = getClass().getResourceAsStream("/parity/queue-keys.json");
    assertThat(is).as("parity/queue-keys.json must exist on classpath").isNotNull();

    @SuppressWarnings("unchecked")
    Map<String, Object> spec = MAPPER.readValue(is, Map.class);

    String prefix = (String) spec.get("prefix");
    String name = (String) spec.get("name");
    String expectedQualifiedName = (String) spec.get("qualifiedName");
    @SuppressWarnings("unchecked")
    Map<String, String> expectedKeys = (Map<String, String>) spec.get("keys");

    var qk = new QueueKeys(prefix, name);

    assertThat(qk.getQueueQualifiedName())
        .as("getQueueQualifiedName() must match C# GetQueueQualifiedName()")
        .isEqualTo(expectedQualifiedName);

    Map<String, String> actualKeys = qk.getKeys();
    assertThat(actualKeys)
        .as("getKeys() must return exactly 19 entries in reference order")
        .hasSize(19);

    for (Map.Entry<String, String> entry : expectedKeys.entrySet()) {
      String type = entry.getKey();
      String expectedKey = entry.getValue();
      assertThat(actualKeys.get(type))
          .as("toKey(\"%s\") must equal C# ToKey(\"%s\")", type, type)
          .isEqualTo(expectedKey);
    }

    // Verify order matches reference
    assertThat(actualKeys.keySet())
        .as("key type order must match C# reference order")
        .containsExactly(
            "",
            "active",
            "wait",
            "waiting-children",
            "paused",
            "id",
            "delayed",
            "prioritized",
            "stalled-check",
            "completed",
            "failed",
            "stalled",
            "repeat",
            "limiter",
            "meta",
            "events",
            "pc",
            "marker",
            "de");
  }

  @Test
  void convenientAccessorsMatchToKey() {
    var qk = new QueueKeys("bull", "myQueue");

    assertThat(qk.getActiveKey()).isEqualTo(qk.toKey("active"));
    assertThat(qk.getWaitKey()).isEqualTo(qk.toKey("wait"));
    assertThat(qk.getWaitingChildrenKey()).isEqualTo(qk.toKey("waiting-children"));
    assertThat(qk.getPausedKey()).isEqualTo(qk.toKey("paused"));
    assertThat(qk.getIdKey()).isEqualTo(qk.toKey("id"));
    assertThat(qk.getDelayedKey()).isEqualTo(qk.toKey("delayed"));
    assertThat(qk.getPrioritizedKey()).isEqualTo(qk.toKey("prioritized"));
    assertThat(qk.getStalledCheckKey()).isEqualTo(qk.toKey("stalled-check"));
    assertThat(qk.getCompletedKey()).isEqualTo(qk.toKey("completed"));
    assertThat(qk.getFailedKey()).isEqualTo(qk.toKey("failed"));
    assertThat(qk.getStalledKey()).isEqualTo(qk.toKey("stalled"));
    assertThat(qk.getRepeatKey()).isEqualTo(qk.toKey("repeat"));
    assertThat(qk.getLimiterKey()).isEqualTo(qk.toKey("limiter"));
    assertThat(qk.getMetaKey()).isEqualTo(qk.toKey("meta"));
    assertThat(qk.getEventsKey()).isEqualTo(qk.toKey("events"));
    assertThat(qk.getPriorityCounterKey()).isEqualTo(qk.toKey("pc"));
    assertThat(qk.getMarkerKey()).isEqualTo(qk.toKey("marker"));
    assertThat(qk.getDeduplicationKey()).isEqualTo(qk.toKey("de"));
  }

  @Test
  void perJobKeysFollowConvention() {
    var qk = new QueueKeys("bull", "q");
    String jobId = "42";

    assertThat(qk.getJobKey(jobId)).isEqualTo("bull:q:" + jobId);
    assertThat(qk.getJobLogsKey(jobId)).isEqualTo("bull:q:" + jobId + ":logs");
    assertThat(qk.getDependenciesKey(jobId)).isEqualTo("bull:q:" + jobId + ":dependencies");
    assertThat(qk.getDependentsKey(jobId)).isEqualTo("bull:q:" + jobId + ":dependents");
    assertThat(qk.getLockKey(jobId)).isEqualTo("bull:q:" + jobId + ":lock");
    assertThat(qk.getDeduplicationKey("dedupId")).isEqualTo("bull:q:de:dedupId");
  }

  @Test
  void fromQualifiedNameRoundTrip() {
    var original = new QueueKeys("myprefix", "myqueue");
    var restored = QueueKeys.fromQualifiedName(original.getQualifiedName());

    assertThat(restored.getPrefix()).isEqualTo(original.getPrefix());
    assertThat(restored.getName()).isEqualTo(original.getName());
    assertThat(restored.getQualifiedName()).isEqualTo(original.getQualifiedName());
  }
}
