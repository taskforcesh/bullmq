import { EventEmitter } from 'node:events';
import { describe, it, expect } from 'vitest';
import { decreaseMaxListeners, increaseMaxListeners } from '../src/utils';

describe('maxListeners helpers', () => {
  it('raises and lowers a finite limit', () => {
    const emitter = new EventEmitter();
    expect(emitter.getMaxListeners()).toEqual(10);

    increaseMaxListeners(emitter, 3);
    expect(emitter.getMaxListeners()).toEqual(13);

    decreaseMaxListeners(emitter, 3);
    expect(emitter.getMaxListeners()).toEqual(10);
  });

  it('keeps an unlimited limit unlimited when increasing', () => {
    const emitter = new EventEmitter();
    emitter.setMaxListeners(0);

    increaseMaxListeners(emitter, 3);

    expect(emitter.getMaxListeners()).toEqual(0);
  });

  it('keeps an unlimited limit unlimited when decreasing', () => {
    const emitter = new EventEmitter();
    emitter.setMaxListeners(0);

    expect(() => decreaseMaxListeners(emitter, 3)).not.toThrow();
    expect(emitter.getMaxListeners()).toEqual(0);
  });

  it('does not throw when decreasing below zero', () => {
    const emitter = new EventEmitter();
    emitter.setMaxListeners(2);

    expect(() => decreaseMaxListeners(emitter, 3)).not.toThrow();
    expect(emitter.getMaxListeners()).toEqual(0);
  });
});
