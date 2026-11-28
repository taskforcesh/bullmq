import { Child, ChildPool } from '../src/classes';
import { ChildCommand } from '../src/enums';
import { delay } from '../src/utils';
import { join } from 'node:path';
import { describe, beforeEach, afterEach, it, expect, vi } from 'vitest';

const NoopProc = () => {};
describe('Child pool for Child Processes', () => {
  sandboxProcessTests();
});

describe('Child pool for Worker Threads', () => {
  sandboxProcessTests({
    mainFile: join(process.cwd(), 'dist/cjs/classes/main-worker.js'),
    useWorkerThreads: true,
  });
});

function sandboxProcessTests(
  {
    mainFile,
    useWorkerThreads,
  }: { mainFile?: string; useWorkerThreads?: boolean } = {
    useWorkerThreads: false,
  },
) {
  describe('Child pool', () => {
    let pool: ChildPool;

    beforeEach(() => {
      pool = new ChildPool({ mainFile, useWorkerThreads });
    });

    afterEach(() => pool.clean());

    it('should return same child if free', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      const child = await pool.retain(processor, NoopProc);
      expect(child).toBeTruthy();
      pool.release(child);
      expect(Object.keys(pool.retained)).toHaveLength(0);
      const newChild = await pool.retain(processor, NoopProc);
      expect(child).toEqual(newChild);
    });

    it('should return a new child if reused the last free one', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      let child = await pool.retain(processor, NoopProc);
      expect(child).toBeTruthy();
      pool.release(child);
      expect(Object.keys(pool.retained)).toHaveLength(0);
      let newChild = await pool.retain(processor, NoopProc);
      expect(child).toEqual(newChild);
      child = newChild;
      newChild = await pool.retain(processor, NoopProc);
      expect(child).not.toEqual(newChild);
    });

    it('should return a new child if none free', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      const child = await pool.retain(processor, NoopProc);
      expect(child).toBeTruthy();
      expect(Object.keys(pool.retained).length).toBeGreaterThan(0);
      const newChild = await pool.retain(processor, NoopProc);
      expect(child).not.toEqual(newChild);
    });

    it('should return a new child if killed', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      const child = await pool.retain(processor, NoopProc);
      expect(child).toBeTruthy();
      await pool.kill(child);
      expect(Object.keys(pool.retained)).toHaveLength(0);
      const newChild = await pool.retain(processor, NoopProc);
      expect(child).not.toEqual(newChild);
    });

    it('should return a new child if many retained and none free', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      const children = await Promise.all([
        pool.retain(processor, NoopProc),
        pool.retain(processor, NoopProc),
        pool.retain(processor, NoopProc),
        pool.retain(processor, NoopProc),
        pool.retain(processor, NoopProc),
        pool.retain(processor, NoopProc),
      ]);
      expect(children).toHaveLength(6);
      const child = await pool.retain(processor, NoopProc);
      expect(children).not.toContain(child);
    });

    it('should return an old child if many retained and one free', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      const children = await Promise.all([
        pool.retain(processor, NoopProc),
        pool.retain(processor, NoopProc),
        pool.retain(processor, NoopProc),
        pool.retain(processor, NoopProc),
        pool.retain(processor, NoopProc),
        pool.retain(processor, NoopProc),
      ]);

      expect(children).toHaveLength(6);
      pool.release(children[0]);
      const child = await pool.retain(processor);
      expect(children).toContain(child);
    });

    it('should consume execArgv array from process', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      process.execArgv.push('--no-warnings');

      const child = await pool.retain(processor, NoopProc);
      expect(child).toBeTruthy();
      if (!useWorkerThreads) {
        expect(child.childProcess.spawnargs).toContain('--no-warnings');
      }
    });

    it('should preserve init errors when the child never creates a process', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      const initError = new Error('init failed before fork');
      const consoleErrorSpy = vi
        .spyOn(console, 'error')
        .mockImplementation(() => undefined);
      const initSpy = vi
        .spyOn(Child.prototype, 'init')
        .mockRejectedValue(initError);

      try {
        await expect(pool.retain(processor)).rejects.toThrow(
          'init failed before fork',
        );
        expect(consoleErrorSpy).toHaveBeenCalledWith(initError);
        expect(pool.getAllFree()).toHaveLength(0);
      } finally {
        initSpy.mockRestore();
        consoleErrorSpy.mockRestore();
      }
    });

    it('should abort without spawning and stay reusable when clean() runs before spawn', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      const retainAssertion = expect(pool.retain(processor)).rejects.toThrow(
        'Child killed before initialization',
      );

      await pool.clean();

      await retainAssertion;
      expect(Object.keys(pool.retained)).toHaveLength(0);
      expect(pool.getAllFree()).toHaveLength(0);
      expect(pool['initializing'].size).toBe(0);

      // The pool must remain usable for subsequent retain/release cycles.
      const nextChild = await pool.retain(processor);
      expect(nextChild).toBeTruthy();
      expect(Object.keys(pool.retained)).toHaveLength(1);
      pool.release(nextChild);
      expect(Object.keys(pool.retained)).toHaveLength(0);
      expect(pool.getAllFree()).toHaveLength(1);
    });

    it('should kill initializing child without leaking when clean() runs during init()', async () => {
      const slowInitProcessor =
        __dirname + '/fixtures/fixture_processor_slow_init.js';
      const normalProcessor = __dirname + '/fixtures/fixture_processor_bar.js';
      const origSend = Child.prototype.send;
      let capturedChild: Child | undefined;
      let resolveInitSent!: () => void;
      const initSent = new Promise<void>(resolve => {
        resolveInitSent = resolve;
      });

      const sendSpy = vi
        .spyOn(Child.prototype, 'send')
        .mockImplementation(function (this: Child, msg: any) {
          if (msg?.cmd === ChildCommand.Init && !capturedChild) {
            capturedChild = this;
            resolveInitSent();
          }
          return origSend.call(this, msg);
        });

      try {
        const retainResult = pool.retain(slowInitProcessor).catch(err => err);

        await initSent;
        await delay(100);

        expect(capturedChild).toBeDefined();
        const pid = capturedChild!.childProcess?.pid;
        const killSpy = vi.spyOn(capturedChild!, 'kill');

        await pool.clean();

        const err = await retainResult;
        expect(err).toBeInstanceOf(Error);
        expect(killSpy).toHaveBeenCalledTimes(1);
        expect(capturedChild!.killed).toBe(true);
        expect(capturedChild!.hasProcessExited()).toBe(true);
        expect(Object.keys(pool.retained)).toHaveLength(0);
        expect(pool.getAllFree()).toHaveLength(0);
        expect(pool['initializing'].size).toBe(0);

        if (!useWorkerThreads) {
          expect(pid).toBeDefined();
          expect(() => process.kill(pid!, 0)).toThrow();
        }

        // Pool remains usable after cleaning an in-flight initialization.
        const nextChild = await pool.retain(normalProcessor);
        expect(nextChild).toBeTruthy();
        pool.release(nextChild);
        expect(pool.getAllFree()).toHaveLength(1);
      } finally {
        sendSpy.mockRestore();
      }
    });

    it('should not retain or double-kill if init settles after clean()', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      let resolveInit!: () => void;
      let rejectInit!: (err: Error) => void;
      const consoleErrorSpy = vi
        .spyOn(console, 'error')
        .mockImplementation(() => undefined);
      const initSpy = vi
        .spyOn(Child.prototype, 'init')
        .mockImplementationOnce(
          () =>
            new Promise<void>(resolve => {
              resolveInit = resolve;
            }),
        )
        .mockImplementationOnce(
          () =>
            new Promise<void>((_resolve, reject) => {
              rejectInit = reject;
            }),
        );

      try {
        const retainResolve = pool.retain(processor).catch(err => err);
        await pool.clean();
        resolveInit();
        const err1 = await retainResolve;
        expect(err1).toBeInstanceOf(Error);
        expect(err1.message).toBe(
          'Child pool cleaned before child initialized',
        );
        expect(Object.keys(pool.retained)).toHaveLength(0);
        expect(pool.getAllFree()).toHaveLength(0);

        const lateErr = new Error('late init failure');
        const retainReject = pool.retain(processor).catch(err => err);
        await pool.clean();
        rejectInit(lateErr);
        const err2 = await retainReject;
        expect(err2).toBe(lateErr);
        expect(Object.keys(pool.retained)).toHaveLength(0);
        expect(pool.getAllFree()).toHaveLength(0);
      } finally {
        initSpy.mockRestore();
        consoleErrorSpy.mockRestore();
      }
    });

    it('should not throw or double-kill when killing an already-exited child', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      const child = await pool.retain(processor);

      const underlyingKillSpy = child.childProcess
        ? vi.spyOn(child.childProcess, 'kill')
        : vi.spyOn(child.worker, 'terminate');

      await pool.kill(child, 'SIGKILL');
      expect(child.hasProcessExited()).toBe(true);
      expect(underlyingKillSpy).toHaveBeenCalledTimes(1);

      await expect(pool.kill(child, 'SIGKILL')).resolves.toBeUndefined();
      await expect(child.kill('SIGTERM')).resolves.toBeUndefined();
      expect(underlyingKillSpy).toHaveBeenCalledTimes(1);
    });
  });
}
