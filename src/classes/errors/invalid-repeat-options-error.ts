/**
 * InvalidRepeatOptionsError
 *
 * Error to be thrown when invalid repeat options are provided
 * when upserting a job scheduler or adding a repeatable job.
 */
export class InvalidRepeatOptionsError extends Error {
  constructor(
    message: string,
    public readonly cause?: unknown,
  ) {
    super(message);
    this.name = 'InvalidRepeatOptionsError';
    Object.setPrototypeOf(this, new.target.prototype);
  }
}
