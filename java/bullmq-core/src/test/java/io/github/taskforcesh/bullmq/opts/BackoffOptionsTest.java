package io.github.taskforcesh.bullmq.opts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.serialization.OptsCodec;

/** Unit tests for {@link BackoffOptions} validation and serialization. */
class BackoffOptionsTest {

  @Test
  void acceptsJitterWithinUnitInterval() {
    assertThat(new BackoffOptions("fixed", 100, 0).jitter).isZero();
    assertThat(new BackoffOptions("fixed", 100, 0.5).jitter).isEqualTo(0.5);
    assertThat(new BackoffOptions("fixed", 100, 1).jitter).isEqualTo(1);
  }

  @Test
  void rejectsJitterOutOfRangeOrNaN() {
    for (double invalid : new double[] {-0.1, 1.1, Double.NaN}) {
      assertThatThrownBy(() -> new BackoffOptions("fixed", 100, invalid))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Jitter should be between 0 and 1");
      assertThatThrownBy(() -> BackoffOptions.builder().jitter(invalid).build())
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Jitter should be between 0 and 1");
    }
  }

  @Test
  void serializesThroughMessagePackCodec() {
    var codec = new OptsCodec();
    var opts =
        JobsOptions.builder()
            .backoff(BackoffOptions.builder().type("exponential").delay(500).jitter(0.25).build())
            .build();

    var decoded = codec.decodeJobOpts(codec.encodeJobOpts(opts));

    assertThat(decoded.backoff).isEqualTo(opts.backoff);
  }

  @Test
  void equalityHashCodeToStringAndFactory() {
    var custom = BackoffOptions.custom("fixed", 10);
    assertThat(custom).isEqualTo(BackoffOptions.fixed(10));
    assertThat(custom).isNotEqualTo(BackoffOptions.fixed(11));
    assertThat(custom).isNotEqualTo("not-a-backoff");
    assertThat(custom.hashCode()).isEqualTo(BackoffOptions.fixed(10).hashCode());
    assertThat(custom.toString()).contains("type='fixed'", "delay=10", "jitter=0.0");
    assertThat(BackoffOptions.builder().build()).isEqualTo(BackoffOptions.fixed(0));
  }
}
