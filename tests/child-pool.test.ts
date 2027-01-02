import { Child, ChildPool } from '../src/classes';
import { ChildCommand } from '../src/enums';
import { delay } from '../src/utils';
import { once } from 'node:events';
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

    it('should reject acquisitions during and after close without starting a child', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      const child = await pool.retain(processor);
      const killChild = child.kill.bind(child);
      let allowExit!: () => void;
      const exitAllowed = new Promise<void>(resolve => {
        allowExit = resolve;
      });
      const kill = vi
        .spyOn(child, 'kill')
        .mockImplementationOnce(async (...args) => {
          await exitAllowed;
          return killChild(...args);
        });
      const init = vi.spyOn(Child.prototype, 'init');

      const closing = pool.close();
      try {
        expect(kill).toHaveBeenCalledOnce();
        expect(child.hasProcessExited()).toBe(false);
        expect(pool.retained).toEqual({});
        expect(pool.getAllFree()).toHaveLength(0);
        expect(pool['initializing'].size).toBe(0);
        await expect(pool.retain(processor)).rejects.toThrow(
          'Child pool is closed',
        );

        allowExit();
        await closing;

        await expect(pool.retain(processor)).rejects.toThrow(
          'Child pool is closed',
        );
        expect(child.hasProcessExited()).toBe(true);
        expect(init).not.toHaveBeenCalled();
        expect(pool.retained).toEqual({});
        expect(pool.getAllFree()).toHaveLength(0);
        expect(pool['initializing'].size).toBe(0);
      } finally {
        allowExit();
        await closing;
        init.mockRestore();
      }
    });

    it('should wait for a pending clean and children retained before close', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      const firstChild = await pool.retain(processor);
      const killChild = firstChild.kill.bind(firstChild);
      let allowExit!: () => void;
      const exitAllowed = new Promise<void>(resolve => {
        allowExit = resolve;
      });
      const kill = vi
        .spyOn(firstChild, 'kill')
        .mockImplementationOnce(async (...args) => {
          await exitAllowed;
          return killChild(...args);
        });

      const cleaning = pool.clean();
      let closing: Promise<void> | undefined;
      try {
        expect(kill).toHaveBeenCalledOnce();
        expect(pool.retained).toEqual({});
        const secondChild = await pool.retain(processor);
        const secondExited = once(secondChild, 'exit');
        let closeResolved = false;
        closing = pool.close().then(() => {
          closeResolved = true;
        });

        await expect(pool.retain(processor)).rejects.toThrow(
          'Child pool is closed',
        );
        expect(secondChild.killed).toBe(true);
        await secondExited;
        await new Promise<void>(resolve => setImmediate(resolve));
        expect(firstChild.hasProcessExited()).toBe(false);
        expect(closeResolved).toBe(false);

        allowExit();
        await Promise.all([cleaning, closing]);
        expect(firstChild.hasProcessExited()).toBe(true);
        expect(secondChild.hasProcessExited()).toBe(true);
        expect(closeResolved).toBe(true);
        expect(pool.retained).toEqual({});
        expect(pool.free).toEqual({});
        expect(pool['initializing'].size).toBe(0);
        expect(pool['pendingCleanups'].size).toBe(0);
      } finally {
        allowExit();
        kill.mockRestore();
        await Promise.all([cleaning, closing]);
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

    it('should send SIGTERM once and wait for exit in overlapping kill calls', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      const child = await pool.retain(processor);
      const sandbox = child.childProcess || child.worker;
      const exitListeners = sandbox.listenerCount('exit');
      const gracefulStop = child.childProcess
        ? vi.spyOn(child.childProcess, 'kill')
        : vi.spyOn(child.worker, 'postMessage');
      const terminate = child.worker && vi.spyOn(child.worker, 'terminate');

      const first = child.kill('SIGTERM').then(() => child.hasProcessExited());
      const second = child.kill('SIGTERM').then(() => child.hasProcessExited());

      expect(child.hasProcessExited()).toBe(false);
      expect(sandbox.listenerCount('exit')).toBe(exitListeners + 1);
      expect(gracefulStop.mock.calls).toEqual([
        child.childProcess ? ['SIGTERM'] : [{ cmd: ChildCommand.Stop }],
      ]);
      if (terminate) {
        expect(terminate).not.toHaveBeenCalled();
      }

      expect(await Promise.all([first, second])).toEqual([true, true]);
    });

    it.each([
      { mode: 'explicit', timeout: undefined },
      { mode: 'timeout-driven', timeout: 50 },
    ])(
      'should escalate SIGTERM to SIGKILL with $mode termination',
      async ({ timeout }) => {
        const processor = __dirname + '/fixtures/fixture_processor_bar.js';
        const child = await pool.retain(processor);
        const killProcess = child.childProcess?.kill.bind(child.childProcess);
        // Hold the graceful stop so only forced termination can end the test.
        const gracefulStop = killProcess
          ? vi
              .spyOn(child.childProcess, 'kill')
              .mockImplementation(signal =>
                signal === 'SIGTERM' ? true : killProcess(signal),
              )
          : vi.spyOn(child.worker, 'postMessage').mockImplementation(() => {});
        const terminate = child.worker && vi.spyOn(child.worker, 'terminate');
        const gracefulCall = child.childProcess
          ? ['SIGTERM']
          : [{ cmd: ChildCommand.Stop }];

        try {
          if (timeout !== undefined) {
            vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
          }

          const kills = [
            child.kill('SIGTERM', timeout).then(() => child.hasProcessExited()),
          ];
          expect(gracefulStop.mock.calls).toEqual([gracefulCall]);
          expect(child.hasProcessExited()).toBe(false);

          if (timeout === undefined) {
            kills.push(
              child.kill('SIGKILL').then(() => child.hasProcessExited()),
              child.kill('SIGKILL').then(() => child.hasProcessExited()),
            );
          } else {
            kills.push(
              child.kill('SIGTERM').then(() => child.hasProcessExited()),
            );
            vi.advanceTimersByTime(timeout - 1);
            expect(gracefulStop.mock.calls).toEqual([gracefulCall]);
            if (terminate) {
              expect(terminate).not.toHaveBeenCalled();
            }
            expect(child.hasProcessExited()).toBe(false);
            vi.advanceTimersByTime(1);
          }

          if (terminate) {
            expect(gracefulStop.mock.calls).toEqual([gracefulCall]);
            expect(terminate).toHaveBeenCalledTimes(1);
          } else {
            expect(gracefulStop.mock.calls).toEqual([
              gracefulCall,
              ['SIGKILL'],
            ]);
          }
          expect(await Promise.all(kills)).toEqual(kills.map(() => true));
        } finally {
          vi.useRealTimers();
          gracefulStop.mockRestore();
          terminate?.mockRestore();
          if (!child.hasProcessExited()) {
            // Ensure cleanup even if the escalation under test sent no signal.
            const exited = once(child, 'exit');
            if (child.childProcess) {
              child.childProcess.kill('SIGKILL');
            } else {
              await child.worker.terminate();
            }
            await exited;
          }
        }
      },
    );
  });
}
