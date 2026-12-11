package io.github.taskforcesh.bullmq.redis;

/**
 * A single shared Lua command, loaded from a classpath resource.
 * The number of {@code KEYS} is encoded in the file name as
 * {@code <name>-<numKeys>.lua}.
 */
public record LuaScript(String name, int numberOfKeys, String content) {
}