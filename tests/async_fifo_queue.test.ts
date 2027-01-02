import { AsyncFifoQueue } from '../src/classes';
import { describe, it, expect } from 'vitest';

describe('AsyncFIFOQueue', () => {
  it('empty queue', async () => {
    const asyncFifoQueue = new AsyncFifoQueue<number>();

    expect(asyncFifoQueue.numPending()).toEqual(0);
    expect(asyncFifoQueue.numQueued()).toEqual(0);
    expect(asyncFifoQueue.numTotal()).toEqual(0);

    const result = await asyncFifoQueue.fetch();
    expect(result).toEqual(undefined);
  });

  it('handles a promise that rejects', async () => {
    const asyncFifoQueue = new AsyncFifoQueue<number>();

    asyncFifoQueue.add(
      new Promise<number>((resolve, reject) => {
        setTimeout(() => reject(new Error('test')), 10);
      }),
    );

    asyncFifoQueue.add(
      new Promise<number>((resolve, reject) => {
        setTimeout(() => resolve(42), 100);
      }),
    );

    const result = await asyncFifoQueue.fetch();
    expect(result).toEqual(42);
  });

  it('returns when the last pending promise rejects', async () => {
    const queue = new AsyncFifoQueue<number>();
    queue.add(Promise.reject(new Error('test')));

    expect(await queue.fetch()).toBeUndefined();
    expect(queue.numTotal()).toBe(0);

    queue.add(Promise.resolve(42));
    expect(await queue.fetch()).toBe(42);
  });

  it('handles an ignored rejection before the first fetch', async () => {
    const queue = new AsyncFifoQueue<number>(true);
    queue.add(Promise.reject(new Error('test')));
    await new Promise<void>(resolve => setImmediate(resolve));

    expect(queue.numQueued()).toBe(1);
    expect(await queue.fetch()).toBeUndefined();
    expect(queue.numTotal()).toBe(0);
  });

  it('add several promises and wait for them to complete', async () => {
    const asyncFifoQueue = new AsyncFifoQueue<number>();
    const promises = [1, 2, 3, 4, 5].map(
      i =>
        new Promise<number>(resolve => {
          setTimeout(() => resolve(i), i * 100);
        }),
    );
    promises.forEach(p => asyncFifoQueue.add(p));

    expect(asyncFifoQueue.numPending()).toEqual(promises.length);
    expect(asyncFifoQueue.numQueued()).toEqual(0);
    expect(asyncFifoQueue.numTotal()).toEqual(promises.length);

    await asyncFifoQueue.waitAll();
    expect(asyncFifoQueue.numPending()).toEqual(0);
    expect(asyncFifoQueue.numQueued()).toEqual(promises.length);
    expect(asyncFifoQueue.numTotal()).toEqual(promises.length);
  });

  it('add several promises and wait for them to complete in order', async () => {
    const asyncFifoQueue = new AsyncFifoQueue<number>();
    const promises = [1, 2, 3, 4, 5].map(
      i =>
        new Promise<number>(resolve => {
          setTimeout(() => resolve(i), i * 100);
        }),
    );
    promises.forEach(p => asyncFifoQueue.add(p));

    expect(asyncFifoQueue.numPending()).toEqual(promises.length);
    expect(asyncFifoQueue.numQueued()).toEqual(0);
    expect(asyncFifoQueue.numTotal()).toEqual(promises.length);

    const results: number[] = [];
    for (let i = 0; i < promises.length; i++) {
      results.push((await asyncFifoQueue.fetch())!);
    }

    expect(results).toEqual([1, 2, 3, 4, 5]);
  });

  it('add several promises with random delays and wait for them to complete in order', async () => {
    const asyncFifoQueue = new AsyncFifoQueue<number>();

    const randomDelays = [250, 100, 570, 50, 400, 10, 300, 125, 460, 200];

    const promises = randomDelays.map(
      i =>
        new Promise<number>(resolve => {
          setTimeout(() => resolve(i), i);
        }),
    );
    promises.forEach(p => asyncFifoQueue.add(p));

    expect(asyncFifoQueue.numPending()).toEqual(promises.length);
    expect(asyncFifoQueue.numQueued()).toEqual(0);
    expect(asyncFifoQueue.numTotal()).toEqual(promises.length);

    const results: number[] = [];
    for (let i = 0; i < promises.length; i++) {
      results.push((await asyncFifoQueue.fetch())!);
    }

    expect(results).toEqual(randomDelays.sort((a, b) => a - b));
  });

  it('add several promises while fetching them concurrently', async () => {
    const asyncFifoQueue = new AsyncFifoQueue<number>();

    const randomDelays = [
      250, 100, 570, 50, 400, 10, 300, 125, 460, 200, 60, 100,
    ];
    const results: number[] = [];
    const concurrency = 3;

    for (let i = 0; i < randomDelays.length; i++) {
      const delay = randomDelays[i];
      asyncFifoQueue.add(
        new Promise<number>(resolve => {
          setTimeout(() => resolve(delay), delay);
        }),
      );

      if ((i + 1) % concurrency === 0) {
        for (let j = 0; j < concurrency; j++) {
          results.push((await asyncFifoQueue.fetch())!);
        }
      }
    }

    const expected = [100, 250, 570, 10, 50, 400, 125, 300, 460, 60, 100, 200];

    expect(results).toEqual(expected);
  });

  it("should handle promises that get rejected and don't block the queue", async () => {
    const asyncFifoQueue = new AsyncFifoQueue<number>(true);

    const randomDelays = [250, 100, 570, 50, 400, 10, 300, 125, 460, 200];

    for (let i = 0; i < randomDelays.length; i++) {
      asyncFifoQueue.add(
        new Promise<number>((resolve, reject) => {
          setTimeout(() => reject(new Error(`${randomDelays[i]}`)), i);
        }),
      );
    }

    const results: number[] = [];
    for (let i = 0; i < randomDelays.length; i++) {
      results.push((await asyncFifoQueue.fetch())!);
    }

    expect(results).toEqual(randomDelays.map(() => void 0));
  });
});
