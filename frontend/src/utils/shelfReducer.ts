import type { MediaCategory } from '../types';
import type { ThriftSighting } from '../types/thriftSession';

export type ShelfView = 'TRIP' | 'CAMERA';

export interface Shot {
  id: string;
  dataUrl: string;
  // Present for a shot not yet persisted server-side (needed by persistShots to upload it);
  // absent for a shot restored from the backend, which is already durably saved and has no local
  // pixel data to re-send.
  base64?: string;
  // Set once ThriftShelfPhoto persistence succeeds (see persistShots) — lets REMOVE_SHOT clean up
  // the server-side row too, and lets SYNC_SHELF_PHOTOS dedupe against shots already in state.
  photoId?: number;
}

export interface StatusLogEntry {
  id: string;
  text: string;
}

// Keeps the log panel's scroll area bounded — this is a running activity log for the whole trip,
// not just the current analyze pass, so it grows across camera/upload rounds without this cap.
export const STATUS_LOG_LIMIT = 50;

/** Per-shot AI-vision outcome, shown as a badge on that shot's carousel thumbnail — entirely
 * server-tracked (see ThriftShelfPhotoResponse.analyzed/foundCount/failed), not something the
 * client drives itself: analysis runs continuously in the background regardless of whether this
 * page is even open (see ShelfPhotoProcessingTask), so 'queued' vs 'done' is just whatever the
 * last poll saw, not a local state machine. No 'analyzing' state — the client has no way to know
 * exactly which photo the backend is working on at any given moment, only what's finished. */
export type ShotAnalysisStatus =
  | { status: 'done'; foundCount?: number }
  | { status: 'failed' };

export interface ShelfState {
  view: ShelfView;
  // Every photo taken/uploaded this trip — persists across analyze passes (unlike the old design,
  // which cleared the batch once it was sent) so the carousel is a running gallery, matching the
  // redesign: "N photos this trip" rather than "N photos ready to send".
  shots: Shot[];
  // Shots taken during the current camera session, shown in-camera as a live thumbnail strip —
  // kept separate from `shots` until "Done" merges them in, so cancelling the camera cleanly
  // discards only this batch.
  cameraShots: Shot[];
  results: ThriftSighting[];
  // Keyed by Shot.id — see ShotAnalysisStatus. Absent entry = never analyzed (e.g. a shot that's
  // part of an in-progress camera batch, not yet committed).
  shotAnalysis: Record<string, ShotAnalysisStatus>;
  // Keyed by ThriftSighting.itemId — undefined until fetched, null once fetched-but-no-cover.
  // Only populated for OWNED/DIFFERENT_VERSION sightings (the only ones with a real itemId
  // linking to the catalogue); see the mount-triggered fetch effect below.
  itemCovers: Record<number, string | null>;
  errorMsg: string | null;
  statusLog: StatusLogEntry[];
  logOpen: boolean;
  lightboxIndex: number | null;
  // Fullscreen view of a found-item's cover thumbnail — separate from lightboxIndex (the trip
  // photo carousel) since a cover isn't one of `shots` and has no delete/download actions.
  coverLightboxUrl: string | null;
  selectedSightingId: number | null;
  selectedPhotoIndex: number;
  flash: boolean;
  searchQuery: string;
  categoryFilter: MediaCategory | 'ALL';
  sortBy: 'MATCH' | 'TITLE';
}

export type ShelfAction =
  | { type: 'OPEN_CAMERA' }
  | { type: 'CANCEL_CAMERA' }
  | { type: 'ADD_CAMERA_SHOT'; shot: Shot }
  | { type: 'REMOVE_CAMERA_SHOT'; id: string }
  | { type: 'FLASH_OFF' }
  | { type: 'FINISH_CAMERA' }
  | { type: 'ADD_UPLOADED_SHOTS'; shots: Shot[] }
  | { type: 'REMOVE_SHOT'; id: string }
  | { type: 'SET_SHOT_PHOTO_ID'; localId: string; photoId: number }
  // One unified sync from GET /shelf/photos — dispatched both on mount and on every poll tick.
  // Adds any not-yet-present shots (restored) AND refreshes shotAnalysis for every shot matching
  // by photoId, whether it was just restored or was taken this session and has now finished
  // processing server-side.
  // status is undefined for a still-queued photo — it still needs to appear in the carousel,
  // just with no shotAnalysis entry (renders as queued).
  | { type: 'SYNC_SHELF_PHOTOS'; photos: { photoId: number; dataUrl: string; status?: ShotAnalysisStatus }[] }
  | { type: 'LOAD_RESULTS'; results: ThriftSighting[] }
  | { type: 'SET_ITEM_COVER'; itemId: number; coverUrl: string | null }
  | { type: 'CAPTURE_ERROR'; errorMsg: string }
  | { type: 'LOG'; text: string }
  | { type: 'TOGGLE_LOG' }
  | { type: 'OPEN_LIGHTBOX'; index: number }
  | { type: 'CLOSE_LIGHTBOX' }
  | { type: 'OPEN_COVER_LIGHTBOX'; url: string }
  | { type: 'CLOSE_COVER_LIGHTBOX' }
  | { type: 'SELECT_SIGHTING'; id: number | null }
  | { type: 'SELECT_PHOTO'; index: number }
  | { type: 'SET_SEARCH'; q: string }
  | { type: 'SET_CATEGORY_FILTER'; category: MediaCategory | 'ALL' }
  | { type: 'SET_SORT'; sortBy: 'MATCH' | 'TITLE' };

export const initialShelfState: ShelfState = {
  view: 'TRIP', shots: [], cameraShots: [], results: [],
  shotAnalysis: {}, itemCovers: {},
  errorMsg: null,
  statusLog: [], logOpen: false,
  lightboxIndex: null, coverLightboxUrl: null, selectedSightingId: null, selectedPhotoIndex: 0, flash: false,
  searchQuery: '', categoryFilter: 'ALL', sortBy: 'MATCH',
};


export function shelfReducer(state: ShelfState, action: ShelfAction): ShelfState {
  switch (action.type) {
    case 'OPEN_CAMERA':
      return { ...state, view: 'CAMERA', cameraShots: [] };
    case 'CANCEL_CAMERA':
      return { ...state, view: 'TRIP', cameraShots: [] };
    case 'ADD_CAMERA_SHOT':
      return { ...state, cameraShots: [...state.cameraShots, action.shot], flash: true };
    case 'REMOVE_CAMERA_SHOT':
      return { ...state, cameraShots: state.cameraShots.filter((s) => s.id !== action.id) };
    case 'FLASH_OFF':
      return { ...state, flash: false };
    case 'FINISH_CAMERA':
      return { ...state, view: 'TRIP', shots: [...state.shots, ...state.cameraShots], cameraShots: [] };
    case 'ADD_UPLOADED_SHOTS':
      return { ...state, shots: [...state.shots, ...action.shots] };
    case 'REMOVE_SHOT':
      return { ...state, shots: state.shots.filter((s) => s.id !== action.id) };
    case 'SET_SHOT_PHOTO_ID':
      return { ...state, shots: state.shots.map((s) => (s.id === action.localId ? { ...s, photoId: action.photoId } : s)) };
    case 'SYNC_SHELF_PHOTOS': {
      const existingByPhotoId = new Map(
        state.shots.filter((s) => s.photoId != null).map((s) => [s.photoId as number, s]),
      );
      const newShots: Shot[] = [];
      // Rebuilt (not merged forward) for every localId this sync actually reports on, so a
      // failed→queued transition (e.g. after retryShot resets attempts server-side) correctly
      // clears the stale 'failed' entry instead of leaving it stuck — spreading a sparse update
      // over the old map would silently keep whatever was there before for any photo whose new
      // status is "queued" (p.status undefined), since there'd be no key to overwrite it with.
      const nextShotAnalysis = { ...state.shotAnalysis };
      for (const p of action.photos) {
        const existing = existingByPhotoId.get(p.photoId);
        const localId = existing ? existing.id : `shelf-${p.photoId}`;
        if (!existing) newShots.push({ id: localId, dataUrl: p.dataUrl, photoId: p.photoId });
        if (p.status) {
          nextShotAnalysis[localId] = p.status;
        } else {
          delete nextShotAnalysis[localId];
        }
      }
      return {
        ...state,
        shots: [...state.shots, ...newShots],
        shotAnalysis: nextShotAnalysis,
      };
    }
    case 'LOAD_RESULTS':
      // getThriftSightings always returns the session's complete, current sighting list (not a
      // partial/incremental payload) — replace outright rather than merge-by-id, so a sighting
      // that reprocessAllShelfPhotos dropped server-side actually disappears here too, instead of
      // sticking around forever because a merge only ever adds/updates and never removes.
      return { ...state, results: [...action.results].sort((a, b) => (b.matchScore ?? 0) - (a.matchScore ?? 0)) };
    case 'SET_ITEM_COVER':
      return { ...state, itemCovers: { ...state.itemCovers, [action.itemId]: action.coverUrl } };
    case 'CAPTURE_ERROR':
      return { ...state, errorMsg: action.errorMsg };
    case 'LOG':
      return { ...state, statusLog: [...state.statusLog, { id: crypto.randomUUID(), text: action.text }].slice(-STATUS_LOG_LIMIT) };
    case 'TOGGLE_LOG':
      return { ...state, logOpen: !state.logOpen };
    case 'OPEN_LIGHTBOX':
      return { ...state, lightboxIndex: action.index };
    case 'CLOSE_LIGHTBOX':
      return { ...state, lightboxIndex: null };
    case 'OPEN_COVER_LIGHTBOX':
      return { ...state, coverLightboxUrl: action.url };
    case 'CLOSE_COVER_LIGHTBOX':
      return { ...state, coverLightboxUrl: null };
    case 'SELECT_SIGHTING':
      return { ...state, selectedSightingId: action.id, selectedPhotoIndex: 0 };
    case 'SELECT_PHOTO':
      return { ...state, selectedPhotoIndex: action.index };
    case 'SET_SEARCH':
      return { ...state, searchQuery: action.q };
    case 'SET_CATEGORY_FILTER':
      return { ...state, categoryFilter: action.category };
    case 'SET_SORT':
      return { ...state, sortBy: action.sortBy };
    default:
      return state;
  }
}
