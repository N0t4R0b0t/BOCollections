import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createRepeatConfirmer } from './confirmedDetection';

describe('createRepeatConfirmer', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-01-01T00:00:00Z'));
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it('does not confirm a value seen only once', () => {
    const confirm = createRepeatConfirmer();
    expect(confirm('0123456789012')).toBe(false);
  });

  it('confirms the same value read twice within the window', () => {
    const confirm = createRepeatConfirmer();
    confirm('0123456789012');
    vi.advanceTimersByTime(200);
    expect(confirm('0123456789012')).toBe(true);
  });

  it('does not confirm when a different value is read in between', () => {
    const confirm = createRepeatConfirmer();
    confirm('AAA');
    expect(confirm('BBB')).toBe(false);
    // The streak restarted on BBB, so a single AAA afterwards is a fresh first sighting.
    expect(confirm('AAA')).toBe(false);
  });

  it('does not confirm a repeat that arrives after the window has elapsed', () => {
    const confirm = createRepeatConfirmer(2, 1000);
    confirm('AAA');
    vi.advanceTimersByTime(1001);
    expect(confirm('AAA')).toBe(false);
    // ...but that late read starts a new window, so an immediate repeat now confirms.
    expect(confirm('AAA')).toBe(true);
  });

  it('accepts a repeat exactly at the window boundary', () => {
    const confirm = createRepeatConfirmer(2, 1000);
    confirm('AAA');
    vi.advanceTimersByTime(1000);
    expect(confirm('AAA')).toBe(true);
  });

  it('honours a custom requiredHits count', () => {
    const confirm = createRepeatConfirmer(3, 1000);
    expect(confirm('AAA')).toBe(false);
    expect(confirm('AAA')).toBe(false);
    expect(confirm('AAA')).toBe(true);
  });

  it('confirms on the first read when requiredHits is 1', () => {
    const confirm = createRepeatConfirmer(1);
    expect(confirm('AAA')).toBe(true);
    expect(confirm('BBB')).toBe(true);
  });

  it('keeps separate state per confirmer instance', () => {
    const a = createRepeatConfirmer();
    const b = createRepeatConfirmer();
    a('AAA');
    expect(b('AAA')).toBe(false);
    expect(a('AAA')).toBe(true);
  });
});
