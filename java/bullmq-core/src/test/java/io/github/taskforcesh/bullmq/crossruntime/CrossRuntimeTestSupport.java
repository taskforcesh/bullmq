package io.github.taskforcesh.bullmq.crossruntime;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;

import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.github.taskforcesh.bullmq.test.RedisTestBase;

/**
 * Shared support for Node.js <-> Java cross-runtime parity integration tests.
 *
 * <p>Tests require the Node.js harness under {@code java/cross-runtime} with installed dependencies
 * ({@code npm install --prefix java/cross-runtime}) and a {@code node} executable on {@code PATH}.
 * When those prerequisites are missing the tests are skipped via JUnit assumptions, unless the
 * Maven property {@code bullmq.crossruntime.required=true} (set by the {@code cross-runtime}
 * profile) is active, in which case they fail.
 */
abstract class CrossRuntimeTestSupport extends RedisTestBase {

  /** Creates connection options pointing at the Testcontainers Redis instance. */
  protected ConnectionOptions connectionOptions() {
    return ConnectionOptions.builder()
        .host(getRedisHost())
        .port(getRedisPort())
        .timeout(Duration.ofSeconds(30))
        .build();
  }

  /** Creates a Redis backend bound to a queue name and key prefix. */
  protected RedisBackend createBackend(String queueName, String prefix) {
    var queueOptions =
        QueueBaseOptions.builder()
            .name(queueName)
            .prefix(prefix)
            .connection(connectionOptions())
            .build();
    return (RedisBackend)
        BackendBuilder.create(connectionOptions(), queueOptions)
            .buildAndWaitReady(Duration.ofSeconds(30), Duration.ofMillis(100));
  }

  /** Awaits an async operation with a 30 second timeout, wrapping failures in AssertionError. */
  protected static <T> T await(CompletionStage<T> stage) {
    try {
      return stage.toCompletableFuture().get(30, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new AssertionError("Async operation failed", e);
    }
  }

  /** Returns a short unique identifier suitable for queue names and key prefixes. */
  protected static String uniqueId() {
    return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  /** Base environment variables shared by all harness scripts. */
  protected Map<String, String> baseEnv(String queueName, String prefix) {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("REDIS_HOST", getRedisHost());
    env.put("REDIS_PORT", String.valueOf(getRedisPort()));
    env.put("QUEUE_NAME", queueName);
    env.put("PREFIX", prefix);
    return env;
  }

  /**
   * Verifies Node.js harness prerequisites, skipping the test or failing hard depending on {@code
   * bullmq.crossruntime.required}.
   */
  protected static void requireCrossRuntimePrerequisites() {
    Path dir = findCrossRuntimeDir();
    if (dir == null) {
      skipOrFail(
          "java/cross-runtime harness directory not found from user.dir="
              + Path.of(System.getProperty("user.dir", ".")).toAbsolutePath());
      return;
    }
    if (!Files.isRegularFile(dir.resolve("package.json"))) {
      skipOrFail("package.json missing in " + dir);
      return;
    }
    if (!Files.isDirectory(dir.resolve("node_modules"))) {
      skipOrFail("node_modules missing in " + dir + "; run `npm install --prefix " + dir + "`");
      return;
    }
    if (!Files.isDirectory(dir.resolve("node_modules").resolve("bullmq"))) {
      skipOrFail(
          "bullmq npm package missing in "
              + dir.resolve("node_modules")
              + "; run `npm install --prefix "
              + dir
              + "`");
      return;
    }
    if (!isNodeAvailable()) {
      skipOrFail("`" + nodeCommand() + "` executable is not available on PATH");
    }
  }

  private static void skipOrFail(String reason) {
    if (Boolean.parseBoolean(System.getProperty("bullmq.crossruntime.required", "false"))) {
      throw new AssertionError("Cross-runtime test prerequisites missing: " + reason);
    }
    Assumptions.assumeTrue(false, "Skipping cross-runtime test: " + reason);
  }

  /** Locates the java/cross-runtime harness directory from the current Maven/module directory. */
  protected static Path findCrossRuntimeDir() {
    String configured = System.getProperty("bullmq.crossruntime.dir");
    if (configured == null || configured.isBlank()) {
      configured = System.getProperty("m6.crossRuntimeDir");
    }
    if (configured != null && !configured.isBlank()) {
      Path path = Path.of(configured).toAbsolutePath().normalize();
      return Files.isDirectory(path) ? path : null;
    }
    Path current = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    for (int depth = 0; depth <= 5 && current != null; depth++) {
      Path direct = current.resolve("cross-runtime");
      if (Files.isRegularFile(direct.resolve("package.json"))) {
        return direct;
      }
      Path nested = current.resolve("java").resolve("cross-runtime");
      if (Files.isRegularFile(nested.resolve("package.json"))) {
        return nested;
      }
      current = current.getParent();
    }
    return null;
  }

  /** Returns the Node executable name for the current platform. */
  protected static String nodeCommand() {
    String os = System.getProperty("os.name", "").toLowerCase();
    return os.contains("win") ? "node.exe" : "node";
  }

  private static boolean isNodeAvailable() {
    Process process = null;
    try {
      ProcessBuilder pb = new ProcessBuilder(nodeCommand(), "--version");
      pb.redirectErrorStream(true);
      process = pb.start();
      if (!process.waitFor(5, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        return false;
      }
      return process.exitValue() == 0;
    } catch (IOException e) {
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    } finally {
      if (process != null && process.isAlive()) {
        process.destroyForcibly();
      }
    }
  }

  /**
   * Runs a Node.js harness script from {@code java/cross-runtime}, returning its combined output.
   * Throws AssertionError when the process fails or exceeds the timeout.
   */
  protected static String runNode(String script, Map<String, String> env, Duration timeout) {
    Path dir = findCrossRuntimeDir();
    if (dir == null) {
      throw new AssertionError("java/cross-runtime harness directory not found");
    }
    Process process = null;
    Thread reader = null;
    StringBuilder output = new StringBuilder();
    try {
      ProcessBuilder pb = new ProcessBuilder(nodeCommand(), script);
      pb.directory(dir.toFile());
      pb.redirectErrorStream(true);
      pb.environment().putAll(env);
      process = pb.start();
      try {
        process.getOutputStream().close();
      } catch (IOException ignored) {
        // Process standard input is not used.
      }
      final Process running = process;
      reader =
          new Thread(
              () -> {
                try (BufferedReader br =
                    new BufferedReader(
                        new InputStreamReader(running.getInputStream(), StandardCharsets.UTF_8))) {
                  String line;
                  while ((line = br.readLine()) != null) {
                    synchronized (output) {
                      output.append(line).append('\n');
                    }
                  }
                } catch (IOException ignored) {
                  // Stream closed during shutdown.
                }
              },
              "node-harness-" + script);
      reader.setDaemon(true);
      reader.start();

      boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
      if (!finished) {
        process.destroy();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
          process.destroyForcibly();
        }
        throw new AssertionError(
            "Node script "
                + script
                + " timed out after "
                + timeout
                + "\nOutput:\n"
                + snapshot(output));
      }
      reader.join(5000);
      String out = snapshot(output);
      if (process.exitValue() != 0) {
        throw new AssertionError(
            "Node script "
                + script
                + " exited with code "
                + process.exitValue()
                + "\nOutput:\n"
                + out);
      }
      return out;
    } catch (IOException e) {
      throw new AssertionError("Failed to start Node script " + script + ": " + e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while running Node script " + script, e);
    } finally {
      if (process != null && process.isAlive()) {
        process.destroyForcibly();
      }
      if (reader != null) {
        try {
          reader.join(1000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  private static String snapshot(StringBuilder output) {
    synchronized (output) {
      return output.toString();
    }
  }

  /** Returns the last non-blank line of output, expected to hold the script's JSON payload. */
  protected static String lastNonBlankLine(String output) {
    String[] lines = output.split("\\R");
    for (int i = lines.length - 1; i >= 0; i--) {
      if (!lines[i].isBlank()) {
        return lines[i].trim();
      }
    }
    return "";
  }

  /** Waits until a condition becomes true or the timeout elapses. */
  protected static void awaitCondition(Check condition, long timeoutMillis, String description)
      throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMillis;
    while (System.currentTimeMillis() < deadline) {
      if (condition.test()) {
        return;
      }
      Thread.sleep(25);
    }
    if (!condition.test()) {
      throw new AssertionError("Timed out waiting for " + description);
    }
  }

  /** Boolean condition used with {@link #awaitCondition}. */
  @FunctionalInterface
  protected interface Check {
    boolean test() throws Exception;
  }
}
