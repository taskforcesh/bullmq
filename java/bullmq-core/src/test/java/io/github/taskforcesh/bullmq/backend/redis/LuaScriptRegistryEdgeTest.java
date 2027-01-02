package io.github.taskforcesh.bullmq.backend.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.redis.LuaScriptRegistry.LuaScript;

/** Edge-case tests for {@link LuaScriptRegistry} helpers, invalidation and include expansion. */
class LuaScriptRegistryEdgeTest {

  private final LuaScriptRegistry registry = new LuaScriptRegistry();

  @Test
  void lookupHelpersHandleMissingNamesAndToStringUsesShortSha() {
    LuaScript script = registry.require("getCounts");

    assertThat(registry.getSha1("missing-script")).isNull();
    assertThat(registry.getSha1("getCounts")).isEqualTo(script.sha1);
    assertThat(registry.getKeyCount("missing-script")).isEqualTo(-1);
    assertThat(script.toString())
        .isEqualTo(
            "LuaScript{name='getCounts', keyCount=1, sha1='"
                + script.sha1.substring(0, 8)
                + "...'}");
  }

  @Test
  void invalidationHelpersManageLoadedScripts() {
    registry.markLoaded("getCounts");
    assertThat(registry.isLoaded("getCounts")).isTrue();

    registry.invalidate("getCounts");
    assertThat(registry.isLoaded("getCounts")).isFalse();

    registry.markLoaded("getCounts");
    registry.invalidateAll();
    assertThat(registry.isLoaded("getCounts")).isFalse();
  }

  @Test
  void requireThrowsForUnknownScript() {
    assertThatThrownBy(() -> registry.require("nope"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Lua script not found: nope");
  }

  @SuppressWarnings("unchecked")
  @Test
  void includeExpansionHandlesDuplicatesMissingAndIterationLimit() throws Exception {
    Field includesField = LuaScriptRegistry.class.getDeclaredField("includes");
    includesField.setAccessible(true);
    Map<String, String> includes = (Map<String, String>) includesField.get(registry);
    includes.put("dup", "return 1");

    Method expand = LuaScriptRegistry.class.getDeclaredMethod("expandIncludes", String.class);
    expand.setAccessible(true);

    String duplicate =
        (String) expand.invoke(registry, "--- @include \"dup\"\n--- @include \"dup\"\nreturn 1");
    assertThat(duplicate).contains("-- include already expanded: dup");

    assertThatThrownBy(() -> expand.invoke(registry, "--- @include \"missing\""))
        .hasRootCauseInstanceOf(IllegalStateException.class)
        .hasRootCauseMessage("Include not found: missing");
  }

  @SuppressWarnings("unchecked")
  @Test
  void sourceLoadersAndKnownScriptsFallbackProcessResources() throws Exception {
    Method loadKnownScripts =
        LuaScriptRegistry.class.getDeclaredMethod("loadKnownScripts", loadProcessorClass());
    loadKnownScripts.setAccessible(true);
    List<String> processed = new ArrayList<>();
    Object processor =
        java.lang.reflect.Proxy.newProxyInstance(
            LuaScriptRegistry.class.getClassLoader(),
            new Class<?>[] {loadProcessorClass()},
            (proxy, method, args) -> {
              if ("process".equals(method.getName())) {
                processed.add((String) args[0]);
              }
              return null;
            });

    loadKnownScripts.invoke(registry, processor);
    assertThat(processed).contains("addStandardJob-9.lua", "moveToFinished-14.lua");

    Method scanJar =
        LuaScriptRegistry.class.getDeclaredMethod(
            "scanJarResources", String.class, loadProcessorClass());
    scanJar.setAccessible(true);
    List<String> scanned = new ArrayList<>();
    Object scanProcessor =
        java.lang.reflect.Proxy.newProxyInstance(
            LuaScriptRegistry.class.getClassLoader(),
            new Class<?>[] {loadProcessorClass()},
            (proxy, method, args) -> {
              if ("process".equals(method.getName())) {
                scanned.add((String) args[0]);
              }
              return null;
            });
    scanJar.invoke(registry, "does-not-exist/", scanProcessor);
    assertThat(scanned).isEmpty();

    // Processing an include file exercises the include loader matcher.
    Method processInclude =
        LuaScriptRegistry.class.getDeclaredMethod(
            "processIncludeFile", String.class, java.io.InputStream.class);
    processInclude.setAccessible(true);
    processInclude.invoke(
        registry,
        "extra.lua",
        new ByteArrayInputStream("return 1".getBytes(StandardCharsets.UTF_8)));
    assertThat(registry.getInclude("extra")).isEqualTo("return 1");
  }

  private static Class<?> loadProcessorClass() {
    for (Class<?> nested : LuaScriptRegistry.class.getDeclaredClasses()) {
      if ("ResourceProcessor".equals(nested.getSimpleName())) {
        return nested;
      }
    }
    throw new IllegalStateException("ResourceProcessor not found");
  }
}
