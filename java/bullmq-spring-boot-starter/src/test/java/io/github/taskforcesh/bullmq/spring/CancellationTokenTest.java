package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class CancellationTokenTest {

  @Test
  void startsActiveAndCancelsIdempotently() {
    CancellationToken token = new CancellationToken();
    assertThat(token.isCancellationRequested()).isFalse();
    token.throwIfCancellationRequested();

    token.cancel();
    token.cancel();

    assertThat(token.isCancellationRequested()).isTrue();
    assertThatThrownBy(token::throwIfCancellationRequested)
        .isInstanceOf(CancellationException.class)
        .hasMessageContaining("shutdown");
  }
}
