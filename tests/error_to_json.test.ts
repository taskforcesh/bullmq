import { describe, expect, it } from 'vitest';
import { errorToJSON } from '../src/utils';

describe('errorToJSON', () => {
  it('keeps a shared (non-circular) reference in every place it appears', () => {
    const shared = { code: 'E_X', retryable: true };
    const err = new Error('boom') as Error & Record<string, unknown>;
    err.details = shared;
    err.context = shared;

    const result = errorToJSON(err);

    expect(result.message).toEqual('boom');
    expect(result.details).toEqual(shared);
    expect(result.context).toEqual(shared);
  });

  it('keeps shared references nested inside other objects and arrays', () => {
    const shared = { id: 1 };
    const err = new Error('boom') as Error & Record<string, unknown>;
    err.payload = { first: shared, list: [shared, { again: shared }] };

    const result = errorToJSON(err);

    expect(result.payload).toEqual({
      first: { id: 1 },
      list: [{ id: 1 }, { again: { id: 1 } }],
    });
  });

  it('still replaces genuinely circular references', () => {
    const err = new Error('boom') as Error & Record<string, unknown>;
    const node: Record<string, unknown> = { name: 'node' };
    node.self = node;
    err.node = node;
    err.self = err;

    const result = errorToJSON(err);

    expect(result.node).toEqual({ name: 'node', self: '[Circular]' });
    expect(result.self).toEqual('[Circular]');
  });
});
