package io.github.taskforcesh.bullmq.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Edge-case tests for {@link QueueKeys} legacy accessors and qualified-name parsing. */
class QueueKeysEdgeTest {

  private final QueueKeys keys = new QueueKeys("bull", "queue");

  @Test
  void legacyAccessorsReturnReferenceKeys() {
    assertThat(keys.getJobDataKey()).isEqualTo("bull:queue:");
    assertThat(keys.getJobLogsKey()).isEqualTo("bull:queue:");
    assertThat(keys.getDependenciesKey()).isEqualTo("bull:queue:");
    assertThat(keys.getDependentsKey()).isEqualTo("bull:queue:");
    assertThat(keys.getJobProgressKey()).isEqualTo("bull:queue:");
    assertThat(keys.getRateLimiterKey()).isEqualTo("bull:queue:limiter");
    assertThat(keys.getRateLimiterMaxKey()).isEqualTo("bull:queue:limiter");
    assertThat(keys.getMetricsKey()).isEqualTo("bull:queue:metrics");
    assertThat(keys.getLockKey()).isEqualTo("bull:queue:");
  }

  @Test
  void stateToKeyTypeHandlesNullAndDefaults() {
    assertThat(QueueKeys.stateToKeyType(null)).isEqualTo("wait");
    assertThat(QueueKeys.stateToKeyType("waiting")).isEqualTo("wait");
    assertThat(QueueKeys.stateToKeyType("FAILED")).isEqualTo("failed");
    assertThat(keys.getStateKey(null)).isEqualTo("bull:queue:wait");
  }

  @Test
  void fromQualifiedNameValidatesShape() {
    var parsed = QueueKeys.fromQualifiedName("bull:queue");
    assertThat(parsed.getPrefix()).isEqualTo("bull");
    assertThat(parsed.getName()).isEqualTo("queue");

    assertThatThrownBy(() -> QueueKeys.fromQualifiedName("no-colon"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Invalid qualified name");
    assertThatThrownBy(() -> QueueKeys.fromQualifiedName(":queue"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> QueueKeys.fromQualifiedName("bull:"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void toStringIncludesQualifiedName() {
    assertThat(keys.toString())
        .isEqualTo("QueueKeys{prefix='bull', name='queue', qualifiedName='bull:queue'}");
  }
}
