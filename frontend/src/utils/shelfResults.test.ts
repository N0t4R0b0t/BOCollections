import { describe, expect, it } from 'vitest';
import { buildOverlayItem, countQueued, filterAndSortResults, getAvailableCategories } from './shelfResults';
import type { ThriftSighting } from '../types/thriftSession';

const sg = (o: Record<string, unknown>) => ({ id: 1, title: 'x', photos: [], ...o } as unknown as ThriftSighting);

describe('countQueued', () => {
  it('counts shots without an analysis entry', () => {
    const shots = [{ id: 'a', dataUrl: '' }, { id: 'b', dataUrl: '' }, { id: 'c', dataUrl: '' }];
    expect(countQueued(shots, { a: { status: 'done' }, b: { status: 'failed' } })).toBe(1);
  });
});

describe('filterAndSortResults', () => {
  const rs = [
    sg({ id: 1, title: 'Beta', category: 'AUDIO', matchScore: 0.2 }),
    sg({ id: 2, title: 'Alpha', category: 'PRINT', matchScore: 0.9 }),
    sg({ id: 3, title: 'Gamma', category: 'AUDIO' }),
  ];
  it('sorts by match score desc by default, treating missing as 0', () => {
    expect(filterAndSortResults(rs, 'ALL', '', 'MATCH').map((r) => r.id)).toEqual([2, 1, 3]);
  });
  it('sorts by title', () => {
    expect(filterAndSortResults(rs, 'ALL', '', 'TITLE').map((r) => r.id)).toEqual([2, 1, 3]);
  });
  it('filters by category and case-insensitive trimmed search', () => {
    expect(filterAndSortResults(rs, 'AUDIO', '', 'MATCH').map((r) => r.id)).toEqual([1, 3]);
    expect(filterAndSortResults(rs, 'ALL', '  ALPH ', 'MATCH').map((r) => r.id)).toEqual([2]);
  });
  it('does not mutate the input order', () => {
    const copy = [...rs];
    filterAndSortResults(rs, 'ALL', '', 'TITLE');
    expect(rs).toEqual(copy);
  });
});

describe('getAvailableCategories', () => {
  it('returns the distinct categories present, skipping unset', () => {
    expect(getAvailableCategories([sg({ category: 'AUDIO' }), sg({ category: 'AUDIO' }), sg({}), sg({ category: 'PRINT' })]))
      .toEqual(['AUDIO', 'PRINT']);
  });
});

describe('buildOverlayItem', () => {
  const photo = { bboxX: 0.1, bboxY: 0.2, bboxW: 0.3, bboxH: 0.4 } as ThriftSighting['photos'][number];
  it('is null without a sighting or without a bbox', () => {
    expect(buildOverlayItem(null, photo)).toBeNull();
    expect(buildOverlayItem(sg({}), null)).toBeNull();
    expect(buildOverlayItem(sg({}), {} as ThriftSighting['photos'][number])).toBeNull();
  });
  it('builds the overlay item, defaulting confidence to MEDIUM', () => {
    const item = buildOverlayItem(sg({ title: 'T', ownedStatus: 'OWNED', itemId: 4 }), photo);
    expect(item).toMatchObject({ title: 'T', confidence: 'MEDIUM', bbox: { x: 0.1, y: 0.2, w: 0.3, h: 0.4 }, itemId: 4 });
  });
});
