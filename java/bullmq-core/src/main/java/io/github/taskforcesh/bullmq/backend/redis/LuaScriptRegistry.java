package io.github.taskforcesh.bullmq.backend.redis;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import io.github.taskforcesh.bullmq.util.IoUtils;

/**
 * Lua script registry with classpath scanning, SHA1 caching, and NOSCRIPT fallback. Matches C#
 * script-loader.ts behavior exactly.
 */
public final class LuaScriptRegistry {

  private static final String LUA_RESOURCE_PATH = "lua/";
  private static final Pattern SCRIPT_PATTERN = Pattern.compile("^(.+)-(\\d+)\\.lua$");
  private static final Pattern INCLUDE_PATTERN = Pattern.compile("^(.+)\\.lua$");

  private final Map<String, LuaScript> scripts = new ConcurrentHashMap<>();
  private final Map<String, String> includes = new ConcurrentHashMap<>();
  private final Set<String> loadedScripts = ConcurrentHashMap.newKeySet();

  /**
   * Loads all Lua scripts from classpath. Scans resources under /lua/ for *.lua and includes/*.lua
   * files.
   */
  public LuaScriptRegistry() {
    loadScripts();
  }

  /** Loads all Lua scripts from the classpath. */
  private void loadScripts() {
    // Load includes FIRST (needed for script expansion)
    loadResourceDirectory(LUA_RESOURCE_PATH + "includes/", this::processIncludeFile);

    // Load main scripts (will expand includes)
    loadResourceDirectory(LUA_RESOURCE_PATH, this::processScriptFile);
  }

  /** Loads resources from a directory path. */
  private void loadResourceDirectory(String path, ResourceProcessor processor) {
    try {
      var classLoader = LuaScriptRegistry.class.getClassLoader();
      var resources = classLoader.getResources(path);

      while (resources.hasMoreElements()) {
        var url = resources.nextElement();
        if ("file".equals(url.getProtocol())) {
          var dir = new java.io.File(url.toURI());
          if (dir.isDirectory()) {
            var files = dir.listFiles();
            if (files != null) {
              for (var file : files) {
                if (file.isFile() && file.getName().endsWith(".lua")) {
                  try (var is = new java.io.FileInputStream(file)) {
                    processor.process(file.getName(), is);
                  }
                }
              }
            }
          }
        } else if ("jar".equals(url.getProtocol())) {
          // Handle JAR resources - use classpath scanning
          scanJarResources(path, processor);
        }
      }
    } catch (Exception e) {
      throw new IllegalStateException("Failed to load Lua scripts from " + path, e);
    }
  }

  /** Scans JAR resources for Lua scripts. */
  private void scanJarResources(String path, ResourceProcessor processor) {
    try {
      var classLoader = LuaScriptRegistry.class.getClassLoader();
      var resource = classLoader.getResource(path);
      if (resource == null) return;

      var url = resource.toString();
      if (url.startsWith("jar:")) {
        // Extract JAR file path
        var jarPath = url.substring(4, url.indexOf("!"));
        try (var jarFile = new java.util.jar.JarFile(new java.net.URL(jarPath).getFile())) {
          var entries = jarFile.entries();
          while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            var name = entry.getName();
            if (name.startsWith(path) && name.endsWith(".lua") && !name.equals(path)) {
              var fileName = name.substring(path.length());
              try (var is = jarFile.getInputStream(entry)) {
                processor.process(fileName, is);
              }
            }
          }
        }
      }
    } catch (Exception e) {
      // Fallback: try to load known scripts directly
      loadKnownScripts(processor);
    }
  }

  /** Fallback: load known script names directly. */
  private void loadKnownScripts(ResourceProcessor processor) {
    String[] knownScripts = {
      "addDelayedJob-6.lua",
      "addJobScheduler-11.lua",
      "addLog-2.lua",
      "addParentJob-6.lua",
      "addPrioritizedJob-9.lua",
      "addStandardJob-9.lua",
      "changeDelay-4.lua",
      "changePriority-7.lua",
      "cleanJobsInSet-3.lua",
      "drain-5.lua",
      "extendLock-2.lua",
      "extendLocks-1.lua",
      "getCounts-1.lua",
      "getCountsPerPriority-2.lua",
      "getDependencyCounts-4.lua",
      "getJobs-1.lua",
      "getJobScheduler-1.lua",
      "getMetrics-2.lua",
      "getRanges-1.lua",
      "getRateLimitTtl-2.lua",
      "getState-8.lua",
      "getStateV2-8.lua",
      "isFinished-3.lua",
      "isJobInList-1.lua",
      "isMaxed-2.lua",
      "moveJobFromActiveToWait-9.lua",
      "moveJobsToWait-8.lua",
      "moveStalledJobsToWait-9.lua",
      "moveToActive-11.lua",
      "moveToDelayed-11.lua",
      "moveToFinished-14.lua",
      "moveToWaitingChildren-7.lua",
      "obliterate-2.lua",
      "paginate-1.lua",
      "pause-7.lua",
      "promote-9.lua",
      "relayAckInbox-1.lua",
      "relayDeleteRetained-1.lua",
      "relayGet-1.lua",
      "relayGetNamespaces-1.lua",
      "relayHeartbeat-1.lua",
      "relayPublish-1.lua",
      "relayReadInbox-1.lua",
      "relayRegisterNode-1.lua",
      "relayRemoveEndpoint-1.lua",
      "relaySubscribe-1.lua",
      "relaySweep-1.lua",
      "relayTrimInbox-1.lua",
      "relayTouchNamespace-1.lua",
      "relayUnregisterNode-1.lua",
      "releaseLock-1.lua",
      "releaseParentIfNoPendingDependencies-2.lua",
      "removeChildDependency-1.lua",
      "removeDeduplicationKey-1.lua",
      "removeJob-2.lua",
      "removeJobScheduler-3.lua",
      "removeOrphanedJobs-1.lua",
      "removeUnprocessedChildren-2.lua",
      "reprocessJob-9.lua",
      "retryJob-11.lua",
      "saveStacktrace-1.lua",
      "updateData-1.lua",
      "updateJobScheduler-12.lua",
      "updateProgress-3.lua"
    };

    for (String script : knownScripts) {
      try (var is =
          LuaScriptRegistry.class
              .getClassLoader()
              .getResourceAsStream(LUA_RESOURCE_PATH + script)) {
        if (is != null) {
          processor.process(script, is);
        }
      } catch (IOException ignored) {
      }
    }

    String[] knownIncludes = {"includes/base.lua", "includes/commands.lua", "includes/queue.lua"};

    for (String include : knownIncludes) {
      try (var is =
          LuaScriptRegistry.class
              .getClassLoader()
              .getResourceAsStream(LUA_RESOURCE_PATH + include)) {
        if (is != null) {
          processor.process(include, is);
        }
      } catch (IOException ignored) {
      }
    }
  }

  private void processScriptFile(String fileName, InputStream is) throws IOException {
    var content = IoUtils.readFully(is);
    var matcher = SCRIPT_PATTERN.matcher(fileName);
    if (matcher.matches()) {
      var name = matcher.group(1);
      var keyCount = Integer.parseInt(matcher.group(2));
      // Expand @include directives
      var expandedContent = expandIncludes(content);
      var sha1 = computeSha1(expandedContent);
      scripts.put(name, new LuaScript(name, expandedContent, keyCount, sha1));
    }
  }

  /** Expands @include directives in Lua script content iteratively until no more includes. */
  private String expandIncludes(String content) {
    var result = content;
    // Match both --- @include "includes/name" and --- @include "name" (Lua comment style with 3
    // dashes)
    var includePattern = Pattern.compile("--- @include\\s+\"(?:includes/)?([^\"]+)\"");
    var expandedIncludes = new java.util.HashSet<String>();
    boolean changed;
    int iterations = 0;
    do {
      changed = false;
      var matcher = includePattern.matcher(result);
      var buffer = new StringBuilder();
      int lastEnd = 0;
      while (matcher.find()) {
        var includeName = matcher.group(1);
        // Append content before this include
        buffer.append(result, lastEnd, matcher.start());
        if (expandedIncludes.contains(includeName)) {
          // Already expanded, replace with comment
          buffer.append("-- include already expanded: ").append(includeName);
        } else {
          var includeContent = includes.get(includeName);
          if (includeContent != null) {
            expandedIncludes.add(includeName);
            // Recursively expand the include content
            var expandedInclude = expandIncludes(includeContent);
            buffer.append(expandedInclude);
            changed = true;
          } else {
            throw new IllegalStateException("Include not found: " + includeName);
          }
        }
        lastEnd = matcher.end();
      }
      // Append remaining content
      buffer.append(result.substring(lastEnd));
      result = buffer.toString();
      iterations++;
      if (iterations > 100) {
        throw new IllegalStateException(
            "Too many include expansion iterations, possible circular reference");
      }
    } while (changed);
    return result;
  }

  private void processIncludeFile(String fileName, InputStream is) throws IOException {
    var content = IoUtils.readFully(is);
    var matcher = INCLUDE_PATTERN.matcher(fileName);
    if (matcher.matches()) {
      var name = matcher.group(1);
      includes.put(name, content);
    }
  }

  /**
   * Gets a script by name.
   *
   * @param name Script name (e.g., "addStandardJob", "moveToActive")
   * @return LuaScript or null if not found
   */
  public LuaScript get(String name) {
    return scripts.get(name);
  }

  /**
   * Gets a script by name, throwing if not found.
   *
   * @param name Script name
   * @return LuaScript
   * @throws IllegalArgumentException if script not found
   */
  public LuaScript require(String name) {
    var script = scripts.get(name);
    if (script == null) {
      throw new IllegalArgumentException("Lua script not found: " + name);
    }
    return script;
  }

  /**
   * Gets an include by name.
   *
   * @param name Include name (e.g., "base", "commands")
   * @return Include content or null
   */
  public String getInclude(String name) {
    return includes.get(name);
  }

  /**
   * Gets the SHA1 of a script.
   *
   * @param name Script name
   * @return SHA1 hex string or null
   */
  public String getSha1(String name) {
    var script = scripts.get(name);
    return script != null ? script.sha1 : null;
  }

  /**
   * Gets the key count for a script.
   *
   * @param name Script name
   * @return Key count or -1 if not found
   */
  public int getKeyCount(String name) {
    var script = scripts.get(name);
    return script != null ? script.keyCount : -1;
  }

  /**
   * Returns all script names.
   *
   * @return Set of script names
   */
  public Set<String> getScriptNames() {
    return Collections.unmodifiableSet(scripts.keySet());
  }

  /**
   * Returns all include names.
   *
   * @return Set of include names
   */
  public Set<String> getIncludeNames() {
    return Collections.unmodifiableSet(includes.keySet());
  }

  /**
   * Marks a script as loaded in Redis (SCRIPT LOAD executed).
   *
   * @param name Script name
   */
  public void markLoaded(String name) {
    loadedScripts.add(name);
  }

  /**
   * Checks if a script is marked as loaded.
   *
   * @param name Script name
   * @return true if loaded
   */
  public boolean isLoaded(String name) {
    return loadedScripts.contains(name);
  }

  /**
   * Invalidates a script (e.g., after NOSCRIPT error).
   *
   * @param name Script name
   */
  public void invalidate(String name) {
    loadedScripts.remove(name);
  }

  /** Invalidates all scripts (e.g., after FLUSHALL or SCRIPT FLUSH). */
  public void invalidateAll() {
    loadedScripts.clear();
  }

  /** Computes SHA1 hash of content. */
  private static String computeSha1(String content) {
    try {
      var digest = MessageDigest.getInstance("SHA-1");
      var hash = digest.digest(content.getBytes(StandardCharsets.UTF_8));
      var hex = new StringBuilder();
      for (byte b : hash) {
        hex.append(String.format("%02x", b));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-1 not available", e);
    }
  }

  @FunctionalInterface
  private interface ResourceProcessor {
    void process(String fileName, InputStream is) throws IOException;
  }

  /** Lua script metadata. */
  public static final class LuaScript {
    public final String name;
    public final String content;
    public final int keyCount;
    public final String sha1;

    public LuaScript(String name, String content, int keyCount, String sha1) {
      this.name = name;
      this.content = content;
      this.keyCount = keyCount;
      this.sha1 = sha1;
    }

    @Override
    public String toString() {
      return "LuaScript{name='"
          + name
          + "', keyCount="
          + keyCount
          + ", sha1='"
          + sha1.substring(0, 8)
          + "...'}";
    }
  }
}
