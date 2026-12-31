<?php

declare(strict_types=1);

namespace BullMQ;

/**
 * Handles queue key generation.
 */
class QueueKeys
{
    /**
     * Names of the keys that a queue stores next to its job hashes. A job is
     * stored at `<prefix>:<queue>:<jobId>`, so a custom job id must never match
     * one of them.
     */
    private const RESERVED_JOB_IDS = [
        'active',
        'wait',
        'waiting-children',
        'paused',
        'id',
        'delayed',
        'prioritized',
        'stalled-check',
        'completed',
        'failed',
        'stalled',
        'repeat',
        'limiter',
        'meta',
        'events',
        'pc',
        'marker',
        'priority',
    ];

    private string $prefix;

    public function __construct(string $prefix = 'bull')
    {
        $this->prefix = $prefix;
    }

    /**
     * Check that a custom job id does not share its key with one of the queue's
     * own keys. Ids starting with `repeat:` are only accepted in the form used by
     * job schedulers, `repeat:<schedulerId>:<timestamp in ms>`.
     *
     * @throws \InvalidArgumentException If the id is reserved
     */
    public static function validateJobId(?string $jobId): void
    {
        if ($jobId === null) {
            return;
        }

        if (
            in_array($jobId, self::RESERVED_JOB_IDS, true)
            || preg_match('/^(metrics|de|dn):/', $jobId) === 1
            || (str_starts_with($jobId, 'repeat:')
                && preg_match('/^repeat:[^:]*:[0-9]{13}\z/', $jobId) !== 1)
        ) {
            throw new \InvalidArgumentException("Custom Id cannot be a reserved name: {$jobId}");
        }
    }

    /**
     * Get the prefix used for keys.
     */
    public function getPrefix(): string
    {
        return $this->prefix;
    }

    /**
     * Get all keys for a queue.
     *
     * @param string $name Queue name
     * @return array<string, string> Array of key names to full key paths
     */
    public function getKeys(string $name): array
    {
        $names = [
            '',
            'active',
            'wait',
            'waiting-children',
            'paused',
            'completed',
            'failed',
            'delayed',
            'repeat',
            'stalled',
            'limiter',
            'prioritized',
            'id',
            'stalled-check',
            'meta',
            'pc',
            'events',
            'marker',
            'de',
        ];

        $keys = [];
        foreach ($names as $nameType) {
            $keys[$nameType] = $this->toKey($name, $nameType);
        }

        return $keys;
    }

    /**
     * Generate a key for a specific type.
     *
     * @param string $name Queue name
     * @param string $type Key type
     */
    public function toKey(string $name, string $type): string
    {
        return "{$this->getQueueQualifiedName($name)}:{$type}";
    }

    /**
     * Get the fully qualified queue name.
     *
     * @param string $name Queue name
     */
    public function getQueueQualifiedName(string $name): string
    {
        return "{$this->prefix}:{$name}";
    }
}
