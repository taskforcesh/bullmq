package io.github.taskforcesh.bullmq.backend.redis;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link LuaScriptRegistry} script loading, key counts and SHA1 caching. */
class LuaScriptRegistryTest {

  private final LuaScriptRegistry registry = new LuaScriptRegistry();

  @Test
  void loadsAllReferenceScripts() {
    // The reference repository ships 64 commands plus the bundled includes.
    assertThat(registry.getScriptNames()).hasSize(64);
    assertThat(registry.getScriptNames())
        .contains(
            "addStandardJob",
            "addDelayedJob",
            "addPrioritizedJob",
            "getState",
            "getStateV2",
            "getCounts",
            "getJobs",
            "moveToActive",
            "moveToFinished");
  }

  @Test
  void loadsBundledIncludes() {
    assertThat(registry.getIncludeNames()).hasSize(72);
    assertThat(registry.getIncludeNames())
        .contains(
            "storeJob",
            "addJobInTargetList",
            "deduplicateJob",
            "moveJobFromPrioritizedToActive",
            "prepareJobForProcessing");
    assertThat(registry.getInclude("storeJob")).isNotBlank();
  }

  @Test
  void keyCountMatchesTheHighestKeyReferenceInEachScript() {
    var keyRef = java.util.regex.Pattern.compile("KEYS\\[(\\d+)\\]");

    for (var name : registry.getScriptNames()) {
      var script = registry.require(name);
      var maxRef = 0;
      var matcher = keyRef.matcher(script.content);
      while (matcher.find()) {
        maxRef = Math.max(maxRef, Integer.parseInt(matcher.group(1)));
      }
      assertThat(maxRef).as("highest KEYS[n] in %s", name).isEqualTo(script.keyCount);
    }
  }

  @Test
  void everyScriptHasADistinctSha1() {
    var shas = registry.getScriptNames().stream().map(registry::getSha1).toList();

    assertThat(shas).doesNotContainNull().doesNotHaveDuplicates();
  }

  @Test
  void requireRejectsUnknownScript() {
    assertThat(registry.get("missingScript")).isNull();
    assertThat(registry.getKeyCount("missingScript")).isEqualTo(-1);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> registry.require("missingScript"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("missingScript");
  }

  @Test
  void keepsKeyCountsFromScriptFileNames() {
    assertThat(registry.getKeyCount("addStandardJob")).isEqualTo(9);
    assertThat(registry.getKeyCount("addDelayedJob")).isEqualTo(6);
    assertThat(registry.getKeyCount("addPrioritizedJob")).isEqualTo(9);
    assertThat(registry.getKeyCount("getState")).isEqualTo(8);
    assertThat(registry.getKeyCount("getStateV2")).isEqualTo(8);
    assertThat(registry.getKeyCount("getCounts")).isEqualTo(1);
    assertThat(registry.getKeyCount("getJobs")).isEqualTo(1);
    assertThat(registry.getKeyCount("updateProgress")).isEqualTo(3);
    assertThat(registry.getKeyCount("updateData")).isEqualTo(1);
  }

  @Test
  void expandsIncludesAndComputesSha1() {
    var script = registry.require("getState");

    assertThat(script.content).isNotBlank();
    assertThat(script.content).doesNotContain("@include");
    assertThat(script.sha1).hasSize(40).matches("[0-9a-f]{40}");
    assertThat(registry.getSha1("getState")).isEqualTo(script.sha1);
  }

  @Test
  void everyScriptIsNonEmptyWithValidSha1() {
    for (var name : registry.getScriptNames()) {
      var script = registry.require(name);
      assertThat(script.content).as("content of %s", name).isNotBlank();
      assertThat(script.sha1).as("sha1 of %s", name).hasSize(40);
    }
  }

  @Test
  void tracksLoadedAndInvalidatedScripts() {
    assertThat(registry.isLoaded("getState")).isFalse();

    registry.markLoaded("getState");
    assertThat(registry.isLoaded("getState")).isTrue();

    registry.invalidate("getState");
    assertThat(registry.isLoaded("getState")).isFalse();
  }
}
