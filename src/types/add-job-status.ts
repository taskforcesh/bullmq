/**
 * Outcome of adding a job:
 * - `added`: a new job was stored.
 * - `deduplicated`: the job matched a live deduplication id, so no job was
 *   stored and the returned id belongs to the existing (deduplicating) job.
 * - `duplicated`: a job with the same custom `jobId` already existed, so no
 *   job was stored.
 */
export type AddJobStatus = 'added' | 'deduplicated' | 'duplicated';
