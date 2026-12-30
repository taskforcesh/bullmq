import { Child, ChildPool } from '../src/classes';
import { ChildCommand, ParentCommand } from '../src/enums';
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

    it('should keep the child ID after it exits', async () => {
      const processor = __dirname + '/fixtures/fixture_processor_bar.js';
      const first = await pool.retain(processor, NoopProc);
      const second = await pool.retain(processor, NoopProc);
      const secondId = second.pid;

      await second.kill();

      expect(second.pid).toBe(secondId);
      expect(Object.values(pool.retained)).toEqual([first]);
    });

    it('should force kill a child that does not stop in time', async () => {
      const processor =
        __dirname + '/fixtures/fixture_processor_slow_progress.js';
      const child = await pool.retain(processor, NoopProc);

      const jobStarted = new Promise<void>(resolve => {
        child.on('message', (msg: any) => {
          if (msg.cmd === ParentCommand.Progress) {
            resolve();
          }
        });
      });
      await child.send({ cmd: ChildCommand.Start, job: { name: 'slow' } });
      await jobStarted;

      // The job takes 2 seconds, so it cannot stop within 100 ms.
      await child.kill('SIGTERM', 100);

      expect(child.hasProcessExited()).toBe(true);
      expect(child.exitCode).not.toBe(0);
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
  });
}
