import { ChildProcess, fork } from 'node:child_process';
import { AddressInfo, createServer } from 'node:net';
import { Worker } from 'node:worker_threads';
import { ChildCommand, ParentCommand } from '../enums';
import { SandboxedOptions } from '../interfaces';
import { EventEmitter } from 'node:events';

/**
 * @see https://nodejs.org/api/process.html#process_exit_codes
 */
const exitCodesErrors: { [index: number]: string } = {
  1: 'Uncaught Fatal Exception',
  2: 'Unused',
  3: 'Internal JavaScript Parse Error',
  4: 'Internal JavaScript Evaluation Failure',
  5: 'Fatal Error',
  6: 'Non-function Internal Exception Handler',
  7: 'Internal Exception Handler Run-Time Failure',
  8: 'Unused',
  9: 'Invalid Argument',
  10: 'Internal JavaScript Run-Time Failure',
  12: 'Invalid Debug Argument',
  13: 'Unfinished Top-Level Await',
};

/**
 * Child class
 *
 * This class is used to create a child process or worker thread, and allows using
 * isolated processes or threads for processing jobs.
 *
 */
export class Child extends EventEmitter {
  childProcess: ChildProcess;
  worker: Worker;

  private _exitCode: number = null;
  private _signalCode: number = null;
  private _killed = false;
  private _killSignalSent?: 'SIGTERM' | 'SIGKILL';
  private _exitPromise?: Promise<void>;

  constructor(
    private mainFile: string,
    public processFile: string,
    private opts: SandboxedOptions = {
      useWorkerThreads: false,
    },
  ) {
    super();
  }

  get pid() {
    if (this.childProcess) {
      return this.childProcess.pid;
    } else if (this.worker) {
      // Worker threads pids can become negative when they are terminated
      // so we need to use the absolute value to index the retained object
      return Math.abs(this.worker.threadId);
    } else {
      throw new Error('No child process or worker thread');
    }
  }

  get exitCode() {
    return this._exitCode;
  }

  get signalCode() {
    return this._signalCode;
  }

  get killed() {
    if (this.childProcess) {
      return this.childProcess.killed;
    }
    return this._killed;
  }

  async init(): Promise<void> {
    if (this._killed || this.hasProcessExited()) {
      throw new Error('Child killed before initialization');
    }

    const execArgv = await convertExecArgv(process.execArgv);

    if (this._killed || this.hasProcessExited()) {
      throw new Error('Child killed before initialization');
    }

    let parent: ChildProcess | Worker;

    if (this.opts.useWorkerThreads) {
      this.worker = parent = new Worker(this.mainFile, {
        execArgv,
        stdin: true,
        stdout: true,
        stderr: true,
        ...(this.opts.workerThreadsOptions
          ? this.opts.workerThreadsOptions
          : {}),
      });
    } else {
      this.childProcess = parent = fork(this.mainFile, [], {
        execArgv,
        stdio: 'pipe',
        ...(this.opts.workerForkOptions ? this.opts.workerForkOptions : {}),
      });
    }

    parent.on('exit', (exitCode: number, signalCode?: number) => {
      this._exitCode = exitCode;

      // Coerce to null if undefined for backwards compatibility
      signalCode = typeof signalCode === 'undefined' ? null : signalCode;
      this._signalCode = signalCode;

      this._killed = true;

      this.emit('exit', exitCode, signalCode);

      // Clean all listeners, we do not expect any more events after "exit"
      parent.removeAllListeners();
      this.removeAllListeners();
    });
    parent.on('error', (...args) => this.emit('error', ...args));
    parent.on('message', (...args) => this.emit('message', ...args));
    parent.on('close', (...args) => this.emit('close', ...args));

    // `parent.stdout`/`parent.stderr` may be null when the underlying runtime
    // does not pipe child stdio (e.g. Bun ignores `worker_threads` stdout/stderr
    // options, and Node returns null when `stdio: 'ignore'` is passed in
    // `workerForkOptions`). Guard the pipe calls so initialization does not throw.
    // See https://github.com/taskforcesh/bullmq/issues/2232
    parent.stdout?.pipe(process.stdout);
    parent.stderr?.pipe(process.stderr);

    await this.initChild();
  }

  async send(msg: any) {
    return new Promise<void>((resolve, reject) => {
      if (this.childProcess) {
        this.childProcess.send(msg, (err: Error | null) => {
          if (err) {
            reject(err);
          } else {
            resolve();
          }
        });
      } else if (this.worker) {
        resolve(this.worker.postMessage(msg));
      } else {
        resolve();
      }
    });
  }

  private killProcess(signal: 'SIGTERM' | 'SIGKILL' = 'SIGKILL') {
    if (this.childProcess) {
      this.childProcess.kill(signal);
    } else if (this.worker) {
      if (signal === 'SIGTERM') {
        // A worker thread can't receive signals, so ask it to finish its
        // current job and exit, like a child process does on SIGTERM.
        this.worker.postMessage({ cmd: ChildCommand.Stop });
      } else {
        this.worker.terminate();
      }
    }
  }

  async kill(
    signal: 'SIGTERM' | 'SIGKILL' = 'SIGKILL',
    timeoutMs?: number,
  ): Promise<void> {
    if (this.hasProcessExited()) {
      return;
    }

    this._killed = true;

    if (!(this.childProcess || this.worker)) {
      return;
    }

    const onExit = (this._exitPromise ??= onExitOnce(
      this.childProcess || this.worker,
    ));

    if (signal === 'SIGKILL') {
      if (this._killSignalSent !== 'SIGKILL') {
        this._killSignalSent = 'SIGKILL';
        this.killProcess('SIGKILL');
      }
    } else if (!this._killSignalSent) {
      this._killSignalSent = signal;
      this.killProcess(signal);
    }

    if (timeoutMs !== undefined && (timeoutMs === 0 || isFinite(timeoutMs))) {
      const timeoutHandle = setTimeout(() => {
        if (!this.hasProcessExited() && this._killSignalSent !== 'SIGKILL') {
          this._killSignalSent = 'SIGKILL';
          this.killProcess('SIGKILL');
        }
      }, timeoutMs);
      await onExit;
      clearTimeout(timeoutHandle);
    }
    await onExit;
  }

  private async initChild() {
    if (this.hasProcessExited()) {
      throw new Error('Child exited before initialization');
    }

    let cleanup = () => {};
    const onComplete = new Promise<void>((resolve, reject) => {
      const onMessageHandler = (msg: any) => {
        if (!msg || !Object.values(ParentCommand).includes(msg.cmd)) {
          return;
        }

        if (msg.cmd === ParentCommand.InitCompleted) {
          cleanup();
          resolve();
        } else if (msg.cmd === ParentCommand.InitFailed) {
          const err = new Error();
          err.stack = msg.err.stack;
          err.message = msg.err.message;
          cleanup();
          reject(err);
        }
      };

      const onCloseHandler = (code: number, signal: number) => {
        if (code > 128) {
          code -= 128;
        }
        const msg = exitCodesErrors[code] || `Unknown exit code ${code}`;
        cleanup();
        reject(
          new Error(`Error initializing child: ${msg} and signal ${signal}`),
        );
      };

      cleanup = () => {
        this.off('message', onMessageHandler);
        this.off('exit', onCloseHandler);
        this.off('close', onCloseHandler);
      };

      this.on('message', onMessageHandler);
      this.on('exit', onCloseHandler);
      this.on('close', onCloseHandler);
    });

    onComplete.catch(() => {});

    try {
      await this.send({
        cmd: ChildCommand.Init,
        value: this.processFile,
      });
    } catch (err) {
      cleanup();
      throw err;
    }
    await onComplete;
  }

  hasProcessExited(): boolean {
    return !!(this.exitCode !== null || this.signalCode);
  }
}

function onExitOnce(child: ChildProcess | Worker): Promise<void> {
  return new Promise(resolve => {
    child.once('exit', () => resolve());
  });
}

const getFreePort = async () => {
  return new Promise(resolve => {
    const server = createServer();
    server.listen(0, () => {
      const { port } = server.address() as AddressInfo;
      server.close(() => resolve(port));
    });
  });
};

const convertExecArgv = async (execArgv: string[]): Promise<string[]> => {
  const standard: string[] = [];
  const convertedArgs: string[] = [];

  for (let i = 0; i < execArgv.length; i++) {
    const arg = execArgv[i];
    if (arg.indexOf('--inspect') === -1) {
      standard.push(arg);
    } else {
      const argName = arg.split('=')[0];
      const port = await getFreePort();
      convertedArgs.push(`${argName}=${port}`);
    }
  }

  return standard.concat(convertedArgs);
};
