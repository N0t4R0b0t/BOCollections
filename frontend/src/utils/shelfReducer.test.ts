import { describe, expect, it } from 'vitest';
import {
  initialShelfState, shelfReducer, STATUS_LOG_LIMIT, type ShelfAction, type ShelfState, type Shot,
} from './shelfReducer';
import type { ThriftSighting } from '../types/thriftSession';

const shot = (id: string, extra: Partial<Shot> = {}): Shot => ({ id, dataUrl: `data:${id}`, ...extra });
const sighting = (id: number, matchScore?: number) => ({ id, title: `t${id}`, matchScore } as unknown as ThriftSighting);
const run = (state: ShelfState, ...actions: ShelfAction[]) => actions.reduce(shelfReducer, state);

describe('shelfReducer camera flow', () => {
  it('opens the camera with a clean batch and cancel discards it', () => {
    const s = run(initialShelfState, { type: 'OPEN_CAMERA' }, { type: 'ADD_CAMERA_SHOT', shot: shot('a') });
    expect(s.view).toBe('CAMERA');
    expect(s.cameraShots).toHaveLength(1);
    expect(s.flash).toBe(true);
    const cancelled = shelfReducer(s, { type: 'CANCEL_CAMERA' });
    expect(cancelled.view).toBe('TRIP');
    expect(cancelled.cameraShots).toEqual([]);
    expect(cancelled.shots).toEqual([]);
  });

  it('FINISH_CAMERA merges the batch into shots and returns to TRIP', () => {
    const s = run(
      initialShelfState,
      { type: 'ADD_UPLOADED_SHOTS', shots: [shot('u')] },
      { type: 'OPEN_CAMERA' },
      { type: 'ADD_CAMERA_SHOT', shot: shot('a') },
      { type: 'ADD_CAMERA_SHOT', shot: shot('b') },
      { type: 'REMOVE_CAMERA_SHOT', id: 'a' },
      { type: 'FINISH_CAMERA' },
    );
    expect(s.view).toBe('TRIP');
    expect(s.shots.map((x) => x.id)).toEqual(['u', 'b']);
    expect(s.cameraShots).toEqual([]);
  });

  it('FLASH_OFF clears the flash', () => {
    const s = run(initialShelfState, { type: 'ADD_CAMERA_SHOT', shot: shot('a') }, { type: 'FLASH_OFF' });
    expect(s.flash).toBe(false);
  });
});

describe('shelfReducer shots', () => {
  it('sets the server photo id on the matching local shot only', () => {
    const s = run(
      initialShelfState,
      { type: 'ADD_UPLOADED_SHOTS', shots: [shot('a'), shot('b')] },
      { type: 'SET_SHOT_PHOTO_ID', localId: 'b', photoId: 7 },
    );
    expect(s.shots.map((x) => x.photoId)).toEqual([undefined, 7]);
  });

  it('removes a shot by id', () => {
    const s = run(initialShelfState, { type: 'ADD_UPLOADED_SHOTS', shots: [shot('a'), shot('b')] }, { type: 'REMOVE_SHOT', id: 'a' });
    expect(s.shots.map((x) => x.id)).toEqual(['b']);
  });
});

describe('shelfReducer SYNC_SHELF_PHOTOS', () => {
  it('restores unseen photos with a shelf-<photoId> local id', () => {
    const s = shelfReducer(initialShelfState, {
      type: 'SYNC_SHELF_PHOTOS',
      photos: [{ photoId: 5, dataUrl: 'u5', status: { status: 'done', foundCount: 2 } }, { photoId: 6, dataUrl: 'u6' }],
    });
    expect(s.shots.map((x) => x.id)).toEqual(['shelf-5', 'shelf-6']);
    expect(s.shotAnalysis).toEqual({ 'shelf-5': { status: 'done', foundCount: 2 } });
  });

  it('matches an already-persisted local shot by photoId instead of duplicating it', () => {
    const start = run(
      initialShelfState,
      { type: 'ADD_UPLOADED_SHOTS', shots: [shot('local', { photoId: 9 })] },
    );
    const s = shelfReducer(start, { type: 'SYNC_SHELF_PHOTOS', photos: [{ photoId: 9, dataUrl: 'x', status: { status: 'failed' } }] });
    expect(s.shots).toHaveLength(1);
    expect(s.shotAnalysis).toEqual({ local: { status: 'failed' } });
  });

  it('clears a stale failed status when the photo goes back to queued', () => {
    const failed = shelfReducer(initialShelfState, { type: 'SYNC_SHELF_PHOTOS', photos: [{ photoId: 1, dataUrl: 'x', status: { status: 'failed' } }] });
    const requeued = shelfReducer(failed, { type: 'SYNC_SHELF_PHOTOS', photos: [{ photoId: 1, dataUrl: 'x' }] });
    expect(requeued.shotAnalysis).toEqual({});
  });

  it('leaves analysis for photos not in the sync untouched', () => {
    const a = shelfReducer(initialShelfState, { type: 'SYNC_SHELF_PHOTOS', photos: [{ photoId: 1, dataUrl: 'x', status: { status: 'failed' } }] });
    const b = shelfReducer(a, { type: 'SYNC_SHELF_PHOTOS', photos: [{ photoId: 2, dataUrl: 'y' }] });
    expect(b.shotAnalysis['shelf-1']).toEqual({ status: 'failed' });
  });
});

describe('shelfReducer results and UI state', () => {
  it('LOAD_RESULTS replaces (not merges) and sorts by match score descending', () => {
    const s1 = shelfReducer(initialShelfState, { type: 'LOAD_RESULTS', results: [sighting(1, 0.2), sighting(2, 0.9), sighting(3)] });
    expect(s1.results.map((r) => r.id)).toEqual([2, 1, 3]);
    const s2 = shelfReducer(s1, { type: 'LOAD_RESULTS', results: [sighting(4, 0.5)] });
    expect(s2.results.map((r) => r.id)).toEqual([4]);
  });

  it('LOG appends and keeps only the most recent STATUS_LOG_LIMIT entries', () => {
    let s = initialShelfState;
    for (let i = 0; i < STATUS_LOG_LIMIT + 5; i++) s = shelfReducer(s, { type: 'LOG', text: `m${i}` });
    expect(s.statusLog).toHaveLength(STATUS_LOG_LIMIT);
    expect(s.statusLog[0].text).toBe('m5');
    expect(s.statusLog[STATUS_LOG_LIMIT - 1].text).toBe(`m${STATUS_LOG_LIMIT + 4}`);
  });

  it('SELECT_SIGHTING resets the photo index', () => {
    const s = run(initialShelfState, { type: 'SELECT_PHOTO', index: 3 }, { type: 'SELECT_SIGHTING', id: 12 });
    expect(s.selectedSightingId).toBe(12);
    expect(s.selectedPhotoIndex).toBe(0);
  });

  it('toggles/opens/closes simple UI flags and sets filters', () => {
    const s = run(
      initialShelfState,
      { type: 'TOGGLE_LOG' }, { type: 'OPEN_LIGHTBOX', index: 2 }, { type: 'OPEN_COVER_LIGHTBOX', url: 'c' },
      { type: 'SET_SEARCH', q: 'abc' }, { type: 'SET_SORT', sortBy: 'TITLE' }, { type: 'SET_CATEGORY_FILTER', category: 'AUDIO' },
      { type: 'CAPTURE_ERROR', errorMsg: 'boom' }, { type: 'SET_ITEM_COVER', itemId: 3, coverUrl: null },
    );
    expect(s).toMatchObject({
      logOpen: true, lightboxIndex: 2, coverLightboxUrl: 'c', searchQuery: 'abc', sortBy: 'TITLE',
      categoryFilter: 'AUDIO', errorMsg: 'boom', itemCovers: { 3: null },
    });
    const closed = run(s, { type: 'CLOSE_LIGHTBOX' }, { type: 'CLOSE_COVER_LIGHTBOX' });
    expect(closed.lightboxIndex).toBeNull();
    expect(closed.coverLightboxUrl).toBeNull();
  });
});
