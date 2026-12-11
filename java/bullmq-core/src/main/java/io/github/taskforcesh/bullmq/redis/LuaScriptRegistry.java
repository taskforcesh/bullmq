package io.github.taskforcesh.bullmq.redis;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Loads and caches the shared, pre-flattened Lua command scripts that are
 * bundled as classpath resources (copied from the repository's {@code src/commands/}
 * folder at build time). These scripts are the single source of truth shared
 * with every other BullMQ runtime and are never modified here.
 */
public final class LuaScriptRegistry {

    private final Map<String, LuaScript> scripts = new HashMap<>();
    private final Map<String, String> sha1Cache = new HashMap<>();

    /**
     * Creates a new registry and loads all Lua scripts from the classpath.
     *
     * @throws IllegalStateException if no scripts are found
     */
    public LuaScriptRegistry() {
        loadScripts();
        if (scripts.isEmpty()) {
            throw new IllegalStateException("No Lua scripts found on classpath. " +
                "Ensure scripts are copied via maven-resources-plugin to target/classes/lua/");
        }
    }

    /**
     * Gets a script by command name.
     *
     * @param name the command name (without the key count suffix)
     * @return the LuaScript
     * @throws IllegalArgumentException if the script is not found
     */
    public LuaScript get(String name) {
        Objects.requireNonNull(name, "name must not be null");
        LuaScript script = scripts.get(name);
        if (script == null) {
            throw new IllegalArgumentException("Lua command '" + name + "' was not found among the loaded scripts. " +
                "Available: " + scripts.keySet());
        }
        return script;
    }

    /**
     * Gets the SHA1 hash of a script, computing and caching it if needed.
     *
     * @param name the command name
     * @return the SHA1 hash in hexadecimal
     */
    public String getSha1(String name) {
        return sha1Cache.computeIfAbsent(name, n -> computeSha1(scripts.get(n).content()));
    }

    /**
     * Invalidates the SHA1 cache for a script (e.g., after NOSCRIPT error).
     *
     * @param name the command name
     */
    public void invalidateSha1(String name) {
        sha1Cache.remove(name);
    }

    /**
     * Returns an unmodifiable view of all loaded scripts.
     *
     * @return map of command name to LuaScript
     */
    public Map<String, LuaScript> getAll() {
        return Collections.unmodifiableMap(scripts);
    }

    /**
     * Returns the number of loaded scripts.
     *
     * @return the count
     */
    public int size() {
        return scripts.size();
    }

    private void loadScripts() {
        ClassLoader classLoader = getClass().getClassLoader();

        // Try to load from the lua/ directory in resources
        try (var resources = classLoader.getResources("lua/")) {
            while (resources.hasMoreElements()) {
                var url = resources.nextElement();
                loadFromUrl(url);
            }
        } catch (IOException e) {
            // Fall through to classpath scanning
        }

        // Also scan classpath for .lua files
        scanClasspath(classLoader);
    }

    private void loadFromUrl(java.net.URL url) {
        try {
            if ("file".equals(url.getProtocol())) {
                java.io.File dir = new java.io.File(url.toURI());
                loadFromDirectory(dir);
            } else if ("jar".equals(url.getProtocol())) {
                String jarPath = url.getPath();
                int bangIndex = jarPath.indexOf('!');
                if (bangIndex > 0) {
                    String jarFilePath = jarPath.substring(0, bangIndex);
                    String entryPath = jarPath.substring(bangIndex + 1);
                    if (entryPath.startsWith("/")) {
                        entryPath = entryPath.substring(1);
                    }
                    loadFromJar(jarFilePath, entryPath);
                }
            }
        } catch (Exception e) {
            // Ignore and continue
        }
    }

    private void loadFromDirectory(java.io.File dir) {
        if (!dir.exists() || !dir.isDirectory()) {
            return;
        }
        java.io.File[] files = dir.listFiles((d, name) -> name.endsWith(".lua"));
        if (files == null) {
            return;
        }
        for (java.io.File file : files) {
            loadScriptFile(file.getName(), file);
        }
        // Also load from includes/ subdirectory
        java.io.File includesDir = new java.io.File(dir, "includes");
        if (includesDir.exists() && includesDir.isDirectory()) {
            java.io.File[] includeFiles = includesDir.listFiles((d, name) -> name.endsWith(".lua"));
            if (includeFiles != null) {
                for (java.io.File file : includeFiles) {
                    loadScriptFile("includes/" + file.getName(), file);
                }
            }
        }
    }

    private void loadFromJar(String jarFilePath, String entryPrefix) {
        try (JarFile jar = new JarFile(jarFilePath)) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.startsWith(entryPrefix) && name.endsWith(".lua") && !entry.isDirectory()) {
                    String relativeName = name.substring(entryPrefix.length());
                    try (InputStream is = jar.getInputStream(entry)) {
                        String content = readStream(is);
                        parseAndStore(relativeName, content);
                    }
                }
            }
        } catch (IOException e) {
            // Ignore
        }
    }

    private void loadScriptFile(String name, java.io.File file) {
        try (var is = new java.io.FileInputStream(file)) {
            String content = readStream(is);
            parseAndStore(name, content);
        } catch (IOException e) {
            // Ignore
        }
    }

    private void scanClasspath(ClassLoader classLoader) {
        // Scan for resources under lua/
        try {
            var resources = classLoader.getResources("lua");
            while (resources.hasMoreElements()) {
                var url = resources.nextElement();
                loadFromUrl(url);
            }
        } catch (IOException e) {
            // Ignore
        }
    }

    private void parseAndStore(String fileName, String content) {
        // File names look like "addStandardJob-9.lua" or "includes/addBaseMarkerIfNeeded.lua"
        String withoutExt = fileName.endsWith(".lua") ? fileName.substring(0, fileName.length() - 4) : fileName;

        // For include files, just store with their path as name (no key count parsing)
        if (fileName.startsWith("includes/")) {
            scripts.put(withoutExt, new LuaScript(withoutExt, 0, content));
            return;
        }

        int dashIndex = withoutExt.lastIndexOf('-');
        if (dashIndex < 0) {
            // No key count in name, store as-is with 0 keys
            scripts.put(withoutExt, new LuaScript(withoutExt, 0, content));
            return;
        }

        String keyCountStr = withoutExt.substring(dashIndex + 1);
        try {
            int numberOfKeys = Integer.parseInt(keyCountStr);
            String name = withoutExt.substring(0, dashIndex);
            scripts.put(name, new LuaScript(name, numberOfKeys, content));
        } catch (NumberFormatException e) {
            // Not a valid key count, store as-is
            scripts.put(withoutExt, new LuaScript(withoutExt, 0, content));
        }
    }

    private String readStream(InputStream is) throws IOException {
        try (var reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
            char[] buffer = new char[8192];
            StringBuilder sb = new StringBuilder();
            int read;
            while ((read = reader.read(buffer)) != -1) {
                sb.append(buffer, 0, read);
            }
            return sb.toString();
        }
    }

    private String computeSha1(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] hash = digest.digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 not available", e);
        }
    }
}