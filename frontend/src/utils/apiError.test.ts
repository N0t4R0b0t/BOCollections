import { describe, expect, it } from 'vitest';
import { apiError } from './apiError';

describe('apiError', () => {
  it('returns the server message from an Axios-style error', () => {
    const err = { response: { status: 409, data: { message: 'Collection name already exists' } } };
    expect(apiError(err)).toBe('Collection name already exists');
  });

  it('falls back to the default message when the response has no message', () => {
    expect(apiError({ response: { data: {} } })).toBe('Something went wrong');
    expect(apiError({ response: {} })).toBe('Something went wrong');
    expect(apiError(new Error('Network Error'))).toBe('Something went wrong');
  });

  it('uses a caller-supplied fallback', () => {
    expect(apiError({}, 'Could not save item')).toBe('Could not save item');
  });

  it('copes with non-object errors', () => {
    expect(apiError(undefined)).toBe('Something went wrong');
    expect(apiError(null)).toBe('Something went wrong');
    expect(apiError('boom')).toBe('Something went wrong');
  });
});
