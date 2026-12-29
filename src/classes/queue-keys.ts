export type KeysMap = { [index in string]: string };

/**
 * Names of the keys that a queue stores next to its job hashes. A job is stored
 * at `<prefix>:<queue>:<jobId>`, so a custom job id must never match one of them.
 */
const RESERVED_JOB_IDS = new Set([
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
]);

/**
 * Whether a custom job id would share its key with one of the queue's own keys.
 * The last check covers `metrics:<type>:data`, `de:<deduplicationId>` and
 * `dn:<deduplicationId>`, which three-part ids (allowed for old repeatable jobs)
 * could otherwise match.
 */
export function isReservedJobId(jobId: string): boolean {
  return RESERVED_JOB_IDS.has(jobId) || /^(metrics|de|dn):/.test(jobId);
}

export class QueueKeys {
  constructor(public readonly prefix = 'bull') {}

  getKeys(name: string): KeysMap {
    const keys: { [index: string]: string } = {};
    [
      '',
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
      'pc', // priority counter key
      'marker', // marker key
      'de', // deduplication key
    ].forEach(key => {
      keys[key] = this.toKey(name, key);
    });

    return keys;
  }

  toKey(name: string, type: string): string {
    return `${this.getQueueQualifiedName(name)}:${type}`;
  }

  getQueueQualifiedName(name: string): string {
    return `${this.prefix}:${name}`;
  }
}
