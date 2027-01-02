package io.github.taskforcesh.bullmq.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/** Edge-case tests for {@link IoUtils} bounded and whole-stream readers. */
class IoUtilsEdgeTest {

  @Test
  void readsAllBytesAndString() throws IOException {
    var payload = "hello-bullmq".getBytes(StandardCharsets.UTF_8);

    assertThat(IoUtils.readFully(new ByteArrayInputStream(payload))).isEqualTo("hello-bullmq");
    assertThat(IoUtils.readFullyBytes(new ByteArrayInputStream(payload))).isEqualTo(payload);
  }

  @Test
  void boundedReadSucceedsWithinLimit() throws IOException {
    var payload = "abc".getBytes(StandardCharsets.UTF_8);

    assertThat(IoUtils.readFullyBytes(new ByteArrayInputStream(payload), 3)).isEqualTo(payload);
  }

  @Test
  void boundedReadThrowsWhenLimitExceeded() {
    var payload = "abcdef".getBytes(StandardCharsets.UTF_8);

    assertThatThrownBy(() -> IoUtils.readFullyBytes(new ByteArrayInputStream(payload), 4))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Input exceeds maximum size of 4 bytes");
  }
}
