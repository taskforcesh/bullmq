package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.LinkedHashMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.serialization.OptsCodec;

/**
 * Verifies backward and forward compatibility of job option serialization (SA6-09).
 *
 * <p>Covers: unknown fields ignored during decode, known fields preserved, v1 opts (long names)
 * accepted alongside v2 opts (short names).
 */
class M6SchemaEvolutionIntegrationTest extends M3RedisTestSupport {

  private static final String QUEUE_NAME = "m6-schema-evolution";
  private static final OptsCodec CODEC = new OptsCodec();

  private RedisBackend backend;
  private Queue queue;

  @BeforeEach
  void setup() {
    backend = createBackend(QUEUE_NAME);
    queue = new Queue(backend, QUEUE_NAME, PREFIX);
    backend.getConnection().flushAll();
  }

  @AfterEach
  void teardown() {
    if (backend != null) backend.close();
  }

  /**
   * Unknown fields in job opts are silently ignored — a job encoded with a hypothetical "v1" opts
   * field (e.g. a future "maxConcurrency" that this version doesn't know) must be decoded without
   * throwing an exception, and known fields must be preserved.
   */
  @Test
  void unknownOptsFieldsAreIgnoredDuringDecode() {
    // Build a map that contains all known fields PLUS unknown ones (future fields)
    var optsMap = new LinkedHashMap<String, Object>();
    optsMap.put("attempts", 3);
    optsMap.put("delay", 0L);
    optsMap.put("futureUnknownField", "some-future-value");
    optsMap.put("anotherUnknownField", 42);

    byte[] encoded = CODEC.encode(optsMap);

    // Decoding must NOT throw
    assertThatCode(() -> CODEC.decodeJobOpts(encoded)).doesNotThrowAnyException();

    // Known fields must be preserved
    JobsOptions decoded = CODEC.decodeJobOpts(encoded);
    assertThat(decoded.attempts).isEqualTo(3);
    assertThat(decoded.delay).isEqualTo(0L);
  }

  /**
   * Short-name encoded opts (v2: "de", "fpof", etc.) are decoded correctly by the current parser —
   * same as what is in production.
   */
  @Test
  void shortNameOptsDecodedCorrectly() {
    var opts =
        JobsOptions.builder()
            .attempts(5)
            .delay(1000L)
            .failParentOnFailure(true)
            .keepLogs(100)
            .build();

    byte[] encoded = CODEC.encodeJobOpts(opts);
    JobsOptions decoded = CODEC.decodeJobOpts(encoded);

    assertThat(decoded.attempts).isEqualTo(5);
    assertThat(decoded.delay).isEqualTo(1000L);
    assertThat(decoded.failParentOnFailure).isTrue();
    assertThat(decoded.keepLogs).isEqualTo(100);
  }

  /**
   * Long-name encoded opts (v1 style: "failParentOnFailure", "keepLogs") are also decoded correctly
   * by the current parser.
   */
  @Test
  void longNameOptsDecodedCorrectly() {
    // Simulate v1 opts with long field names (like old BullMQ versions before short-name
    // optimization)
    var optsMap = new LinkedHashMap<String, Object>();
    optsMap.put("attempts", 2);
    optsMap.put("delay", 500L);
    optsMap.put("failParentOnFailure", true);
    optsMap.put("keepLogs", 50);

    byte[] encoded = CODEC.encode(optsMap);
    JobsOptions decoded = CODEC.decodeJobOpts(encoded);

    assertThat(decoded.attempts).isEqualTo(2);
    assertThat(decoded.delay).isEqualTo(500L);
    assertThat(decoded.failParentOnFailure).isTrue();
    assertThat(decoded.keepLogs).isEqualTo(50);
  }

  /** Mixed short and long names in the same map are decoded correctly. */
  @Test
  void mixedShortAndLongNameOptsDecodedCorrectly() {
    var optsMap = new LinkedHashMap<String, Object>();
    optsMap.put("attempts", 1);
    optsMap.put("delay", 0L);
    optsMap.put("fpof", true); // short name for failParentOnFailure
    optsMap.put("keepLogs", 10); // long name for keepLogs (kl is the short form)

    byte[] encoded = CODEC.encode(optsMap);
    JobsOptions decoded = CODEC.decodeJobOpts(encoded);

    assertThat(decoded.attempts).isEqualTo(1);
    assertThat(decoded.failParentOnFailure).isTrue();
    assertThat(decoded.keepLogs).isEqualTo(10);
  }

  /** A job added with current opts encoding can be fetched and its opts decoded correctly. */
  @Test
  void jobWithCurrentOptsEncodingRoundTrips() {
    var opts = JobsOptions.builder().attempts(3).delay(0L).keepLogs(5).build();

    Job job = await(queue.add("roundtrip", "{\"key\":\"value\"}", opts));
    assertThat(job.getId()).isNotBlank();

    JobData stored = await(queue.getJob(job.getId()));
    assertThat(stored).isNotNull();
    assertThat(stored.attempts).isEqualTo(3);
    assertThat(stored.name).isEqualTo("roundtrip");
  }
}
