import { MetricNames, TelemetryAttributes } from '../enums';
import { JobsAddedMetricAttributes, Meter } from '../interfaces';
import type { JobsOptions } from '../types/job-options';

/**
 * Records the `bullmq.jobs.added` metric for a job that has been stored.
 *
 * Metrics must never make a successful add fail, so errors (for example from
 * a user provided attributes function) are handed to `onError` instead of
 * being thrown.
 */
export function recordJobAddedMetric(
  meter: Meter | undefined,
  extraAttributes: JobsAddedMetricAttributes | undefined,
  queueName: string,
  job: { name: string; data: any; opts?: JobsOptions },
  onError: (error: Error) => void,
): void {
  if (!meter) {
    return;
  }

  try {
    meter
      .createCounter(MetricNames.JobsAdded, {
        description: 'Number of jobs added to the queue',
        unit: '1',
      })
      .add(1, {
        ...(typeof extraAttributes === 'function'
          ? extraAttributes(job)
          : extraAttributes),
        [TelemetryAttributes.QueueName]: queueName,
        [TelemetryAttributes.JobName]: job.name,
      });
  } catch (err) {
    try {
      onError(err as Error);
    } catch {
      // Error reporting must not make an already-stored job fail to add.
    }
  }
}
