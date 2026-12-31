import { afterEach, describe, expect, it, vi } from 'vitest';
import { AbortController } from '../src/classes/abort-controller';
import { delay } from '../src/utils';

describe('delay', () => {
  afterEach(() => {
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('resolves without scheduling a timer if already aborted', async () => {
    vi.useFakeTimers();
    const controller = new AbortController();
    controller.abort();
    const addListener = vi.spyOn(controller.signal, 'addEventListener');

    const pending = delay(1000, controller);
    expect(vi.getTimerCount()).toBe(0);
    expect(addListener).not.toHaveBeenCalled();
    await pending;
  });

  it('clears the timer when aborted during the delay', async () => {
    vi.useFakeTimers();
    const controller = new AbortController();
    const pending = delay(1000, controller);
    expect(vi.getTimerCount()).toBe(1);

    controller.abort();
    expect(vi.getTimerCount()).toBe(0);
    await pending;
  });

  it('waits for the timeout without a controller', async () => {
    vi.useFakeTimers();
    const done = vi.fn();
    const pending = delay(1000).then(done);

    await vi.advanceTimersByTimeAsync(999);
    expect(done).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(1);
    await pending;
    expect(done).toHaveBeenCalledOnce();
  });
});
