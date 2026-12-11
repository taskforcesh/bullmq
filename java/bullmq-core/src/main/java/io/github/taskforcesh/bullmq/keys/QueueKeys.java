package io.github.taskforcesh.bullmq.keys;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Builds the fully-qualified Redis keys used by a queue.
 *
 * Mirrors the reference Node.js {@code QueueKeys} class so that every runtime
 * addresses the exact same keys, which is what allows the shared Lua scripts to
 * operate identically regardless of the client language.
 */
public final class QueueKeys {

    /**
     * The key prefix (defaults to "bull").
     */
    private final String prefix;

    /**
     * Creates a new QueueKeys with the default prefix "bull".
     */
    public QueueKeys() {
        this("bull");
    }

    /**
     * Creates a new QueueKeys with the given prefix.
     *
     * @param prefix the key prefix
     */
    public QueueKeys(String prefix) {
        this.prefix = Objects.requireNonNull(prefix, "prefix must not be null");
    }

    /**
     * The set of named sub-keys for a queue (e.g. wait, active, delayed, meta,
     * events, ...). The empty key maps to the queue's base key
     * ({@code "<prefix>:<name>:"}).
     *
     * @param name the queue name
     * @return an unmodifiable map of key types to fully qualified Redis keys
     */
    public Map<String, String> getKeys(String name) {
        Objects.requireNonNull(name, "name must not be null");
        Map<String, String> keys = new HashMap<>(KEY_TYPES.length);
        for (String keyType : KEY_TYPES) {
            keys.put(keyType, toKey(name, keyType));
        }
        return Collections.unmodifiableMap(keys);
    }

    /**
     * Builds a single namespaced sub-key of the given type.
     *
     * @param name the queue name
     * @param type the key type
     * @return the fully qualified Redis key
     */
    public String toKey(String name, String type) {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(type, "type must not be null");
        return getQueueQualifiedName(name) + ":" + type;
    }

    /**
     * The queue's fully-qualified name ({@code "<prefix>:<name>"}).
     *
     * @param name the queue name
     * @return the qualified queue name
     */
    public String getQueueQualifiedName(String name) {
        Objects.requireNonNull(name, "name must not be null");
        return prefix + ":" + name;
    }

    /**
     * Returns the key prefix.
     *
     * @return the prefix
     */
    public String getPrefix() {
        return prefix;
    }

    /**
     * All known key types in the exact order as the reference implementation.
     * The empty string represents the base key.
     */
    private static final String[] KEY_TYPES = {
        "",                    // base key
        "active",
        "wait",
        "waiting-children",
        "paused",
        "id",
        "delayed",
        "prioritized",
        "stalled-check",
        "completed",
        "failed",
        "stalled",
        "repeat",
        "limiter",
        "meta",
        "events",
        "pc",        // priority counter key
        "marker",    // marker key
        "de"         // deduplication key
    };
}