import * as path from 'node:path';
import { Child } from './child';
import { SandboxedOptions } from '../interfaces';

const CHILD_KILL_TIMEOUT = 30_000;

interface ChildPoolOpts extends SandboxedOptions {
  mainFile?: string;
}

const supportCJS = () => {
  return (
    typeof require === 'function' &&
    typeof module === 'object' &&
    typeof module.exports === 'object'
  );
};

export class ChildPool {
  retained: { [key: number]: Child } = {};
  free: { [key: string]: Child[] } = {};
  private initializing = new Set<Child>();
  private pendingCleanups = new Set<Promise<void>>();
  private cleanGeneration = 0;
  private closed = false;
  private closing?: Promise<void>;
  private opts: ChildPoolOpts;

  constructor({
    mainFile = supportCJS()
      ? path.join(process.cwd(), 'dist/cjs/classes/main.js')
      : path.join(process.cwd(), 'dist/esm/classes/main.js'),
    useWorkerThreads,
    workerForkOptions,
    workerThreadsOptions,
  }: ChildPoolOpts) {
    this.opts = {
      mainFile,
      useWorkerThreads,
      workerForkOptions,
      workerThreadsOptions,
    };
  }

  async retain(processFile: string): Promise<Child> {
    if (this.closed) {
      throw new Error('Child pool is closed');
    }

    let child = this.getFree(processFile).pop();

    if (child) {
      this.retained[child.pid] = child;
      return child;
    }

    child = new Child(this.opts.mainFile, processFile, {
      useWorkerThreads: this.opts.useWorkerThreads,
      workerForkOptions: this.opts.workerForkOptions,
      workerThreadsOptions: this.opts.workerThreadsOptions,
    });

    const generation = this.cleanGeneration;
    this.initializing.add(child);
    child.on('exit', this.remove.bind(this, child));

    try {
      await child.init();

      if (generation !== this.cleanGeneration) {
        throw new Error('Child pool cleaned before child initialized');
      }

      // Check status here as well, in case the child exited before we could
      // retain it.
      if (child.exitCode !== null || child.signalCode !== null) {
        throw new Error('Child exited before it could be retained');
      }

      this.initializing.delete(child);
      this.retained[child.pid] = child;

      return child;
    } catch (err) {
      this.initializing.delete(child);
      const wasCleaned = generation !== this.cleanGeneration;
      if (!wasCleaned) {
        console.error(err);
      }
      // A child that failed to initialize (or exited during init) must never
      // be released back into the free pool, otherwise it becomes a "zombie"
      // that is reused for every subsequent job and fails them instantly.
      // Kill and remove it so a fresh child is forked on the next retain.
      // The child also exits itself after a failed init (see ChildProcessor),
      // so this is normally a no-op; log any kill failure instead of silently
      // swallowing it so a lingering child would not go unnoticed.
      if (
        (child.childProcess || child.worker) &&
        !child.hasProcessExited() &&
        !child.killed
      ) {
        try {
          this.kill(child, 'SIGKILL').catch(killErr => {
            console.error('Failed to kill child after init error:', killErr);
          });
        } catch (killErr) {
          console.error('Failed to kill child after init error:', killErr);
        }
      }
      throw err;
    }
  }

  release(child: Child): void {
    if (child.killed || child.hasProcessExited()) {
      this.remove(child);
      return;
    }
    if (this.retained[child.pid] !== child) {
      return;
    }
    delete this.retained[child.pid];
    this.getFree(child.processFile).push(child);
  }

  remove(child: Child): void {
    this.initializing.delete(child);

    for (const [pid, retainedChild] of Object.entries(this.retained)) {
      if (retainedChild === child) {
        delete this.retained[Number(pid)];
      }
    }

    const free = this.free[child.processFile];
    if (free) {
      const childIndex = free.indexOf(child);
      if (childIndex > -1) {
        free.splice(childIndex, 1);
      }
    }
  }

  async kill(
    child: Child,
    signal: 'SIGTERM' | 'SIGKILL' = 'SIGKILL',
  ): Promise<void> {
    this.remove(child);
    return child.kill(signal, CHILD_KILL_TIMEOUT);
  }

  /** Permanently stops acquisitions and waits for existing children to exit. */
  close(): Promise<void> {
    this.closed = true;
    return (this.closing ??= this.clean());
  }

  async clean(): Promise<void> {
    this.cleanGeneration++;
    const activeChildren = Object.values(this.retained).concat(
      this.getAllFree(),
    );
    const initializingChildren = Array.from(this.initializing);
    this.retained = {};
    this.free = {};
    this.initializing.clear();

    const priorCleanups = Array.from(this.pendingCleanups);
    const cleanup = Promise.allSettled([
      ...priorCleanups,
      ...activeChildren.map(c => this.kill(c, 'SIGTERM')),
      ...initializingChildren.map(c => this.kill(c, 'SIGKILL')),
    ]).then(results => {
      const failure = results.find(result => result.status === 'rejected');
      if (failure) {
        throw failure.reason;
      }
    });
    const tracked = cleanup.finally(() => {
      this.pendingCleanups.delete(tracked);
    });
    this.pendingCleanups.add(tracked);
    return tracked;
  }

  getFree(id: string): Child[] {
    return (this.free[id] = this.free[id] || []);
  }

  getAllFree(): Child[] {
    return Object.values(this.free).reduce(
      (first, second) => first.concat(second),
      [],
    );
  }
}
