import type { Job, SandboxedJob } from '../../dist/type-tests';

type Equal<A, B> =
  (<T>() => T extends A ? 1 : 2) extends <T>() => T extends B ? 1 : 2
    ? true
    : false;
function expectType<T extends true>() {}

declare const job: SandboxedJob;

expectType<Equal<ReturnType<typeof job.log>, Promise<void>>>();
expectType<Equal<typeof job.getDependencies, Job['getDependencies']>>();
job.getDependencies();
job.getDependencies({ processed: { cursor: 0, count: 10 } });
// @ts-expect-error Dependency cursors must be numbers.
job.getDependencies({ processed: { cursor: '0' } });
