import { describe, expect, it } from 'vitest';
import { EXTRA_FIELDS, extraFieldRows, parseExtraMetadata } from './extraMetadata';

describe('parseExtraMetadata', () => {
  it('returns null for missing or empty input', () => {
    expect(parseExtraMetadata(undefined)).toBeNull();
    expect(parseExtraMetadata('')).toBeNull();
  });

  it('returns null for malformed JSON instead of throwing', () => {
    expect(parseExtraMetadata('{director: nope')).toBeNull();
  });

  it('returns null for JSON that is not an object', () => {
    expect(parseExtraMetadata('null')).toBeNull();
    expect(parseExtraMetadata('42')).toBeNull();
    expect(parseExtraMetadata('"text"')).toBeNull();
  });

  it('parses a metadata object', () => {
    expect(parseExtraMetadata('{"director":"Ridley Scott","runtimeMinutes":117}')).toEqual({
      director: 'Ridley Scott',
      runtimeMinutes: 117,
    });
  });
});

describe('extraFieldRows', () => {
  const rows = (meta: object) =>
    extraFieldRows(JSON.stringify(meta)).map((r) => [r.label, r.render(r.value)]);

  it('returns no rows for missing or invalid metadata', () => {
    expect(extraFieldRows(undefined)).toEqual([]);
    expect(extraFieldRows('not json')).toEqual([]);
  });

  it('renders known fields as display text', () => {
    expect(
      rows({
        director: 'Ridley Scott',
        cast: ['Harrison Ford', 'Rutger Hauer'],
        runtimeMinutes: 117,
        rating: 7.9,
        budget: 28000000,
        boxOffice: 41600000.4,
        dualSided: true,
        gatefold: false,
      }),
    ).toEqual([
      ['Director', 'Ridley Scott'],
      ['Cast', 'Harrison Ford, Rutger Hauer'],
      ['Runtime', '117 min'],
      ['Rating', '7.9 / 10'],
      ['Budget', '$28,000,000'],
      ['Box office', '$41,600,000'],
      ['Dual-sided disc', 'Yes'],
      ['Gatefold', 'No'],
    ]);
  });

  it('renders contained titles with their year when known', () => {
    expect(
      rows({ titles: [{ title: 'Free Willy', year: 1993 }, { title: 'Free Willy 2' }] }),
    ).toEqual([['Also contains', 'Free Willy (1993), Free Willy 2']]);
  });

  it('orders rows by EXTRA_FIELDS, not by JSON key order', () => {
    const labels = rows({ aiNotes: 'n', isbn: '978', tagline: 't' }).map(([label]) => label);
    expect(labels).toEqual(['Tagline', 'ISBN', 'AI notes']);
  });

  it('skips null, empty-string and empty-array values but keeps 0 and false', () => {
    expect(
      rows({ director: null, tagline: '', cast: [], pageCount: 0, dualSided: false }),
    ).toEqual([
      ['Pages', '0'],
      ['Dual-sided disc', 'No'],
    ]);
  });

  it('ignores keys it has no display field for', () => {
    expect(rows({ somethingNew: 'x' })).toEqual([]);
  });

  it('has one display field per key, with no duplicates', () => {
    const keys = EXTRA_FIELDS.map((f) => f.key);
    expect(new Set(keys).size).toBe(keys.length);
  });
});
