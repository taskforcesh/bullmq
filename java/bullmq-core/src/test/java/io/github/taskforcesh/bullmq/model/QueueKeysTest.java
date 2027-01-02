package io.github.taskforcesh.bullmq.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link QueueKeys} matching the reference Node.js/C# key schema. */
class QueueKeysTest {

  private static final String PREFIX = "bull";
  private static final String NAME = "my-queue";
  private static final String BASE = PREFIX + ":" + NAME;

  private static final List<String> EXPECTED_TYPES =
      List.of(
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

  @Test
  void exposesExactlyTheReferenceKeyTypes() {
    var keys = new QueueKeys(PREFIX, NAME);

    assertThat(keys.getAllKeys()).hasSize(19);
    assertThat(keys.getKeys().keySet()).containsExactlyElementsOf(EXPECTED_TYPES);
  }

  @Test
  void buildsQualifiedKeysAndBaseKey() {
    var keys = new QueueKeys(PREFIX, NAME);

    assertThat(keys.getQualifiedName()).isEqualTo(BASE);
    assertThat(keys.getQueueQualifiedName()).isEqualTo(BASE);
    assertThat(keys.getBaseKey()).isEqualTo(BASE + ":");
    assertThat(keys.toKey("")).isEqualTo(BASE + ":");
    assertThat(keys.toKey("wait")).isEqualTo(BASE + ":wait");
  }

  @Test
  void getKeysMapsEveryTypeToItsQualifiedKey() {
    var keys = new QueueKeys(PREFIX, NAME);
    Map<String, String> map = keys.getKeys();

    for (var type : EXPECTED_TYPES) {
      assertThat(map.get(type)).isEqualTo(BASE + ":" + type);
    }
  }

  @Test
  void convenienceAccessorsMatchTheKeyMap() {
    var keys = new QueueKeys(PREFIX, NAME);
    Map<String, String> map = keys.getKeys();

    assertThat(keys.getActiveKey()).isEqualTo(map.get("active"));
    assertThat(keys.getWaitKey()).isEqualTo(map.get("wait"));
    assertThat(keys.getWaitingChildrenKey()).isEqualTo(map.get("waiting-children"));
    assertThat(keys.getPausedKey()).isEqualTo(map.get("paused"));
    assertThat(keys.getIdKey()).isEqualTo(map.get("id"));
    assertThat(keys.getDelayedKey()).isEqualTo(map.get("delayed"));
    assertThat(keys.getPrioritizedKey()).isEqualTo(map.get("prioritized"));
    assertThat(keys.getStalledCheckKey()).isEqualTo(map.get("stalled-check"));
    assertThat(keys.getCompletedKey()).isEqualTo(map.get("completed"));
    assertThat(keys.getFailedKey()).isEqualTo(map.get("failed"));
    assertThat(keys.getStalledKey()).isEqualTo(map.get("stalled"));
    assertThat(keys.getRepeatKey()).isEqualTo(map.get("repeat"));
    assertThat(keys.getLimiterKey()).isEqualTo(map.get("limiter"));
    assertThat(keys.getMetaKey()).isEqualTo(map.get("meta"));
    assertThat(keys.getEventsKey()).isEqualTo(map.get("events"));
    assertThat(keys.getPriorityCounterKey()).isEqualTo(map.get("pc"));
    assertThat(keys.getMarkerKey()).isEqualTo(map.get("marker"));
    assertThat(keys.getDeduplicationKey()).isEqualTo(map.get("de"));
  }

  @Test
  void buildsJobScopedKeysFromTheBaseKey() {
    var keys = new QueueKeys(PREFIX, NAME);

    assertThat(keys.getJobKey("42")).isEqualTo(BASE + ":42");
    assertThat(keys.getJobLogsKey("42")).isEqualTo(BASE + ":42:logs");
    assertThat(keys.getDependenciesKey("42")).isEqualTo(BASE + ":42:dependencies");
    assertThat(keys.getDependentsKey("42")).isEqualTo(BASE + ":42:dependents");
    assertThat(keys.getProgressKey("42")).isEqualTo(BASE + ":42:progress");
    assertThat(keys.getLockKey("42")).isEqualTo(BASE + ":42:lock");
    assertThat(keys.getDeduplicationKey("abc")).isEqualTo(BASE + ":de:abc");
    assertThat(keys.getMetricsKey("completed")).isEqualTo(BASE + ":metrics:completed");
  }

  @Test
  void mapsPublicStateNamesToKeyTypes() {
    var keys = new QueueKeys(PREFIX, NAME);

    assertThat(QueueKeys.stateToKeyType("waiting")).isEqualTo("wait");
    assertThat(keys.getStateKey("waiting")).isEqualTo(BASE + ":wait");
    assertThat(keys.getStateKey("active")).isEqualTo(BASE + ":active");
    assertThat(keys.getStateKey("completed")).isEqualTo(BASE + ":completed");
  }

  @Test
  void roundTripsThroughQualifiedName() {
    var keys = QueueKeys.fromQualifiedName(BASE);

    assertThat(keys.getPrefix()).isEqualTo(PREFIX);
    assertThat(keys.getName()).isEqualTo(NAME);
    assertThat(keys.getQualifiedName()).isEqualTo(BASE);
  }
}
