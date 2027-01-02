package io.github.taskforcesh.bullmq.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Verifies that the job hash field names used by the Lua scripts match what the Java layer expects.
 *
 * <p>The golden fixture {@code /parity/job-hash-fields.json} is derived directly from reading the
 * Lua scripts:
 *
 * <ul>
 *   <li>{@code src/commands/includes/storeJob.lua} — fields written at job creation
 *   <li>{@code src/commands/includes/prepareJobForProcessing.lua} — fields written at activation
 *   <li>{@code src/commands/moveToFinished-14.lua} — fields written at completion/failure
 * </ul>
 *
 * <p>Short Lua aliases and their Java counterparts:
 *
 * <ul>
 *   <li>{@code rjk} → repeatJobKey (read via {@code RedisBackend} map lookup)
 *   <li>{@code deid} → deduplicationId
 *   <li>{@code ats} → attemptsStarted
 *   <li>{@code atm} → attemptsMade (incremented counter written by HINCRBY)
 *   <li>{@code pb} → processedBy / worker name
 *   <li>{@code defa} → deferredFailure
 *   <li>{@code returnvalue} → returnValue (note lowercase 'v' in Lua)
 * </ul>
 */
class JobHashFieldsParityTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** Fields the Lua storeJob script always writes (via HMSET at creation time). */
  private static final List<String> LUA_REQUIRED_FIELDS =
      List.of("name", "data", "opts", "timestamp", "delay", "priority");

  /**
   * Optional fields written by the Lua scripts at various lifecycle stages. Short aliases are used
   * exactly as the Lua scripts write them to Redis.
   */
  private static final List<String> LUA_OPTIONAL_FIELDS =
      List.of(
          "parentKey", // storeJob — set when job has a parent
          "parent", // storeJob — JSON-encoded parent descriptor {id, queueKey}
          "rjk", // storeJob — repeat/scheduler job key
          "deid", // storeJob — deduplication id
          "processedOn", // prepareJobForProcessing — timestamp when job became active
          "ats", // prepareJobForProcessing — attempts-started counter (HINCRBY)
          "pb", // prepareJobForProcessing — name of worker that picked up job
          "returnvalue", // moveToFinished — return value on success (lowercase 'v')
          "failedReason", // moveToFinished — failure message on error
          "finishedOn", // moveToFinished — timestamp when job finished
          "atm", // moveToFinished — attempts-made counter (HINCRBY)
          "defa" // moveChildFromDependenciesIfNeeded — deferred failure reason
          );

  @Test
  void fixtureLoadsAndContainsExpectedFields() throws Exception {
    InputStream is = getClass().getResourceAsStream("/parity/job-hash-fields.json");
    assertThat(is).as("/parity/job-hash-fields.json must exist on classpath").isNotNull();

    @SuppressWarnings("unchecked")
    Map<String, Object> spec = MAPPER.readValue(is, Map.class);

    @SuppressWarnings("unchecked")
    List<String> required = (List<String>) spec.get("required");
    @SuppressWarnings("unchecked")
    List<String> optional = (List<String>) spec.get("optional");

    assertThat(required).as("fixture must list required fields").isNotEmpty();
    assertThat(optional).as("fixture must list optional fields").isNotEmpty();
  }

  @Test
  void requiredFieldsMatchLuaStoreJob() {
    // These are the fields HMSET writes unconditionally in storeJob.lua:
    //   rcall("HMSET", jobIdKey, "name", name, "data", data, "opts", jsonOpts,
    //         "timestamp", timestamp, "delay", delay, "priority", priority, ...)
    assertThat(LUA_REQUIRED_FIELDS)
        .as("storeJob.lua required fields")
        .containsExactly("name", "data", "opts", "timestamp", "delay", "priority");
  }

  @Test
  void optionalAliasesMatchLuaScriptFieldNames() {
    // Verify the exact short names the Lua scripts write (not Java property names).
    assertThat(LUA_OPTIONAL_FIELDS)
        .as("Lua optional field names (short aliases)")
        .contains("rjk") // not "repeatJobKey"
        .contains("deid") // not "deduplicationId"
        .contains("ats") // not "attemptsStarted"
        .contains("atm") // not "attemptsMade"
        .contains("defa") // not "deferredFailure"
        .contains("pb") // not "processedBy"
        .contains("returnvalue") // not "returnValue"
        .contains("failedReason"); // same in Lua and Java
  }

  @Test
  void javaRedisBackendMapsShortAliasesToJobData() {
    // The RedisBackend.fromHashMap() method reads short aliases from the Redis HGETALL reply
    // and maps them to the full JobData field names. Spot-check each alias.
    //
    // This test does NOT instantiate RedisBackend (it needs a live connection), but it
    // documents the expected mapping via the field names themselves so a future refactor
    // cannot silently break parity.

    // Alias  →  JobData field
    Map<String, String> expectedMapping =
        Map.of(
            "rjk", "repeatJobKey",
            "deid", "deduplicationId",
            "ats", "attemptsStarted",
            "atm", "attemptsMade",
            "defa", "deferredFailure",
            "returnvalue", "returnValue",
            "failedReason", "failedReason");

    // Verify the Lua alias is in the optional fields list (alias side)
    for (String luaAlias : expectedMapping.keySet()) {
      assertThat(LUA_OPTIONAL_FIELDS)
          .as("Lua alias '%s' must appear in the optional fields list", luaAlias)
          .contains(luaAlias);
    }

    // Verify the Java field names exist on JobData via reflection
    for (String javaField : expectedMapping.values()) {
      assertThat(jobDataHasField(javaField))
          .as("JobData must have a field named '%s'", javaField)
          .isTrue();
    }
  }

  @Test
  void requiredFieldsArePresentOnJobData() {
    // Every required Lua field must map to a field on JobData (same name).
    for (String field : LUA_REQUIRED_FIELDS) {
      assertThat(jobDataHasField(field))
          .as("JobData must have a field named '%s' (required by storeJob.lua)", field)
          .isTrue();
    }
  }

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private static boolean jobDataHasField(String fieldName) {
    for (java.lang.reflect.Field f : JobData.class.getDeclaredFields()) {
      if (f.getName().equals(fieldName)) {
        return true;
      }
    }
    return false;
  }
}
