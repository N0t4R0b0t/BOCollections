import { describe, expect, it } from 'vitest';
import {
  buildVisionDraftPatch, computeRetryExclusions, deriveMatchKind, lookupToFindingData, mergeFindings,
  parseJsonObject, visionResultToFindingData, type Finding, type FindingData,
} from './captureLoopModel';
import type { ExtractResponse, LookupResult } from '../types/scan';
import type { ScanDraft } from '../types/scanSession';

let n = 0;
function finding(source: 'BARCODE' | 'VISION', data: FindingData, extra: Partial<Finding> = {}): Finding {
  return { id: `f${n++}`, source, createdAt: n, rejected: false, data, ...extra };
}

describe('parseJsonObject', () => {
  it('parses objects and rejects everything else', () => {
    expect(parseJsonObject('{"a":1}')).toEqual({ a: 1 });
    expect(parseJsonObject(undefined)).toEqual({});
    expect(parseJsonObject('[1]')).toEqual({});
    expect(parseJsonObject('nope')).toEqual({});
  });
});

describe('mergeFindings', () => {
  it('prefers barcode over vision for identity fields', () => {
    const merged = mergeFindings([
      finding('VISION', { title: 'Vision title', publisher: 'VisPub' }),
      finding('BARCODE', { title: 'Barcode title' }),
    ]);
    expect(merged.title).toBe('Barcode title');
    expect(merged.publisher).toBe('VisPub');
  });

  it('prefers the most recent finding within a source', () => {
    const merged = mergeFindings([
      finding('BARCODE', { title: 'Old' }),
      finding('BARCODE', { title: 'New' }),
    ]);
    expect(merged.title).toBe('New');
  });

  it('ignores rejected findings', () => {
    const merged = mergeFindings([
      finding('BARCODE', { title: 'Rejected' }, { rejected: true }),
      finding('VISION', { title: 'Kept' }),
    ]);
    expect(merged.title).toBe('Kept');
  });

  it('keeps the longest description regardless of source', () => {
    const merged = mergeFindings([
      finding('BARCODE', { description: 'short' }),
      finding('VISION', { description: 'a much longer description' }),
    ]);
    expect(merged.description).toBe('a much longer description');
  });

  it('shallow-merges metadata with higher priority winning collisions', () => {
    const merged = mergeFindings([
      finding('VISION', { metadata: '{"a":"vision","b":"vision"}' }),
      finding('BARCODE', { metadata: '{"a":"barcode"}' }),
    ]);
    expect(JSON.parse(merged.metadata!)).toEqual({ a: 'barcode', b: 'vision' });
  });

  it('returns an empty object for no findings', () => {
    expect(mergeFindings([])).toEqual({});
  });
});

describe('deriveMatchKind', () => {
  const none: FindingData = {};
  it('is ALREADY_OWNED when the existing item is owned in this collection', () => {
    const merged = { existingItemId: 5, ownedInCollections: [1, 2] };
    expect(deriveMatchKind([finding('BARCODE', merged)], merged, 2))
      .toEqual({ matchKind: 'ALREADY_OWNED', alreadyOwned: true });
  });
  it('is CONFIDENT with an active barcode finding', () => {
    expect(deriveMatchKind([finding('BARCODE', none)], none, 1).matchKind).toBe('CONFIDENT');
  });
  it('is UNMATCHED with only vision, MANUAL with nothing active', () => {
    expect(deriveMatchKind([finding('VISION', none)], none, 1).matchKind).toBe('UNMATCHED');
    expect(deriveMatchKind([finding('BARCODE', none, { rejected: true })], none, 1).matchKind).toBe('MANUAL');
  });
});

describe('computeRetryExclusions', () => {
  const lookup = (source: string, externalId?: string): LookupResult => ({ source, externalId } as LookupResult);
  it('excludes a TMDB id rather than the whole source', () => {
    const f = finding('BARCODE', { barcode: '123' }, { raw: lookup('TMDB', '99') });
    expect(computeRetryExclusions([f], f.id, '123')).toEqual({ excludeSources: [], excludeExternalIds: ['99'] });
  });
  it('excludes other sources wholesale and counts earlier rejections for the same barcode', () => {
    const a = finding('BARCODE', { barcode: '123' }, { raw: lookup('DISCOGS'), rejected: true });
    const b = finding('BARCODE', { barcode: '123' }, { raw: lookup('MUSICBRAINZ') });
    const other = finding('BARCODE', { barcode: '999' }, { raw: lookup('OPEN_LIBRARY'), rejected: true });
    expect(computeRetryExclusions([a, b, other], b.id, '123').excludeSources.sort())
      .toEqual(['DISCOGS', 'MUSICBRAINZ']);
  });
  it('ignores CATALOGUE/NOT_FOUND sources', () => {
    const f = finding('BARCODE', { barcode: '123' }, { raw: lookup('CATALOGUE') });
    expect(computeRetryExclusions([f], f.id, '123')).toEqual({ excludeSources: [], excludeExternalIds: [] });
  });
});

describe('lookupToFindingData', () => {
  it('maps fields and drops CATALOGUE as an external source', () => {
    const data = lookupToFindingData({ source: 'CATALOGUE', title: 'T' } as LookupResult, '123');
    expect(data.title).toBe('T');
    expect(data.barcode).toBe('123');
    expect(data.externalSource).toBeUndefined();
    expect(lookupToFindingData({ source: 'TMDB' } as LookupResult, '1').externalSource).toBe('TMDB');
  });
});

describe('visionResultToFindingData', () => {
  it('never carries a barcode and folds notes into metadata as aiNotes', () => {
    const data = visionResultToFindingData({
      title: 'T', barcode: '000', notes: 'sticker', metadata: '{"disc":2}', visionAvailable: true,
    } as ExtractResponse);
    expect(data.barcode).toBeUndefined();
    expect(data.externalSource).toBe('AI_VISION');
    expect(JSON.parse(data.metadata!)).toEqual({ disc: 2, aiNotes: 'sticker' });
  });
  it('leaves metadata undefined when there is nothing extra', () => {
    expect(visionResultToFindingData({ visionAvailable: true } as ExtractResponse).metadata).toBeUndefined();
  });
});

describe('buildVisionDraftPatch', () => {
  const draft = (over: Partial<ScanDraft>) => ({ id: 1, ...over } as ScanDraft);
  it('only fills fields the draft lacks', () => {
    const patch = buildVisionDraftPatch(
      draft({ title: 'Barcode title', externalSource: 'TMDB' }),
      { title: 'Vision', publisher: 'Pub', visionAvailable: true } as ExtractResponse,
    );
    expect(patch).toEqual({ publisher: 'Pub' });
  });
  it('marks AI_VISION and merges metadata over the draft metadata', () => {
    const patch = buildVisionDraftPatch(
      draft({ metadata: '{"x":1}' }),
      { notes: 'n', visionAvailable: true } as ExtractResponse,
    );
    expect(patch.externalSource).toBe('AI_VISION');
    expect(JSON.parse(patch.metadata!)).toEqual({ x: 1, aiNotes: 'n' });
  });
  it('returns an empty patch when nothing applies', () => {
    expect(buildVisionDraftPatch(draft({ externalSource: 'TMDB' }), { visionAvailable: true } as ExtractResponse)).toEqual({});
  });
});
