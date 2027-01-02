import {
  describe,
  beforeEach,
  afterEach,
  beforeAll,
  afterAll,
  it,
  expect,
} from 'vitest';
import { AsyncLocalStorage } from 'node:async_hooks';
import { once } from 'node:events';

import {
  FlowProducer,
  JobScheduler,
  Queue,
  Worker,
  UnrecoverableError,
} from '../src/classes';
import { randomUUID } from '../src/utils';
import {
  Telemetry,
  ContextManager,
  Tracer,
  Span,
  SpanOptions,
  Attributes,
  AttributeValue,
  Exception,
  Time,
  Meter,
  Counter,
  Histogram,
  Gauge,
  MetricOptions,
} from '../src/interfaces';
import * as sinon from 'sinon';
import { SpanKind, TelemetryAttributes, MetricNames } from '../src/enums';
import { createTestConnection } from './utils/connection-factory';
import { cleanupQueue } from './utils/cleanup-queue';
import { getRedisClient } from './utils/get-redis-client';
import { IRedisClient } from '../src/interfaces';

describe('Telemetry', () => {
  type ExtendedException = Exception & {
    message: string;
  };

  const prefix = process.env.BULLMQ_TEST_PREFIX || 'bull';

  class MockCounter implements Counter {
    public values: { value: number; attributes?: Attributes }[] = [];

    add(value: number, attributes?: Attributes): void {
      this.values.push({ value, attributes });
    }
  }

  class MockHistogram implements Histogram {
    public values: { value: number; attributes?: Attributes }[] = [];

    record(value: number, attributes?: Attributes): void {
      this.values.push({ value, attributes });
    }
  }

  class MockGauge implements Gauge {
    public values: { value: number; attributes?: Attributes }[] = [];

    record(value: number, attributes?: Attributes): void {
      this.values.push({ value, attributes });
    }
  }

  class MockMeter implements Meter {
    public counters: Map<string, MockCounter> = new Map();
    public histograms: Map<string, MockHistogram> = new Map();
    public gauges: Map<string, MockGauge> = new Map();

    createCounter(name: string, options?: MetricOptions): Counter {
      let counter = this.counters.get(name);
      if (!counter) {
        counter = new MockCounter();
        this.counters.set(name, counter);
      }
      return counter;
    }

    createHistogram(name: string, options?: MetricOptions): Histogram {
      let histogram = this.histograms.get(name);
      if (!histogram) {
        histogram = new MockHistogram();
        this.histograms.set(name, histogram);
      }
      return histogram;
    }

    createGauge(name: string, options?: MetricOptions): Gauge {
      let gauge = this.gauges.get(name);
      if (!gauge) {
        gauge = new MockGauge();
        this.gauges.set(name, gauge);
      }
      return gauge;
    }
  }

  class MockTelemetry<Context = any> implements Telemetry<Context> {
    public tracer: Tracer<Context>;
    public contextManager: ContextManager<Context>;
    public meter?: Meter;

    constructor(name: string, enableMetrics = false) {
      this.tracer = new MockTracer();
      this.contextManager = new MockContextManager();
      if (enableMetrics) {
        this.meter = new MockMeter();
      }
    }
  }

  class MockTracer implements Tracer {
    startSpan(name: string, options?: SpanOptions): Span {
      return new MockSpan(name, options);
    }
  }

  class MockContextManager<Context = any> implements ContextManager<Context> {
    private activeContext: Context = {} as Context;

    with<A extends(...args: any[]) => any>(
      context: Context,
      fn: A,
    ): ReturnType<A> {
      this.activeContext = context;
      return fn();
    }

    active(): Context {
      return this.activeContext;
    }

    root(): Context {
      return {} as Context;
    }

    getMetadata(context: Context): string {
      if (!context) {
        return '';
      }
      const metadata: Record<string, string> = {};
      Object.keys(context as object).forEach(key => {
        if (key.startsWith('getMetadata_')) {
          const value = context[key];
          metadata[key] = value;
        }
      });
      return JSON.stringify(metadata);
    }

    fromMetadata(activeContext: Context, metadataString: string): Context {
      const newContext = { ...activeContext };
      if (metadataString) {
        const metadata = JSON.parse(metadataString);
        Object.keys(metadata).forEach(key => {
          newContext[key] = () => metadata[key];
        });
      }
      return newContext;
    }
  }

  class MockSpan implements Span {
    attributes: Attributes = {};
    name: string;
    options: SpanOptions | undefined;
    exception: ExtendedException | undefined;

    constructor(name: string, options?: SpanOptions) {
      this.name = name;
      this.options = options;
    }

    setSpanOnContext(ctx: any, omitContext?: boolean): any {
      ctx['getSpan'] = () => this;
      return { ...ctx, getMetadata_span: this['name'] };
    }

    addEvent(name: string, attributes?: Attributes): void {}

    setAttribute(key: string, value: any): void {
      this.attributes[key] = value;
    }

    setAttributes(attributes: Attributes): void {
      this.attributes = { ...this.attributes, ...attributes };
    }

    recordException(exception: ExtendedException, time?: Time): void {
      this.exception = exception;
    }

    end(): void {}
  }

  let telemetryClient: MockTelemetry;

  let queue: Queue;
  let queueName: string;

  let connection: IRedisClient;
  beforeAll(async () => {
    connection = createTestConnection();
  });

  beforeEach(async () => {
    queueName = `test-${randomUUID()}`;
    telemetryClient = new MockTelemetry('mockTracer');

    queue = new Queue(queueName, {
      connection,
      prefix,
      telemetry: telemetryClient,
    });
  });

  afterEach(async () => {
    await queue.close();
    await cleanupQueue(queueName);
  });

  afterAll(async () => {
    await connection.quit();
  });

  describe('Queue.add', () => {
    it('should correctly interact with telemetry when adding a job', async () => {
      await queue.add('testJob', { foo: 'bar' });

      const activeContext = telemetryClient.contextManager.active();

      const span = activeContext.getSpan?.() as MockSpan;
      expect(span).toBeInstanceOf(MockSpan);
      expect(span.name).toBe(`add ${queueName}.testJob`);
      expect(span.options?.kind).toBe(SpanKind.PRODUCER);
      expect(span.attributes[TelemetryAttributes.QueueName]).toBe(queueName);
    });

    it('should correctly handle errors and record them in telemetry', async () => {
      const opts = {
        jobId: '0',
      };

      const recordExceptionSpy = sinon.spy(
        MockSpan.prototype,
        'recordException',
      );

      try {
        await queue.add('testJob', { someData: 'testData' }, opts);
      } catch (e) {
        expect(recordExceptionSpy.calledOnce).toBe(true);
        const recordedError = recordExceptionSpy.firstCall.args[0];
        expect(recordedError.message).toBe(
          "JobId cannot be '0' or start with '0:'",
        );
      } finally {
        recordExceptionSpy.restore();
      }
    });
  });

  describe('Queue.addBulk', () => {
    it('should correctly interact with telemetry when adding multiple jobs', async () => {
      const jobs = [
        { name: 'job1', data: { foo: 'bar' } },
        { name: 'job2', data: { baz: 'qux' } },
      ];

      await queue.addBulk(jobs);

      const activeContext = telemetryClient.contextManager.active();
      const span = activeContext.getSpan?.() as MockSpan;
      expect(span).toBeInstanceOf(MockSpan);
      expect(span.name).toBe(`addBulk ${queueName}`);
      expect(span.options?.kind).toBe(SpanKind.PRODUCER);
      expect(span.attributes[TelemetryAttributes.BulkNames]).toEqual(
        jobs.map(job => job.name),
      );
      expect(span.attributes[TelemetryAttributes.BulkCount]).toBe(jobs.length);
    });

    it('should correctly handle errors and record them in telemetry for addBulk', async () => {
      const recordExceptionSpy = sinon.spy(
        MockSpan.prototype,
        'recordException',
      );

      try {
        await queue.addBulk([
          { name: 'testJob1', data: { someData: 'testData1' } },
          {
            name: 'testJob2',
            data: { someData: 'testData2' },
            opts: { jobId: '0' },
          },
        ]);
      } catch (e) {
        expect(recordExceptionSpy.calledOnce).toBe(true);
        const recordedError = recordExceptionSpy.firstCall.args[0];
        expect(recordedError.message).toBe('Custom Id cannot be integers');
      } finally {
        recordExceptionSpy.restore();
      }
    });
  });

  describe('Queue.clean', () => {
    it('should report the count of cleaned jobs to telemetry without the id array', async () => {
      await queue.addBulk([
        { name: 'job1', data: { foo: 'bar' } },
        { name: 'job2', data: { baz: 'qux' } },
      ]);

      const cleaned = await queue.clean(0, 0, 'wait');
      expect(cleaned).toHaveLength(2);

      const activeContext = telemetryClient.contextManager.active();
      const span = activeContext.getSpan?.() as MockSpan;
      expect(span).toBeInstanceOf(MockSpan);
      expect(span.name).toBe(`clean ${queueName}`);
      expect(span.attributes[TelemetryAttributes.QueueCleanCount]).toBe(2);
      expect(span.attributes[TelemetryAttributes.JobIds]).toBeUndefined();
    });
  });

  describe('Queue.upsertJobScheduler', async () => {
    it('should correctly interact with telemetry when adding a job scheduler', async () => {
      const jobSchedulerId = 'testJobScheduler';
      const data = { foo: 'bar' };

      await queue.upsertJobScheduler(
        jobSchedulerId,
        { every: 1000, endDate: Date.now() + 1000 },
        { name: 'repeatable-job', data },
      );

      const activeContext = telemetryClient.contextManager.active();
      const span = activeContext.getSpan?.() as MockSpan;
      expect(span).toBeInstanceOf(MockSpan);
      expect(span.name).toBe(`add ${queueName}.repeatable-job`);
      expect(span.options?.kind).toBe(SpanKind.PRODUCER);
      expect(span.attributes[TelemetryAttributes.JobSchedulerId]).toBe(
        jobSchedulerId,
      );
      expect(span.attributes[TelemetryAttributes.JobId]).toBeTypeOf('string');
      expect(span.attributes[TelemetryAttributes.JobId]).toContain(
        `repeat:${jobSchedulerId}:`,
      );
    });

    it('should correctly handle errors and record them in telemetry for upsertJobScheduler', async () => {
      const originalCreateNextJob = JobScheduler.prototype.createNextJob;
      const recordExceptionSpy = sinon.spy(
        MockSpan.prototype,
        'recordException',
      );

      const errMessage = 'Error creating job';

      // Force an exception on the job schedulers private method createNextJob
      (<any>JobScheduler).prototype.createNextJob = () => {
        throw new Error(errMessage);
      };

      try {
        await queue.upsertJobScheduler(
          'testJobScheduler',
          { every: 1000 },
          { data: { foo: 'bar' } },
        );
      } catch (e) {
        expect(recordExceptionSpy.calledOnce).toBe(true);
        const recordedError = recordExceptionSpy.firstCall.args[0];
        expect(recordedError.message).toBe(errMessage);
      } finally {
        JobScheduler.prototype.createNextJob = originalCreateNextJob;
        recordExceptionSpy.restore();
      }
    });
  });

  describe('Worker stalled checker telemetry context', () => {
    // `MockContextManager` above never restores the previous context in `with()`,
    // so it cannot model the AsyncLocalStorage behavior behind this regression.
    // These classes use AsyncLocalStorage and thread a `traceId` through
    // contexts the way a real tracer would: a span reuses the `traceId`
    // already present on its parent context, or mints a new one if there is
    // none. `root()` returns a context with no traceId, so the next span
    // created under it starts a brand new trace.
    //
    // Crucially, the traceId must be captured once, at span-creation time,
    // from whatever context was active then (mirroring how a real OTel
    // tracer implicitly reads the ambient AsyncLocalStorage context). If
    // `setSpanOnContext` were instead left to compute the traceId lazily from
    // whatever context it is later called with, every span would silently
    // adopt its *own* context's traceId, and the regression this test guards
    // against (recurring spans inheriting a stale parent) could never fail.
    class RootCapableSpan implements Span {
      attributes: Attributes = {};
      readonly traceId: string;

      constructor(
        public name: string,
        parentTraceId: string | undefined,
      ) {
        this.traceId = parentTraceId ?? randomUUID();
      }

      setSpanOnContext(ctx: any): any {
        return { ...ctx, traceId: this.traceId, getSpan: () => this };
      }

      addEvent(): void {}

      setAttribute(key: string, value: AttributeValue): void {
        this.attributes[key] = value;
      }

      setAttributes(attributes: Attributes): void {
        this.attributes = { ...this.attributes, ...attributes };
      }

      recordException(): void {}

      end(): void {}
    }

    class RootCapableTracer implements Tracer {
      constructor(private contextManager: RootCapableContextManager) {}

      startSpan(name: string, options?: SpanOptions, context?: any): Span {
        // A real OTel tracer reads the ambient (AsyncLocalStorage) context
        // when no explicit context is passed, which is exactly the mechanism
        // that causes the leak this test targets. Mirror that here instead
        // of trusting an explicit `context` argument, since `trace()` in
        // utils/index.ts only ever passes one when propagating an inbound
        // job's metadata.
        const parentContext = context ?? this.contextManager.active();
        return new RootCapableSpan(name, parentContext?.traceId);
      }
    }

    class RootCapableContextManager implements ContextManager {
      // Backed by a real `AsyncLocalStorage`, matching how OTel's own context
      // manager behaves: `with()`/`run()` restores the previously active
      // store once the callback returns, but any async continuation
      // (promise, timer, etc.) *created inside* the callback keeps observing
      // the store that was active at its creation time, even after `with()`
      // has returned. This is the actual mechanism that can leak a span into
      // a long-lived background loop if the loop is not explicitly detached
      // with `root()` - and, unlike a naive mock that never restores the
      // outer context, it does NOT cause unrelated *foreground* calls (e.g.
      // two sibling `pause()`/`resume()` invocations) to contaminate each
      // other once each of their `with()` calls returns.
      private storage = new AsyncLocalStorage<any>();

      with<A extends(...args: any[]) => any>(
        context: any,
        fn: A,
      ): ReturnType<A> {
        return this.storage.run(context, fn);
      }

      active(): any {
        return this.storage.getStore() ?? {};
      }

      root(): any {
        return {};
      }

      getMetadata(): string {
        return '';
      }

      fromMetadata(activeContext: any): any {
        return activeContext;
      }
    }

    class RootCapableTelemetry implements Telemetry {
      contextManager: ContextManager = new RootCapableContextManager();
      tracer: Tracer = new RootCapableTracer(
        this.contextManager as RootCapableContextManager,
      );
    }

    describe('Worker.pause/resume with recurring stalled checker', () => {
      it('does not let recurring moveStalledJobsToWait spans inherit the resume span', async () => {
        const rootTelemetry = new RootCapableTelemetry();
        const contextManager =
          rootTelemetry.contextManager as RootCapableContextManager;

        const worker = new Worker(queueName, async () => 'done', {
          connection,
          prefix,
          telemetry: rootTelemetry,
          stalledInterval: 50,
          skipLockRenewal: true,
        });

        const withSpy = sinon.spy(contextManager, 'with');

        try {
          await worker.waitUntilReady();

          // Mirrors pause(doNotWaitActive=true): stops the stalled checker
          // without waiting for active jobs to finish.
          await worker.pause(true);

          // Discard any spans recorded before this point (e.g. the automatic
          // stalled checker started by `run()` before `pause()`), so that
          // every `moveStalledJobsToWait` span asserted below is one produced
          // by the checker (re)started from `resume()` - the path this test
          // targets. Without this reset, pre-pause spans could satisfy the
          // count/uniqueness assertions even if the resumed checker fails to
          // detach correctly.
          withSpy.resetHistory();

          // Run resume() under an ambient parent context with a concrete
          // (non-root) traceId, mimicking a caller who invokes resume() from
          // inside an active trace (e.g. an HTTP request handler span). If
          // withDetachedContext() were removed/regressed, the checker's
          // recurring spans would inherit this ambientTraceId - the same way
          // they would inherit the resume span's traceId - instead of each
          // starting a fresh trace. Asserting only against the resume span's
          // traceId is not enough: with an empty ambient context (the
          // previous behavior of this test), the resume span itself gets a
          // fresh random traceId, so the checker spans would differ from it
          // "by accident" even without detachment. Anchoring everything to a
          // known ambientTraceId closes that gap.
          const ambientTraceId = randomUUID();

          // The worker is still "running" (only paused), so resume() takes the
          // restart-the-stalled-checker branch instead of calling run() again.
          await contextManager.with({ traceId: ambientTraceId }, () =>
            worker.resume(),
          );

          // Let the checker run through a few ticks.
          await new Promise(resolve => setTimeout(resolve, 220));

          const spans = withSpy
            .getCalls()
            .map(call => call.args[0]?.getSpan?.())
            .filter(Boolean) as RootCapableSpan[];

          const resumeSpan = spans.find(
            span => span.name === `resume ${queueName}`,
          );
          const stalledCheckSpans = spans.filter(
            span => span.name === `moveStalledJobsToWait ${queueName}`,
          );

          expect(resumeSpan).toBeDefined();
          // Confirms resume() actually ran under the non-root ambient context,
          // otherwise the assertions below would be vacuous.
          expect(resumeSpan!.traceId).toBe(ambientTraceId);
          expect(stalledCheckSpans.length).toBeGreaterThanOrEqual(2);

          for (const span of stalledCheckSpans) {
            expect(span.traceId).not.toBe(resumeSpan!.traceId);
            expect(span.traceId).not.toBe(ambientTraceId);
          }
          expect(
            new Set(stalledCheckSpans.map(span => span.traceId)).size,
          ).toBe(stalledCheckSpans.length);
        } finally {
          await worker.close();
        }
      });

      describe('when moveStalledJobsToWait scans across a restart', () => {
        it('never overlaps, and keeps ticking from the latest generation', async () => {
          const worker = new Worker(queueName, async () => 'done', {
            connection,
            prefix,
            stalledInterval: 50,
            skipLockRenewal: true,
          });

          let inFlight = 0;
          let maxInFlight = 0;
          let callCount = 0;
          let releaseFirstCall: () => void;
          const firstCallBlocked = new Promise<void>(resolve => {
            releaseFirstCall = resolve;
          });

          // Capture the real implementation before stubbing it out, so the stub
          // can still perform an actual (blockable) scan instead of a no-op.
          const originalMoveStalledJobsToWait = (
            worker as any
          ).moveStalledJobsToWait.bind(worker);

          const moveStalledStub = sinon
            .stub(worker as any, 'moveStalledJobsToWait')
            .callsFake(async (...args: any[]) => {
              callCount += 1;
              inFlight += 1;
              maxInFlight = Math.max(maxInFlight, inFlight);
              try {
                if (callCount === 1) {
                  // Block the very first scan so a restart can be triggered
                  // while it is still in-flight, exercising the branch of
                  // startStalledCheckTimer() that must chain the new loop
                  // behind the still-running old one instead of racing it.
                  await firstCallBlocked;
                }
                return await originalMoveStalledJobsToWait(...args);
              } finally {
                inFlight -= 1;
              }
            });

          try {
            await worker.waitUntilReady();

            // Wait until the automatic checker has entered its first (blocked)
            // scan.
            await new Promise(resolve => setTimeout(resolve, 20));
            expect(callCount).toBe(1);
            expect(inFlight).toBe(1);

            // Trigger a restart while the previous scan is still blocked. This
            // bumps stalledCheckerGeneration and, if concurrent calls to
            // startStalledCheckTimer() lost track of the surviving loop, could
            // let the new loop start scanning before the old one has finished.
            const restart = (worker as any).startStalledCheckTimer();

            // Give the restart a chance to run its synchronous
            // generation-claiming logic and async trace() call.
            await new Promise(resolve => setTimeout(resolve, 20));

            // The old scan is still blocked, so no new scan should have started
            // yet, and there must never be more than one in-flight scan.
            expect(callCount).toBe(1);
            expect(maxInFlight).toBe(1);

            // Unblock the first scan and let the restart settle.
            releaseFirstCall!();
            await restart;

            // Let the new (latest-generation) loop tick a few more times.
            await new Promise(resolve => setTimeout(resolve, 250));

            expect(callCount).toBeGreaterThanOrEqual(3);
            expect(maxInFlight).toBe(1);
          } finally {
            moveStalledStub.restore();
            await worker.close();
          }
        });
      });
    });
  });

  describe('Worker.getNextJob', () => {
    it('should trace each fetched job with its propagation metadata', async () => {
      const worker = new Worker(queueName, null, {
        autorun: false,
        connection,
        telemetry: telemetryClient,
        prefix,
        lockDuration: 1000,
        stalledInterval: 100,
        maxStalledCount: 0,
      });

      const token = 'some-token';
      const firstMetadata = JSON.stringify({
        getMetadata_trace: 'stalled-parent',
      });
      const secondMetadata = JSON.stringify({
        getMetadata_trace: 'runnable-parent',
      });

      const traceSpy = sinon.spy(worker, 'trace');

      await queue.add(
        'stalled-job',
        { foo: 'bar' },
        { telemetry: { metadata: firstMetadata } },
      );

      const firstJob = await worker.getNextJob(token);
      expect(firstJob).toBeDefined();
      traceSpy.resetHistory();

      const client = await getRedisClient(worker);
      await client.del(`${prefix}:${queueName}:${firstJob!.id}:lock`);

      await (worker as any).moveStalledJobsToWait();
      await client.del(`${prefix}:${queueName}:stalled-check`);
      await (worker as any).moveStalledJobsToWait();

      const secondAdded = await queue.add(
        'runnable-job',
        { foo: 'baz' },
        { telemetry: { metadata: secondMetadata } },
      );

      const deferredJob = await worker.getNextJob(token, { block: false });
      expect(deferredJob?.id).toBe(firstJob.id);
      expect(deferredJob?.deferredFailure).toBe(
        'job stalled more than allowable limit',
      );
      await deferredJob!.moveToFailed(
        new UnrecoverableError(deferredJob!.deferredFailure),
        token,
      );

      const nextJob = await worker.getNextJob(token, { block: false });

      expect(nextJob?.id).toBe(secondAdded.id);
      const getNextJobCalls = traceSpy
        .getCalls()
        .filter(call => call.args[1] === 'getNextJob');
      expect(getNextJobCalls.length).toBe(2);
      expect(getNextJobCalls[0].args[4]).toBe(
        firstJob?.opts?.telemetry?.metadata,
      );
      expect(getNextJobCalls[1].args[4]).toBe(
        nextJob?.opts?.telemetry?.metadata,
      );

      await worker.close();
    });
  });

  describe('Worker.processJob', async () => {
    it('should correctly interact with telemetry when processing a job', async () => {
      const job = await queue.add('testJob', { foo: 'bar' });

      const worker = new Worker(queueName, async () => 'some result', {
        connection,
        telemetry: telemetryClient,
        name: 'testWorker',
        prefix,
      });

      await worker.waitUntilReady();
      const moveToCompletedStub = sinon.stub(job, 'moveToCompleted').resolves();

      const startSpanSpy = sinon.spy(telemetryClient.tracer, 'startSpan');

      const token = 'some-token';

      await worker.processJob(job, token, () => false, new Set());

      const span = startSpanSpy.returnValues[0] as MockSpan;

      expect(span).toBeInstanceOf(MockSpan);
      expect(span.name).toBe(`process ${queueName}`);
      expect(span.options?.kind).toBe(SpanKind.CONSUMER);
      expect(span.attributes[TelemetryAttributes.WorkerId]).toBe(worker.id);
      expect(span.attributes[TelemetryAttributes.WorkerName]).toBe(
        'testWorker',
      );
      expect(span.attributes[TelemetryAttributes.JobId]).toBe(job.id);

      moveToCompletedStub.restore();
      await worker.close();
    });

    it('should propagate context correctly between queue and worker using telemetry', async () => {
      const job = await queue.add('testJob', { foo: 'bar' });

      const worker = new Worker(queueName, async () => 'some result', {
        connection,
        telemetry: telemetryClient,
        prefix,
      });
      await worker.waitUntilReady();

      const moveToCompletedStub = sinon.stub(job, 'moveToCompleted').resolves();

      await worker.processJob(job, 'some-token', () => false, new Set());

      const workerActiveContext = telemetryClient.contextManager.active();
      const queueActiveContext = telemetryClient.contextManager.active();
      expect(workerActiveContext).toBe(queueActiveContext);

      moveToCompletedStub.restore();
      await worker.close();
    });

    it('should set timestamp attributes when job processing completes', async () => {
      const job = await queue.add('testJob', { foo: 'bar' });

      const worker = new Worker(queueName, async () => 'some result', {
        connection,
        telemetry: telemetryClient,
        name: 'testWorker',
        prefix,
      });

      await worker.waitUntilReady();
      const moveToCompletedStub = sinon.stub(job, 'moveToCompleted').resolves();

      const startSpanSpy = sinon.spy(telemetryClient.tracer, 'startSpan');

      job.processedOn = Date.now();
      await worker.processJob(job, 'some-token', () => false);

      const span = startSpanSpy.returnValues[0] as MockSpan;

      // Verify timestamp attributes are set in the finally block
      expect(
        span.attributes[TelemetryAttributes.JobAttemptFinishedTimestamp],
      ).toBeDefined();
      expect(
        span.attributes[TelemetryAttributes.JobProcessedTimestamp],
      ).toBeDefined();

      // JobAttemptFinishedTimestamp should be a recent timestamp
      const jobAttemptFinishedTimestamp =
        span.attributes[TelemetryAttributes.JobAttemptFinishedTimestamp];
      expect(typeof jobAttemptFinishedTimestamp).toBe('number');
      expect(jobAttemptFinishedTimestamp).toBeGreaterThan(Date.now() - 10000);

      startSpanSpy.restore();
      moveToCompletedStub.restore();
      await worker.close();
    });

    it('should set job attempts attribute on successful completion', async () => {
      const job = await queue.add('testJob', { foo: 'bar' });

      const worker = new Worker(queueName, async () => 'completed result', {
        connection,
        telemetry: telemetryClient,
        name: 'testWorker',
        prefix,
      });

      await worker.waitUntilReady();
      const moveToCompletedStub = sinon.stub(job, 'moveToCompleted').resolves();

      const startSpanSpy = sinon.spy(telemetryClient.tracer, 'startSpan');

      await worker.processJob(job, 'some-token', () => false);

      const span = startSpanSpy.returnValues[0] as MockSpan;

      // handleCompleted should set JobAttemptsMade
      expect(
        span.attributes[TelemetryAttributes.JobAttemptsMade],
      ).toBeDefined();

      startSpanSpy.restore();
      moveToCompletedStub.restore();
      await worker.close();
    });

    it('shares the processor rejection with backoff and the recording span', async () => {
      const backoffStrategy = sinon.spy(
        (attempts: number, type: string, err: Error) =>
          err.message === 'null' ? 0 : -1,
      );
      const worker = new Worker(
        queueName,
        async job => {
          if (job.attemptsMade === 0) {
            throw null;
          }
        },
        {
          connection,
          prefix,
          telemetry: telemetryClient,
          settings: { backoffStrategy },
        },
      );
      const failed = sinon.spy();
      worker.on('failed', failed);
      const record = sinon.spy(MockSpan.prototype, 'recordException');

      try {
        const completed = once(worker, 'completed');
        const job = await queue.add(
          'testJob',
          {},
          { attempts: 2, backoff: { type: 'custom' } },
        );
        await completed;

        expect((await queue.getJob(job.id)).attemptsMade).toBe(2);
        expect(failed.calledOnce).toBe(true);
        const err = failed.firstCall.args[1];
        expect(err).toBeInstanceOf(Error);
        expect(backoffStrategy.calledOnce).toBe(true);
        expect(backoffStrategy.firstCall.args[2]).toBe(err);
        expect(record.calledOnce).toBe(true);
        expect(record.firstCall.args[0]).toBe(err);
      } finally {
        record.restore();
        await worker.close();
      }
    });

    it('should record the original job exception before the failure event', async () => {
      const error = new TypeError('Test processing error');
      const job = await queue.add('testJob', { foo: 'bar' });

      const worker = new Worker<any, any, string>(
        queueName,
        async () => {
          throw error;
        },
        {
          connection,
          telemetry: telemetryClient,
          name: 'testWorker',
          prefix,
          autorun: false,
        },
      );

      const sandbox = sinon.createSandbox();
      try {
        await worker.waitUntilReady();
        sandbox.stub(job, 'moveToFailed').resolves();
        const startSpanSpy = sandbox.spy(telemetryClient.tracer, 'startSpan');
        const addEventSpy = sandbox.spy(MockSpan.prototype, 'addEvent');
        const recordExceptionSpy = sandbox.spy(
          MockSpan.prototype,
          'recordException',
        );

        await worker.processJob(job, 'some-token', () => false);

        const span = startSpanSpy.returnValues[0] as MockSpan;
        expect(recordExceptionSpy.calledOnceWithExactly(error)).toBe(true);
        expect(recordExceptionSpy.firstCall.thisValue).toBe(span);
        expect(span.exception).toBe(error);

        const failedEventCall = addEventSpy
          .getCalls()
          .find(call => call.args[0] === 'job failed');
        expect(failedEventCall).toBeDefined();
        expect(failedEventCall?.thisValue).toBe(span);
        expect(
          recordExceptionSpy.firstCall.calledBefore(failedEventCall!),
        ).toBe(true);
        expect(
          failedEventCall?.args[1]?.[TelemetryAttributes.JobFailedReason],
        ).toBe(error.message);
        expect(
          span.attributes[TelemetryAttributes.JobAttemptsMade],
        ).toBeDefined();
      } finally {
        sandbox.restore();
        await worker.close();
      }
    });
  });

  describe('Flows', () => {
    it('should correctly interact with telemetry when adding a flow', async () => {
      const flowProducer = new FlowProducer({
        connection,
        telemetry: telemetryClient,
        prefix,
      });

      const traceSpy = sinon.spy(telemetryClient.tracer, 'startSpan');
      const testFlow = {
        name: 'parentJob',
        queueName,
        prefix,
        data: { foo: 'bar' },
        children: [
          {
            name: 'childJob',
            queueName,
            prefix,
            data: { baz: 'qux' },
          },
        ],
      };

      const jobNode = await flowProducer.add(testFlow);
      const parentJob = jobNode.job;

      const span = traceSpy.returnValues[0] as MockSpan;

      expect(span).toBeInstanceOf(MockSpan);
      expect(span.name).toBe(`addFlow ${queueName}`);
      expect(span.options?.kind).toBe(SpanKind.PRODUCER);
      expect(span.attributes[TelemetryAttributes.FlowName]).toBe(testFlow.name);

      traceSpy.restore();
      await flowProducer.close();
    });

    it('should correctly handle errors and record them in telemetry for flows', async () => {
      const flowProducer = new FlowProducer({
        connection,
        telemetry: telemetryClient,
        prefix,
      });

      const traceSpy = sinon.spy(telemetryClient.tracer, 'startSpan');
      const recordExceptionSpy = sinon.spy(
        MockSpan.prototype,
        'recordException',
      );

      try {
        await flowProducer.add({
          name: 'errorJob',
          queueName,
          data: { foo: 'bar' },
          opts: { parent: { id: 'invalidParentId', queue: 'invalidQueue' } },
        });
      } catch (e) {
        expect(recordExceptionSpy.calledOnce).toBe(true);
        const recordedError = recordExceptionSpy.firstCall.args[0];
        // FlowProducer.toFlowError translates the Lua ParentJobNotExist numeric
        // code into the friendly "Missing key for parent job ..." message on
        // Redis. Dragonfly enforces script key declarations strictly and
        // rejects access to the cross-queue parent first with an
        // undeclared-key ERR before the code path is reached.
        expect(recordedError.message).toMatch(
          /(?:Missing key for parent job .*|undeclared key, key: ).*invalidQueue:invalidParentId/,
        );
      } finally {
        traceSpy.restore();
        recordExceptionSpy.restore();
        await flowProducer.close();
      }
    });

    it('should propagate context to flow jobs added without opts', async () => {
      const flowProducer = new FlowProducer({
        connection,
        telemetry: telemetryClient,
        prefix,
      });

      const { job, children } = await flowProducer.add({
        name: 'parentJob',
        queueName,
        data: { foo: 'bar' },
        children: [{ name: 'childJob', queueName, data: { baz: 'qux' } }],
      });

      for (const { id } of [job, children![0].job]) {
        const storedJob = await queue.getJob(id!);
        expect(storedJob!.opts.telemetry?.metadata).toContain(
          `addNode ${queueName}`,
        );
      }

      await flowProducer.close();
    });
  });

  describe('Flows - addBulk', () => {
    it('should correctly interact with telemetry when adding multiple flows', async () => {
      const flowProducer = new FlowProducer({
        connection,
        telemetry: telemetryClient,
        prefix,
      });

      const traceSpy = sinon.spy(telemetryClient.tracer, 'startSpan');
      const testFlows = [
        {
          name: 'parentJob1',
          queueName,
          data: { foo: 'bar1' },
          children: [
            {
              name: 'childJob1',
              queueName,
              data: { baz: 'qux1' },
            },
          ],
        },
        {
          name: 'parentJob2',
          queueName,
          data: { foo: 'bar2' },
          children: [
            {
              name: 'childJob2',
              queueName,
              data: { baz: 'qux2' },
            },
          ],
        },
      ];

      const jobNodes = await flowProducer.addBulk(testFlows);

      const span = traceSpy.returnValues[0] as MockSpan;

      expect(span).toBeInstanceOf(MockSpan);
      expect(span.name).toBe('addBulkFlows');
      expect(span.options?.kind).toBe(SpanKind.PRODUCER);
      expect(span.attributes[TelemetryAttributes.BulkNames]).toBe(
        testFlows.map(flow => flow.name).join(','),
      );
      expect(span.attributes[TelemetryAttributes.BulkCount]).toBe(
        testFlows.length,
      );

      traceSpy.restore();
      await flowProducer.close();
    });

    it('should correctly handle errors and record them in telemetry for addBulk', async () => {
      const flowProducer = new FlowProducer({
        connection,
        telemetry: telemetryClient,
        prefix,
      });

      const traceSpy = sinon.spy(telemetryClient.tracer, 'startSpan');
      const recordExceptionSpy = sinon.spy(
        MockSpan.prototype,
        'recordException',
      );

      const invalidFlows = [
        {
          name: 'errorJob1',
          queueName,
          data: { foo: 'bar1' },
          opts: { parent: { id: 'invalidParentId', queue: 'invalidQueue' } },
        },
        {
          name: 'errorJob2',
          queueName,
          data: { foo: 'bar2' },
          opts: { parent: { id: 'invalidParentId', queue: 'invalidQueue' } },
        },
      ];

      try {
        await flowProducer.addBulk(invalidFlows);
      } catch (e) {
        expect(recordExceptionSpy.calledOnce).toBe(true);
        const recordedError = recordExceptionSpy.firstCall.args[0];
        expect(recordedError.message).toMatch(
          /(?:Missing key for parent job .*|undeclared key, key: ).*invalidQueue:invalidParentId/,
        );
      } finally {
        traceSpy.restore();
        recordExceptionSpy.restore();
        await flowProducer.close();
      }
    });
  });

  describe('Omit Propagation', () => {
    let fromMetadataSpy;

    beforeEach(() => {
      fromMetadataSpy = sinon.spy(
        telemetryClient.contextManager,
        'fromMetadata',
      );
    });

    afterEach(() => fromMetadataSpy.restore());

    it('should omit propagation on queue add', async () => {
      let worker;
      const processing = new Promise<void>(resolve => {
        worker = new Worker(queueName, async () => resolve(), {
          connection,
          telemetry: telemetryClient,
          prefix,
        });
      });

      const job = await queue.add(
        'testJob',
        { foo: 'bar' },
        { telemetry: { omitContext: true } },
      );

      await processing;

      expect(fromMetadataSpy.callCount).toBe(0);
      await worker.close();
    });

    it('should omit propagation on queue addBulk', async () => {
      let worker;
      const processing = new Promise<void>(resolve => {
        worker = new Worker(queueName, async () => resolve(), {
          connection,
          telemetry: telemetryClient,
          prefix,
        });
      });

      const jobs = [
        {
          name: 'job1',
          data: { foo: 'bar' },
          opts: { telemetry: { omitContext: true } },
        },
      ];
      const addedJos = await queue.addBulk(jobs);
      expect(addedJos).toHaveLength(1);

      await processing;

      expect(fromMetadataSpy.callCount).toBe(0);
      await worker.close();
    });

    it('should omit propagation on job scheduler', async () => {
      let worker;
      const processing = new Promise<void>(resolve => {
        worker = new Worker(queueName, async () => resolve(), {
          connection,
          telemetry: telemetryClient,
          prefix,
        });
      });

      const jobSchedulerId = 'testJobScheduler';
      const data = { foo: 'bar' };

      const job = await queue.upsertJobScheduler(
        jobSchedulerId,
        { every: 1000, endDate: Date.now() + 1000, limit: 1 },
        {
          name: 'repeatable-job',
          data,
          opts: { telemetry: { omitContext: true } },
        },
      );

      await processing;

      expect(fromMetadataSpy.callCount).toBe(0);
      await worker.close();
    });

    it('should omit propagation on flow producer', async () => {
      let worker;
      const processing = new Promise<void>(resolve => {
        worker = new Worker(queueName, async () => resolve(), {
          connection,
          telemetry: telemetryClient,
          prefix,
        });
      });

      const flowProducer = new FlowProducer({
        connection,
        telemetry: telemetryClient,
        prefix,
      });

      const testFlow = {
        name: 'parentJob',
        queueName,
        data: { foo: 'bar' },
        children: [
          {
            name: 'childJob',
            queueName,
            data: { baz: 'qux' },
            opts: { telemetry: { omitContext: true } },
          },
        ],
        opts: { telemetry: { omitContext: true } },
      };

      const jobNode = await flowProducer.add(testFlow);
      const jobs = jobNode.children
        ? [jobNode.job, ...jobNode.children.map(c => c.job)]
        : [jobNode.job];

      await processing;

      expect(fromMetadataSpy.callCount).toBe(0);
      await flowProducer.close();
      await worker.close();
    });
  });

  describe('Metrics', () => {
    let metricsTelemetryClient: MockTelemetry;
    let metricsQueue: Queue;

    beforeEach(async () => {
      metricsTelemetryClient = new MockTelemetry('mockTracer', true);
      metricsQueue = new Queue(queueName, {
        connection,
        prefix,
        telemetry: metricsTelemetryClient,
      });
    });

    afterEach(async () => {
      await metricsQueue.close();
    });

    describe('jobs added', () => {
      it('records one measurement per add with queue and job name', async () => {
        await metricsQueue.add('testJob', { foo: 'bar' });
        await metricsQueue.add('otherJob', { foo: 'bar' });

        const meter = metricsTelemetryClient.meter as MockMeter;
        const counter = meter.counters.get(MetricNames.JobsAdded)!;
        expect(counter.values).toEqual([
          {
            value: 1,
            attributes: {
              [TelemetryAttributes.QueueName]: queueName,
              [TelemetryAttributes.JobName]: 'testJob',
            },
          },
          {
            value: 1,
            attributes: {
              [TelemetryAttributes.QueueName]: queueName,
              [TelemetryAttributes.JobName]: 'otherJob',
            },
          },
        ]);
      });

      it('records one measurement for each job in addBulk', async () => {
        await metricsQueue.addBulk([
          { name: 'a', data: {} },
          { name: 'b', data: {} },
          { name: 'a', data: {} },
        ]);

        const meter = metricsTelemetryClient.meter as MockMeter;
        const counter = meter.counters.get(MetricNames.JobsAdded)!;
        expect(counter.values.map(v => v.value)).toEqual([1, 1, 1]);
        expect(
          counter.values.map(v => v.attributes?.[TelemetryAttributes.JobName]),
        ).toEqual(['a', 'b', 'a']);
      });

      it('merges static extra attributes without overriding reserved ones', async () => {
        const queue = new Queue(queueName, {
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
          jobsAddedMetricAttributes: {
            'app.tenant': 'acme',
            [TelemetryAttributes.JobName]: 'overridden',
          },
        });

        await queue.add('testJob', {});
        await queue.close();

        const meter = metricsTelemetryClient.meter as MockMeter;
        const counter = meter.counters.get(MetricNames.JobsAdded)!;
        expect(counter.values[0].attributes).toEqual({
          'app.tenant': 'acme',
          [TelemetryAttributes.QueueName]: queueName,
          [TelemetryAttributes.JobName]: 'testJob',
        });
      });

      it('evaluates a function of extra attributes for each job', async () => {
        const queue = new Queue(queueName, {
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
          jobsAddedMetricAttributes: ({ opts }) => ({
            'app.priority': opts?.priority ?? 0,
          }),
        });

        await queue.add('testJob', {}, { priority: 3 });
        await queue.addBulk([{ name: 'bulkJob', data: {} }]);
        await queue.close();

        const meter = metricsTelemetryClient.meter as MockMeter;
        const counter = meter.counters.get(MetricNames.JobsAdded)!;
        expect(counter.values[0].attributes).toMatchObject({
          'app.priority': 3,
        });
        expect(counter.values[1].attributes).toMatchObject({
          'app.priority': 0,
        });
      });

      it('does not record when the job could not be added', async () => {
        await expect(
          metricsQueue.add('testJob', {}, { jobId: '1' }),
        ).rejects.toThrow();
        await expect(
          metricsQueue.addBulk([
            { name: 'a', data: {} },
            { name: 'b', data: {}, opts: { jobId: '1' } },
          ]),
        ).rejects.toThrow();

        const meter = metricsTelemetryClient.meter as MockMeter;
        expect(meter.counters.get(MetricNames.JobsAdded)).toBeUndefined();
      });

      it('does not record deduplicated or duplicated jobs', async () => {
        const deduplication = { id: 'dedup' };
        await metricsQueue.add('first', {}, { deduplication });
        await metricsQueue.add('deduplicated', {}, { deduplication });
        await metricsQueue.add('custom', {}, { jobId: 'custom' });
        await metricsQueue.add('duplicated', {}, { jobId: 'custom' });
        await metricsQueue.addBulk([
          { name: 'bulkDeduplicated', data: {}, opts: { deduplication } },
          { name: 'bulkDuplicated', data: {}, opts: { jobId: 'custom' } },
          { name: 'bulkAdded', data: {} },
        ]);

        const flowProducer = new FlowProducer({
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
        });
        // Deduplication cannot be combined with a parent or children, so the
        // deduplicated flow node is a standalone one.
        await flowProducer.add({
          name: 'flowDeduplicated',
          queueName,
          data: {},
          opts: { deduplication },
        });
        await flowProducer.add({
          name: 'flowParent',
          queueName,
          data: {},
          children: [
            {
              name: 'flowDuplicated',
              queueName,
              data: {},
              opts: { jobId: 'custom' },
            },
          ],
        });
        await flowProducer.close();

        const meter = metricsTelemetryClient.meter as MockMeter;
        const counter = meter.counters.get(MetricNames.JobsAdded)!;
        expect(
          counter.values.map(v => v.attributes?.[TelemetryAttributes.JobName]),
        ).toEqual(['first', 'custom', 'bulkAdded', 'flowParent']);
      });

      it('only records the jobs stored by a partially failing addBulk', async () => {
        await metricsQueue.addBulk([
          { name: 'stored', data: {} },
          {
            name: 'orphan',
            data: {},
            opts: {
              parent: { id: 'missing', queue: `${prefix}:${queueName}` },
            },
          },
        ]);

        const meter = metricsTelemetryClient.meter as MockMeter;
        const counter = meter.counters.get(MetricNames.JobsAdded)!;
        expect(
          counter.values.map(v => v.attributes?.[TelemetryAttributes.JobName]),
        ).toEqual(['stored']);
      });

      it('passes the job data to the extra attributes function', async () => {
        const queue = new Queue(queueName, {
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
          jobsAddedMetricAttributes: ({ data }) => ({
            'app.tenant': data.tenant,
          }),
        });

        await queue.add('testJob', { tenant: 'acme' });
        await queue.addBulk([{ name: 'bulkJob', data: { tenant: 'globex' } }]);
        await queue.close();

        const meter = metricsTelemetryClient.meter as MockMeter;
        const counter = meter.counters.get(MetricNames.JobsAdded)!;
        expect(counter.values.map(v => v.attributes?.['app.tenant'])).toEqual([
          'acme',
          'globex',
        ]);
      });

      it('passes the job data to the extra attributes function in flows', async () => {
        const flowProducer = new FlowProducer({
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
          jobsAddedMetricAttributes: ({ data }) => ({
            'app.tenant': data.tenant,
          }),
        });

        await flowProducer.add({
          name: 'parentJob',
          queueName,
          data: { tenant: 'acme' },
          children: [
            { name: 'childJob', queueName, data: { tenant: 'globex' } },
          ],
        });
        await flowProducer.close();

        const meter = metricsTelemetryClient.meter as MockMeter;
        const counter = meter.counters.get(MetricNames.JobsAdded)!;
        expect(
          counter.values.map(v => v.attributes?.['app.tenant']).sort(),
        ).toEqual(['acme', 'globex']);
      });

      it('does not fail the add when extra attributes throw', async () => {
        const queue = new Queue(queueName, {
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
          jobsAddedMetricAttributes: () => {
            throw new Error('boom');
          },
        });
        queue.on('error', () => {});

        const job = await queue.add('testJob', {});
        expect(job.id).toBeDefined();
        await queue.close();
      });

      it('records every job of a flow under its own queue name', async () => {
        const childQueueName = `${queueName}-child`;
        const flowProducer = new FlowProducer({
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
          jobsAddedMetricAttributes: { 'app.tenant': 'acme' },
        });

        await flowProducer.add({
          name: 'parentJob',
          queueName,
          data: {},
          children: [
            { name: 'childJob', queueName: childQueueName, data: {} },
            { name: 'childJob', queueName: childQueueName, data: {} },
          ],
        });
        await flowProducer.close();

        const meter = metricsTelemetryClient.meter as MockMeter;
        const counter = meter.counters.get(MetricNames.JobsAdded)!;
        const recorded = counter.values.map(v => ({
          value: v.value,
          queue: v.attributes?.[TelemetryAttributes.QueueName],
          job: v.attributes?.[TelemetryAttributes.JobName],
          tenant: v.attributes?.['app.tenant'],
        }));
        expect(recorded).toHaveLength(3);
        expect(recorded).toEqual(
          expect.arrayContaining([
            { value: 1, queue: queueName, job: 'parentJob', tenant: 'acme' },
            {
              value: 1,
              queue: childQueueName,
              job: 'childJob',
              tenant: 'acme',
            },
          ]),
        );

        const queue = new Queue(childQueueName, { connection, prefix });
        await queue.obliterate({ force: true });
        await queue.close();
      });

      it('records every flow in FlowProducer.addBulk', async () => {
        const flowProducer = new FlowProducer({
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
        });

        await flowProducer.addBulk([
          {
            name: 'a',
            queueName,
            data: {},
            children: [{ name: 'a-child', queueName, data: {} }],
          },
          { name: 'b', queueName, data: {} },
        ]);
        await flowProducer.close();

        const meter = metricsTelemetryClient.meter as MockMeter;
        const counter = meter.counters.get(MetricNames.JobsAdded)!;
        expect(
          counter.values
            .map(v => v.attributes?.[TelemetryAttributes.JobName])
            .sort(),
        ).toEqual(['a', 'a-child', 'b']);
      });

      it('does not record flow jobs when the flow could not be stored', async () => {
        const flowProducer = new FlowProducer({
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
        });

        await expect(
          flowProducer.add({
            name: 'orphan',
            queueName,
            data: {},
            opts: {
              parent: { id: 'missing', queue: `${prefix}:${queueName}` },
            },
          }),
        ).rejects.toThrow();
        await flowProducer.close();

        const meter = metricsTelemetryClient.meter as MockMeter;
        expect(meter.counters.get(MetricNames.JobsAdded)).toBeUndefined();
      });

      it('does not record when no meter is configured', async () => {
        const queue = new Queue(queueName, {
          connection,
          prefix,
          telemetry: new MockTelemetry('mockTracer'),
        });

        await queue.add('testJob', {});
        await queue.addBulk([{ name: 'bulkJob', data: {} }]);
        await queue.close();
      });
    });
    it('should record metrics when job is completed', async () => {
      const worker = new Worker(
        queueName,
        async () => {
          return 'completed';
        },
        {
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
        },
      );

      await worker.waitUntilReady();

      await metricsQueue.add('testJob', { foo: 'bar' });

      await new Promise<void>(resolve => {
        worker.on('completed', () => resolve());
      });

      const meter = metricsTelemetryClient.meter as MockMeter;
      expect(meter).toBeDefined();

      const completedCounter = meter.counters.get(MetricNames.JobsCompleted);
      expect(completedCounter).toBeDefined();
      expect(completedCounter!.values.length).toBeGreaterThan(0);
      expect(completedCounter!.values[0].value).toBe(1);
      expect(completedCounter!.values[0].attributes).toMatchObject({
        [TelemetryAttributes.QueueName]: queueName,
        [TelemetryAttributes.JobName]: 'testJob',
        [TelemetryAttributes.JobState]: 'completed',
      });

      await worker.close();
    });

    it('should record metrics when job fails', async () => {
      const worker = new Worker(
        queueName,
        async () => {
          throw new Error('Job failed');
        },
        {
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
        },
      );

      await worker.waitUntilReady();

      await metricsQueue.add('testJob', { foo: 'bar' });

      await new Promise<void>(resolve => {
        worker.on('failed', () => resolve());
      });

      const meter = metricsTelemetryClient.meter as MockMeter;
      expect(meter).toBeDefined();

      const failedCounter = meter.counters.get(MetricNames.JobsFailed);
      expect(failedCounter).toBeDefined();
      expect(failedCounter!.values.length).toBeGreaterThan(0);
      expect(failedCounter!.values[0].value).toBe(1);
      expect(failedCounter!.values[0].attributes).toMatchObject({
        [TelemetryAttributes.QueueName]: queueName,
        [TelemetryAttributes.JobName]: 'testJob',
        [TelemetryAttributes.JobState]: 'failed',
      });

      await worker.close();
    });

    it('should record delayed metrics when job is retried with delay', async () => {
      const worker = new Worker(
        queueName,
        async () => {
          throw new Error('Job failed');
        },
        {
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
        },
      );

      await worker.waitUntilReady();

      await metricsQueue.add(
        'testJob',
        { foo: 'bar' },
        {
          attempts: 2,
          backoff: { type: 'fixed', delay: 1000 },
        },
      );

      // Wait for first attempt to fail and be delayed
      await new Promise<void>(resolve => {
        worker.on('failed', () => resolve());
      });

      const meter = metricsTelemetryClient.meter as MockMeter;
      expect(meter).toBeDefined();

      const delayedCounter = meter.counters.get(MetricNames.JobsDelayed);
      expect(delayedCounter).toBeDefined();
      expect(delayedCounter!.values.length).toBeGreaterThan(0);
      expect(delayedCounter!.values[0].value).toBe(1);
      expect(delayedCounter!.values[0].attributes).toMatchObject({
        [TelemetryAttributes.QueueName]: queueName,
        [TelemetryAttributes.JobName]: 'testJob',
        [TelemetryAttributes.JobState]: 'delayed',
      });

      await worker.close();
    });

    it('should record duration histogram when job completes', async () => {
      const minTimingToleranceMs = 10;
      const timingJitterFactor = 0.2;
      const simulatedWorkDurationMs = 50;
      // Allow extra timing jitter for scheduler/clock granularity in CI.
      const timingToleranceMs = Math.max(
        minTimingToleranceMs,
        simulatedWorkDurationMs * timingJitterFactor,
      );
      const minRecordedDurationMs = simulatedWorkDurationMs - timingToleranceMs;

      const worker = new Worker(
        queueName,
        async () => {
          // Simulate some work
          await new Promise(resolve =>
            setTimeout(resolve, simulatedWorkDurationMs),
          );
          return 'completed';
        },
        {
          connection,
          prefix,
          telemetry: metricsTelemetryClient,
        },
      );

      await worker.waitUntilReady();

      await metricsQueue.add('testJob', { foo: 'bar' });

      await new Promise<void>(resolve => {
        worker.on('completed', () => resolve());
      });

      const meter = metricsTelemetryClient.meter as MockMeter;
      expect(meter).toBeDefined();

      const durationHistogram = meter.histograms.get(MetricNames.JobDuration);
      expect(durationHistogram).toBeDefined();
      expect(durationHistogram!.values.length).toBeGreaterThan(0);
      // Duration should remain close to the simulated work time despite timer jitter.
      expect(durationHistogram!.values[0].value).toBeGreaterThanOrEqual(
        minRecordedDurationMs,
      );
      expect(durationHistogram!.values[0].attributes).toMatchObject({
        [TelemetryAttributes.QueueName]: queueName,
        [TelemetryAttributes.JobName]: 'testJob',
      });

      await worker.close();
    });

    it('should not record metrics when meter is not configured', async () => {
      // Use the original telemetryClient which doesn't have metrics enabled
      const worker = new Worker(
        queueName,
        async () => {
          return 'completed';
        },
        {
          connection,
          prefix,
          telemetry: telemetryClient,
        },
      );

      await worker.waitUntilReady();

      const job = await queue.add('testJob', { foo: 'bar' });

      await new Promise<void>(resolve => {
        worker.on('completed', () => resolve());
      });

      // telemetryClient doesn't have a meter, so no metrics should be recorded
      expect(telemetryClient.meter).toBeUndefined();

      await worker.close();
    });

    it('should cache counter and histogram instances', async () => {
      const meter = metricsTelemetryClient.meter as MockMeter;
      expect(meter).toBeDefined();

      // Create same counter twice
      const counter1 = meter.createCounter('test.counter');
      const counter2 = meter.createCounter('test.counter');
      expect(counter1).toBe(counter2);

      // Create same histogram twice
      const histogram1 = meter.createHistogram('test.histogram');
      const histogram2 = meter.createHistogram('test.histogram');
      expect(histogram1).toBe(histogram2);

      // Create same gauge twice
      const gauge1 = meter.createGauge('test.gauge');
      const gauge2 = meter.createGauge('test.gauge');
      expect(gauge1).toBe(gauge2);
    });

    it('should record gauge metric when calling recordJobCountsMetric()', async () => {
      // Add some jobs
      await metricsQueue.add('job1', { data: 1 });
      await metricsQueue.add('job2', { data: 2 });
      await metricsQueue.add('job3', { data: 3 });

      const counts = await metricsQueue.recordJobCountsMetric('waiting');
      expect(counts).toEqual({
        waiting: 3,
      });

      const meter = metricsTelemetryClient.meter as MockMeter;
      const gauge = meter.gauges.get(MetricNames.QueueJobsCount) as MockGauge;

      expect(gauge).toBeDefined();
      expect(gauge.values.length).toBeGreaterThan(0);

      // Check that gauge recorded values for waiting state
      const waitingRecord = gauge.values.find(
        value =>
          value.attributes?.[TelemetryAttributes.QueueJobsState] === 'waiting',
      );
      expect(waitingRecord).toBeDefined();
      expect(waitingRecord?.attributes?.[TelemetryAttributes.QueueName]).toBe(
        queueName,
      );
    });

    it('should not record gauge metrics when meter is not enabled', async () => {
      // Use the original telemetryClient which doesn't have metrics enabled
      const noMetricsQueue = new Queue(queueName, {
        connection,
        prefix,
        telemetry: telemetryClient,
      });

      await noMetricsQueue.add('job1', { data: 1 });
      await noMetricsQueue.recordJobCountsMetric();

      // telemetryClient doesn't have a meter, so no metrics should be recorded
      expect(telemetryClient.meter).toBeUndefined();

      await noMetricsQueue.close();
    });
  });
});
