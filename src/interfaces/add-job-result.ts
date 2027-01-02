import { AddJobStatus } from '../types/add-job-status';

/**
 * Result of adding a single job to a queue backend.
 */
export interface AddJobResult {
  /**
   * Id of the job. For deduplicated jobs it is the id of the existing job.
   */
  id: string;
  status: AddJobStatus;
}
