package io.github.taskforcesh.bullmq.serialization;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.KeepJobs;

/** Unit tests for {@link OptsCodec} storage defaults and reference short-name mapping. */
class OptsCodecTest {

  private final OptsCodec codec = new OptsCodec();

  @Test
  void alwaysStoresAttemptsAndDelayDefaults() {
    var storage = codec.toStorageMap(JobsOptions.builder().build());

    assertThat(storage).containsEntry("attempts", 0).containsEntry("delay", 0L);
  }

  @Test
  void doesNotPersistStackOrSizeLimits() {
    var storage =
        codec.toStorageMap(JobsOptions.builder().stackTraceLimit(10).sizeLimit(2048L).build());

    assertThat(storage).doesNotContainKeys("stackTraceLimit", "sizeLimit");
  }

  @Test
  void appliesReferenceShortNames() {
    var opts =
        JobsOptions.builder()
            .attempts(3)
            .delay(500L)
            .priority(5)
            .keepLogs(7)
            .failParentOnFailure(true)
            .continueParentOnFailure(true)
            .ignoreDependencyOnFailure(true)
            .removeDependencyOnFailure(true)
            .build();

    var encoded = codec.encodeOptsKeys(codec.toStorageMap(opts));

    assertThat(encoded)
        .containsEntry("kl", 7)
        .containsEntry("fpof", true)
        .containsEntry("cpof", true)
        .containsEntry("idof", true)
        .containsEntry("rdof", true)
        .doesNotContainKeys(
            "keepLogs",
            "failParentOnFailure",
            "continueParentOnFailure",
            "ignoreDependencyOnFailure",
            "removeDependencyOnFailure");
  }

  @Test
  void keepsLongNamesForNonCompressedOptions() {
    var opts =
        JobsOptions.builder().removeOnComplete(KeepJobs.count(10)).removeOnFail(true).build();

    var encoded = codec.encodeOptsKeys(codec.toStorageMap(opts));

    assertThat(encoded).containsKeys("removeOnComplete", "removeOnFail");
  }

  @Test
  void roundTripsJobOptionsThroughMessagePack() {
    var opts =
        JobsOptions.builder()
            .attempts(4)
            .delay(250L)
            .priority(2)
            .backoff(BackoffOptions.builder().type("exponential").delay(1000L).build())
            .keepLogs(5)
            .removeOnComplete(KeepJobs.count(20))
            .removeOnFail(false)
            .failParentOnFailure(true)
            .build();

    var decoded = codec.decodeJobOpts(codec.encodeJobOpts(opts));

    assertThat(decoded.attempts).isEqualTo(4);
    assertThat(decoded.delay).isEqualTo(250L);
    assertThat(decoded.priority).isEqualTo(2);
    assertThat(decoded.keepLogs).isEqualTo(5);
    assertThat(decoded.failParentOnFailure).isTrue();
    assertThat(decoded.backoff).isInstanceOf(BackoffOptions.class);
    assertThat(((BackoffOptions) decoded.backoff).type).isEqualTo("exponential");
    assertThat(decoded.removeOnComplete).isInstanceOf(KeepJobs.class);
    assertThat(((KeepJobs) decoded.removeOnComplete).count).isEqualTo(20);
  }

  @Test
  void encodedBytesUseShortKeys() {
    var bytes =
        codec.encodeJobOpts(JobsOptions.builder().attempts(1).delay(0L).keepLogs(3).build());
    Map<String, Object> map = codec.decodeToMap(bytes);

    assertThat(map).containsKeys("attempts", "delay", "kl").doesNotContainKey("keepLogs");
  }

  @Test
  void mapsEveryReferenceShortNameInBothDirections() {
    Map<String, Object> longToShort =
        Map.of(
            "deduplication", "de",
            "failParentOnFailure", "fpof",
            "continueParentOnFailure", "cpof",
            "ignoreDependencyOnFailure", "idof",
            "keepLogs", "kl",
            "removeDependencyOnFailure", "rdof");

    var encoded = codec.encodeOptsKeys(longToShort);
    assertThat(encoded).containsOnlyKeys("de", "fpof", "cpof", "idof", "kl", "rdof");
    assertThat(codec.decodeOptsKeys(encoded))
        .containsOnlyKeys(
            "deduplication",
            "failParentOnFailure",
            "continueParentOnFailure",
            "ignoreDependencyOnFailure",
            "keepLogs",
            "removeDependencyOnFailure");
  }

  @Test
  void decodesAndReencodesReferenceEncodedShortNamePayload() {
    // MessagePack map produced by msgpackr reference runtime (msgpackr 2.1.4, map16 header):
    // {"attempts": 3, "delay": 1000, "fpof": true}
    byte[] referenceBytes =
        java.util.HexFormat.of()
            .parseHex("de0003a8617474656d70747303a564656c6179cd03e8a466706f66c3");

    var decoded = codec.decodeJobOpts(referenceBytes);

    assertThat(decoded.attempts).isEqualTo(3);
    assertThat(decoded.delay).isEqualTo(1000L);
    assertThat(decoded.failParentOnFailure).isTrue();
    assertThat(codec.encodeJobOpts(decoded)).isEqualTo(referenceBytes);
  }

  @Test
  void acceptsLongOptionNamesWhenDecoding() {
    var longNames = new java.util.LinkedHashMap<String, Object>();
    longNames.put("attempts", 2);
    longNames.put("delay", 0);
    longNames.put("keepLogs", 5);
    longNames.put("removeOnFail", false);

    var decoded = codec.decodeJobOpts(codec.encode(longNames));

    assertThat(decoded.attempts).isEqualTo(2);
    assertThat(decoded.keepLogs).isEqualTo(5);
    assertThat(decoded.removeOnFail).isEqualTo(false);
  }
}
