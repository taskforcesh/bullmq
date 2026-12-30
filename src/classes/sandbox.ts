import { ChildCommand, ParentCommand } from '../enums';
import { ChildMessage } from '../interfaces';
import { Child } from './child';
import { ChildPool } from './child-pool';
import { Job } from './job';

const BUSY_CHILD_TIMEOUT = 30_000;

// The job is over for the parent, but the child is still running it. Stop the
// child once it says it is done, so the pool does not grow, and kill it if it
// never does.
const stopWhenFinished = (child: Child, childPool: ChildPool) => {
  const stop = async (signal: 'SIGTERM' | 'SIGKILL') => {
    cleanUp();
    try {
      await childPool.kill(child, signal);
    } catch (err) {
      console.error('Failed to kill busy child:', err);
    }
  };

  const onMessage = (msg: ChildMessage) => {
    if (
      msg.cmd === ParentCommand.Completed ||
      msg.cmd === ParentCommand.Failed
    ) {
      stop('SIGTERM');
    }
  };

  const onExit = () => {
    cleanUp();
  };

  const timeout = setTimeout(() => stop('SIGKILL'), BUSY_CHILD_TIMEOUT);

  const cleanUp = () => {
    clearTimeout(timeout);
    child.off('message', onMessage);
    child.off('exit', onExit);
  };

  child.on('message', onMessage);
  child.on('exit', onExit);
};

const sandbox = <T, R, N extends string>(
  processFile: any,
  childPool: ChildPool,
) => {
  return async function process(
    job: Job<T, R, N>,
    token?: string,
    signal?: AbortSignal,
  ): Promise<R> {
    let child: Child;
    let msgHandler: any;
    let exitHandler: any;
    let abortHandler: (() => void) | undefined;
    let finished = false;
    try {
      const done: Promise<R> = new Promise((resolve, reject) => {
        const initChild = async () => {
          try {
            exitHandler = (exitCode: any, signal: any) => {
              reject(
                new Error(
                  'Unexpected exit code: ' + exitCode + ' signal: ' + signal,
                ),
              );
            };

            child = await childPool.retain(processFile);
            child.on('exit', exitHandler);

            msgHandler = async (msg: ChildMessage) => {
              if (
                msg.cmd === ParentCommand.Completed ||
                msg.cmd === ParentCommand.Failed
              ) {
                finished = true;
              }

              try {
                switch (msg.cmd) {
                  case ParentCommand.Completed:
                    resolve(msg.value);
                    break;
                  case ParentCommand.Failed:
                  case ParentCommand.Error: {
                    const err = new Error();
                    // ParentCommand.Failed carries the error under `value`,
                    // while ParentCommand.Error carries it under `err`. Read
                    // from either key so the failure reason is never lost.
                    Object.assign(err, msg.value ?? msg.err);
                    reject(err);
                    break;
                  }
                  case ParentCommand.Progress:
                    await job.updateProgress(msg.value);
                    break;
                  case ParentCommand.Log:
                    await job.log(msg.value);
                    break;
                  case ParentCommand.MoveToDelayed:
                    await job.moveToDelayed(
                      msg.value?.timestamp,
                      msg.value?.token,
                    );
                    break;
                  case ParentCommand.MoveToWait:
                    await job.moveToWait(msg.value?.token);
                    break;
                  case ParentCommand.MoveToWaitingChildren:
                    {
                      const value = await job.moveToWaitingChildren(
                        msg.value?.token,
                        msg.value?.opts,
                      );
                      child.send({
                        requestId: msg.requestId,
                        cmd: ChildCommand.MoveToWaitingChildrenResponse,
                        value,
                      });
                    }
                    break;
                  case ParentCommand.Update:
                    await job.updateData(msg.value);
                    break;
                  case ParentCommand.GetChildrenValues:
                    {
                      const value = await job.getChildrenValues();
                      child.send({
                        requestId: msg.requestId,
                        cmd: ChildCommand.GetChildrenValuesResponse,
                        value,
                      });
                    }
                    break;
                  case ParentCommand.GetIgnoredChildrenFailures:
                    {
                      const value = await job.getIgnoredChildrenFailures();
                      child.send({
                        requestId: msg.requestId,
                        cmd: ChildCommand.GetIgnoredChildrenFailuresResponse,
                        value,
                      });
                    }
                    break;
                  case ParentCommand.GetDependenciesCount:
                    {
                      const value = await job.getDependenciesCount(msg.value);
                      child.send({
                        requestId: msg.requestId,
                        cmd: ChildCommand.GetDependenciesCountResponse,
                        value,
                      });
                    }
                    break;
                  case ParentCommand.GetDependencies:
                    {
                      const value = await job.getDependencies(msg.value);
                      child.send({
                        requestId: msg.requestId,
                        cmd: ChildCommand.GetDependenciesResponse,
                        value,
                      });
                    }
                    break;
                }
              } catch (err) {
                reject(err);
              }
            };

            child.on('message', msgHandler);

            child.send({
              cmd: ChildCommand.Start,
              job: job.asJSONSandbox(),
              token,
            });

            if (signal) {
              abortHandler = () => {
                try {
                  child.send({
                    cmd: ChildCommand.Cancel,
                    value: signal.reason,
                  });
                } catch {
                  // Child process may have already exited
                }
              };

              if (signal.aborted) {
                abortHandler();
              } else {
                signal.addEventListener('abort', abortHandler, { once: true });
              }
            }
          } catch (error) {
            reject(error);
          }
        };
        initChild();
      });

      await done;
      return done;
    } finally {
      // Note: There is a potential race where the signal is aborted between
      // `await done` and this cleanup. This is safe because:
      // 1. abortHandler has a try-catch for child process already exited
      // 2. The listener is added with `once: true`, so it fires at most once
      // 3. removeEventListener here is defensive cleanup only
      if (signal && abortHandler) {
        signal.removeEventListener('abort', abortHandler);
      }
      if (child) {
        child.off('message', msgHandler);
        child.off('exit', exitHandler);
        if (child.exitCode === null && child.signalCode === null) {
          if (finished) {
            childPool.release(child);
          } else {
            stopWhenFinished(child, childPool);
          }
        }
      }
    }
  };
};

export default sandbox;
