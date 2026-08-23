import { useEffect, useReducer, useRef, useState } from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import {
  X, ShoppingBag, Camera as CameraIcon, ChevronLeft, ChevronRight,
  Upload, Search, ArrowUpDown, ChevronDown, ChevronUp, Check, AlertTriangle, Loader2, Clock,
} from 'lucide-react';
import { AppLayout } from '../components/layout/AppLayout';
import { CameraPreview } from '../components/scanner/CameraPreview';
import { ThriftResultOverlay } from '../components/thrift/ThriftResultOverlay';
import { BboxThumbnail } from '../components/thrift/BboxThumbnail';
import { ThriftItemCard } from '../components/thrift/ThriftItemCard';
import { Spinner } from '../components/ui/Spinner';
import { PhotoLightbox } from '../components/ui/PhotoLightbox';
import { useCamera } from '../hooks/useCamera';
import { useHeldItemLoop } from '../hooks/useHeldItemLoop';
import { useCollectionStore } from '../store/collectionStore';
import { apiClient } from '../api/apiClient';
import { apiError } from '../utils/apiError';
import { withSlowNotice } from '../utils/withSlowNotice';
import { mediaUrl } from '../utils/mediaUrl';
import { CATEGORY_LABELS } from '../types';
import { OWNED_STATUS_COLOR, OWNED_STATUS_LABEL } from '../types/thrift';
import type { MediaCategory } from '../types';
import type { ThriftItem } from '../types/thrift';
import type { ThriftSession, ThriftSighting } from '../types/thriftSession';

type Mode = 'SHELF' | 'HELD_ITEM';
type ShelfView = 'TRIP' | 'CAMERA';
const STILL_WORKING_MESSAGE = 'Still working — this can take a while with the current AI model…';
// Downscaled the same way bulk-scan mode's capture loop does — plenty for the vision model, a
// fraction of the upload/inference cost of a full-resolution phone photo, which matters more
// here than anywhere else: every extra second per shelf is real browsing time lost in-store.
const VISION_MAX_DIMENSION = 1024;
// A brief settle delay before grabbing the camera — mirrors useHeldItemLoop's own handoff
// discipline. Switching tabs from held-item mode (or a fast re-entry into shelf mode) may not
// have fully released the camera hardware yet; "could not start video source" is Android's raw
// NotReadableError surfacing exactly that race (see CLAUDE.md's native camera section).
const CAMERA_SETTLE_MS = 400;
// One retry per photo before giving up on it — a single flaky vision call shouldn't silently
// abort the rest of the batch, and most transient failures (a slow/timed-out Ollama call) succeed
// on a second attempt without the user needing to notice or intervene.
const ANALYZE_MAX_ATTEMPTS = 2;

export function ThriftCapturePage() {
  const { sessionId } = useParams<{ sessionId: string }>();
  const navigate = useNavigate();
  const id = Number(sessionId);

  const { collections, fetchCollections } = useCollectionStore();
  const [session, setSession] = useState<ThriftSession | null>(null);
  const [mode, setMode] = useState<Mode>('SHELF');

  useEffect(() => {
    fetchCollections();
    apiClient.getThriftSession(id).then((r) => setSession(r.data)).catch(() => {});
  }, [id, fetchCollections]);

  const collectionIds = collections.map((c) => c.id);

  return (
    <AppLayout>
      <div className="flex flex-col h-full min-h-[calc(100vh-4rem)]">
        <div className="flex items-center justify-between px-4 py-3 border-b border-gray-200 dark:border-gray-700 bg-white dark:bg-gray-800">
          <div className="flex items-center gap-2 text-gray-900 dark:text-gray-100">
            <ShoppingBag size={18} className="text-indigo-600 dark:text-indigo-400" />
            <span className="font-semibold text-sm">{session?.location || 'Thrifting'}</span>
          </div>
          <button onClick={() => navigate('/thrift')} className="text-gray-400 dark:text-gray-500 hover:text-gray-600 p-1">
            <X size={20} />
          </button>
        </div>

        <div className="flex border-b border-gray-200 dark:border-gray-700 bg-white dark:bg-gray-800">
          <button
            onClick={() => setMode('SHELF')}
            className={`flex-1 py-2.5 text-sm font-medium transition-colors ${mode === 'SHELF' ? 'text-indigo-600 dark:text-indigo-400 border-b-2 border-indigo-600 dark:border-indigo-400' : 'text-gray-500 dark:text-gray-400'}`}
          >
            Shelf mode
          </button>
          <button
            onClick={() => setMode('HELD_ITEM')}
            className={`flex-1 py-2.5 text-sm font-medium transition-colors ${mode === 'HELD_ITEM' ? 'text-indigo-600 dark:text-indigo-400 border-b-2 border-indigo-600 dark:border-indigo-400' : 'text-gray-500 dark:text-gray-400'}`}
          >
            Held item mode
          </button>
        </div>

        {mode === 'SHELF'
          ? <ShelfModePanel sessionId={id} collectionIds={collectionIds} />
          : <HeldItemModePanel sessionId={id} collectionIds={collectionIds} />}
      </div>
    </AppLayout>
  );
}

interface Shot {
  id: string;
  dataUrl: string;
  // Present for a shot not yet persisted server-side (needed to send to analyzeShelf); absent for
  // a shot restored from the backend on mount, which is already durably saved and doesn't need
  // re-sending.
  base64?: string;
  // Set once ThriftShelfPhoto persistence succeeds (see persistShots) — lets REMOVE_SHOT clean up
  // the server-side row too, and lets LOAD_SHOTS on mount dedupe against shots already in state.
  photoId?: number;
}

interface StatusLogEntry {
  id: string;
  text: string;
}

// Keeps the log panel's scroll area bounded — this is a running activity log for the whole trip,
// not just the current analyze pass, so it grows across camera/upload rounds without this cap.
const STATUS_LOG_LIMIT = 50;

interface AnalyzeProgress {
  current: number;
  total: number;
}

/** Per-shot AI-vision outcome, shown as a badge on that shot's carousel thumbnail. `foundCount`
 * is only known for shots analyzed this session (restored shots were already analyzed as part of
 * whatever earlier persist+analyze pass created them, but the frontend has no way to look that
 * count back up after a remount — see LOAD_SHOTS — so they render 'done' with no count). */
type ShotAnalysisStatus =
  | { status: 'pending' }
  | { status: 'analyzing' }
  | { status: 'done'; foundCount?: number }
  | { status: 'error' };

interface ShelfState {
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
  analyzing: boolean;
  analyzeProgress: AnalyzeProgress | null;
  slowNotice: boolean;
  errorMsg: string | null;
  statusLog: StatusLogEntry[];
  logOpen: boolean;
  lightboxIndex: number | null;
  selectedSightingId: number | null;
  selectedPhotoIndex: number;
  flash: boolean;
  searchQuery: string;
  categoryFilter: MediaCategory | 'ALL';
  sortBy: 'MATCH' | 'TITLE';
}

type ShelfAction =
  | { type: 'OPEN_CAMERA' }
  | { type: 'CANCEL_CAMERA' }
  | { type: 'ADD_CAMERA_SHOT'; shot: Shot }
  | { type: 'REMOVE_CAMERA_SHOT'; id: string }
  | { type: 'FLASH_OFF' }
  | { type: 'FINISH_CAMERA' }
  | { type: 'ADD_UPLOADED_SHOTS'; shots: Shot[] }
  | { type: 'REMOVE_SHOT'; id: string }
  | { type: 'SET_SHOT_PHOTO_ID'; localId: string; photoId: number }
  | { type: 'LOAD_SHOTS'; shots: Shot[] }
  | { type: 'LOAD_RESULTS'; results: ThriftSighting[] }
  | { type: 'SET_SHOT_STATUS'; localId: string; entry: ShotAnalysisStatus }
  | { type: 'SET_ITEM_COVER'; itemId: number; coverUrl: string | null }
  | { type: 'START_ANALYZE'; total: number }
  | { type: 'ANALYZE_PROGRESS'; current: number; results: ThriftSighting[] }
  | { type: 'FINISH_ANALYZE' }
  | { type: 'ANALYZE_ERROR'; errorMsg: string }
  | { type: 'CAPTURE_ERROR'; errorMsg: string }
  | { type: 'SLOW_NOTICE' }
  | { type: 'LOG'; text: string }
  | { type: 'TOGGLE_LOG' }
  | { type: 'OPEN_LIGHTBOX'; index: number }
  | { type: 'CLOSE_LIGHTBOX' }
  | { type: 'SELECT_SIGHTING'; id: number | null }
  | { type: 'SELECT_PHOTO'; index: number }
  | { type: 'SET_SEARCH'; q: string }
  | { type: 'SET_CATEGORY_FILTER'; category: MediaCategory | 'ALL' }
  | { type: 'SET_SORT'; sortBy: 'MATCH' | 'TITLE' };

const initialShelfState: ShelfState = {
  view: 'TRIP', shots: [], cameraShots: [], results: [],
  shotAnalysis: {}, itemCovers: {},
  analyzing: false, analyzeProgress: null, slowNotice: false, errorMsg: null,
  statusLog: [], logOpen: false,
  lightboxIndex: null, selectedSightingId: null, selectedPhotoIndex: 0, flash: false,
  searchQuery: '', categoryFilter: 'ALL', sortBy: 'MATCH',
};

/** Newly-touched sightings replace their prior entry (fresh score/photos) or get appended;
 * anything from an earlier analyze pass this session that wasn't touched again stays put. Always
 * re-sorted by matchScore desc so each new analyze pass naturally re-ranks the combined list. */
function mergeResults(existing: ThriftSighting[], incoming: ThriftSighting[]): ThriftSighting[] {
  const byId = new Map(existing.map((s) => [s.id, s]));
  for (const s of incoming) byId.set(s.id, s);
  return [...byId.values()].sort((a, b) => (b.matchScore ?? 0) - (a.matchScore ?? 0));
}

function shelfReducer(state: ShelfState, action: ShelfAction): ShelfState {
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
    case 'LOAD_SHOTS': {
      // Dedupe against whatever's already in state by photoId — a fast remount could otherwise
      // race this fetch against a still-in-flight persistShots() call for the same photo.
      const existingPhotoIds = new Set(state.shots.map((s) => s.photoId).filter((id): id is number => id != null));
      const restored = action.shots.filter((s) => s.photoId == null || !existingPhotoIds.has(s.photoId));
      // Restored shots were necessarily analyzed already (persistence only ever happens alongside
      // analysis in this flow) — mark them 'done' with no count rather than leaving them looking
      // permanently unprocessed.
      const restoredAnalysis = Object.fromEntries(restored.map((s) => [s.id, { status: 'done' as const }]));
      return { ...state, shots: [...state.shots, ...restored], shotAnalysis: { ...state.shotAnalysis, ...restoredAnalysis } };
    }
    case 'LOAD_RESULTS':
      return { ...state, results: mergeResults(state.results, action.results) };
    case 'SET_SHOT_STATUS':
      return { ...state, shotAnalysis: { ...state.shotAnalysis, [action.localId]: action.entry } };
    case 'SET_ITEM_COVER':
      return { ...state, itemCovers: { ...state.itemCovers, [action.itemId]: action.coverUrl } };
    case 'START_ANALYZE':
      return { ...state, analyzing: true, analyzeProgress: { current: 0, total: action.total }, errorMsg: null, slowNotice: false };
    case 'ANALYZE_PROGRESS':
      return {
        ...state,
        analyzeProgress: state.analyzeProgress ? { ...state.analyzeProgress, current: action.current } : null,
        results: mergeResults(state.results, action.results),
      };
    case 'FINISH_ANALYZE':
      return { ...state, analyzing: false, analyzeProgress: null, slowNotice: false };
    case 'ANALYZE_ERROR':
      return { ...state, analyzing: false, analyzeProgress: null, errorMsg: action.errorMsg };
    case 'CAPTURE_ERROR':
      return { ...state, errorMsg: action.errorMsg };
    case 'SLOW_NOTICE':
      return { ...state, slowNotice: true };
    case 'LOG':
      return { ...state, statusLog: [...state.statusLog, { id: crypto.randomUUID(), text: action.text }].slice(-STATUS_LOG_LIMIT) };
    case 'TOGGLE_LOG':
      return { ...state, logOpen: !state.logOpen };
    case 'OPEN_LIGHTBOX':
      return { ...state, lightboxIndex: action.index };
    case 'CLOSE_LIGHTBOX':
      return { ...state, lightboxIndex: null };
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

/** Reads a File as a data URL, then downscales it onto a canvas the same way a live camera
 * capture already is (see useCamera.captureFrame) — an uploaded photo straight off a phone's
 * camera roll can easily be 4000px+ on a side, which is wasted upload/inference cost for a vision
 * model that gains nothing beyond VISION_MAX_DIMENSION. */
function fileToShot(file: File): Promise<Shot> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onerror = () => reject(reader.error ?? new Error('Failed to read file'));
    reader.onload = () => {
      const img = new Image();
      img.onerror = () => reject(new Error('Failed to decode image'));
      img.onload = () => {
        let { width, height } = img;
        if (width > VISION_MAX_DIMENSION || height > VISION_MAX_DIMENSION) {
          const scale = VISION_MAX_DIMENSION / Math.max(width, height);
          width = Math.round(width * scale);
          height = Math.round(height * scale);
        }
        const canvas = document.createElement('canvas');
        canvas.width = width;
        canvas.height = height;
        const ctx = canvas.getContext('2d');
        if (!ctx) { reject(new Error('Canvas unavailable')); return; }
        ctx.drawImage(img, 0, 0, width, height);
        const dataUrl = canvas.toDataURL('image/jpeg', 0.85);
        resolve({ id: crypto.randomUUID(), dataUrl, base64: dataUrl.split(',')[1] ?? '' });
      };
      img.src = reader.result as string;
    };
    reader.readAsDataURL(file);
  });
}

function ShelfModePanel({ sessionId, collectionIds }: { sessionId: number; collectionIds: number[] }) {
  const videoRef = useRef<HTMLVideoElement>(null);
  const { ready: cameraReady, error: cameraError, start: startCamera, stop: stopCamera, captureFrame } = useCamera(videoRef);
  const fileInputRef = useRef<HTMLInputElement>(null);

  const [
    {
      view, shots, cameraShots, results, shotAnalysis, itemCovers, analyzing, analyzeProgress, slowNotice, errorMsg,
      statusLog, logOpen, lightboxIndex, selectedSightingId, selectedPhotoIndex, flash,
      searchQuery, categoryFilter, sortBy,
    },
    dispatch,
  ] = useReducer(shelfReducer, initialShelfState);

  // Restores both "Found items" and the raw photo carousel after leaving and re-entering a trip
  // (nav away, screen lock causing the WebView to suspend/reload, app killed in the background,
  // etc.) — sightings and (now) shelf photos are both real DB rows, so a fresh mount can just
  // re-fetch them instead of starting from an empty reducer. Only an in-progress, not-yet-"Done"
  // camera batch (cameraShots) is still unrecoverable — see persistShots.
  useEffect(() => {
    apiClient.getThriftSightings(sessionId)
      .then((res) => {
        if (res.data.length > 0) {
          dispatch({ type: 'LOAD_RESULTS', results: res.data });
          dispatch({ type: 'LOG', text: `Resumed trip — ${res.data.length} item${res.data.length !== 1 ? 's' : ''} found so far.` });
        }
      })
      .catch(() => {});
    apiClient.getThriftShelfPhotos(sessionId)
      .then((res) => {
        if (res.data.length > 0) {
          dispatch({
            type: 'LOAD_SHOTS',
            shots: res.data.map((p) => ({ id: `shelf-${p.id}`, dataUrl: mediaUrl(p.url) ?? '', photoId: p.id })),
          });
        }
      })
      .catch(() => {});
  }, [sessionId]);

  // Camera only runs while the camera screen is actually open — no continuous getUserMedia the
  // rest of the time on the trip page, matching CLAUDE.md's native camera contention discipline.
  useEffect(() => {
    if (view !== 'CAMERA') return;
    const t = setTimeout(() => startCamera('environment'), CAMERA_SETTLE_MS);
    return () => { clearTimeout(t); stopCamera(); };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [view]);

  // Fetches the real catalogue cover for any OWNED/DIFFERENT_VERSION result (the only ones with a
  // real itemId) so the found-items list can show the actual item photo instead of a cropped
  // shelf-photo thumbnail. Only fires for itemIds not already in itemCovers, so a re-render from
  // an unrelated state change (e.g. search/sort) never re-fetches anything.
  useEffect(() => {
    const missingIds = [...new Set(results.map((r) => r.itemId).filter((id): id is number => id != null))]
      .filter((id) => !(id in itemCovers));
    for (const id of missingIds) {
      apiClient.getItem(id)
        .then((res) => dispatch({ type: 'SET_ITEM_COVER', itemId: id, coverUrl: res.data.coverUrl ?? null }))
        .catch(() => dispatch({ type: 'SET_ITEM_COVER', itemId: id, coverUrl: null }));
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [results]);

  // Sent one photo per request (rather than the whole batch in one call) specifically so the UI
  // can show real "processed X of Y" progress — the backend has no progress-push mechanism
  // (no SSE/WebSocket anywhere in this app), and analyzeShelf's per-photo loop is otherwise
  // entirely server-internal and invisible to the client. Slower than one batched request by a
  // few request round-trips, but negligible next to per-photo vision inference time.
  const runAnalyze = async (newShots: Shot[]) => {
    if (newShots.length === 0) return;
    const total = newShots.length;
    dispatch({ type: 'START_ANALYZE', total });
    dispatch({ type: 'LOG', text: `Analyzing ${total} photo${total !== 1 ? 's' : ''} with AI Vision…` });
    let failures = 0;
    for (let i = 0; i < newShots.length; i++) {
      const shot = newShots[i];
      // runAnalyze is only ever called with freshly-captured/uploaded shots (finishCamera,
      // handleUpload) — base64 is only absent on shots restored from the backend via LOAD_SHOTS,
      // which never flow into this function.
      if (!shot.base64) continue;
      const base64 = shot.base64;
      dispatch({ type: 'SET_SHOT_STATUS', localId: shot.id, entry: { status: 'analyzing' } });

      // Isolated per-photo — a failure here (even after retrying) must not abort the rest of the
      // batch, unlike the old single try/catch wrapping the whole loop, which meant one flaky
      // photo silently stranded every photo after it with no explanation.
      let lastError: unknown = null;
      let succeeded = false;
      for (let attempt = 1; attempt <= ANALYZE_MAX_ATTEMPTS && !succeeded; attempt++) {
        try {
          const res = await withSlowNotice(
            apiClient.analyzeShelf(sessionId, [{ imageBase64: base64, imageMimeType: 'image/jpeg' }], collectionIds),
            () => dispatch({ type: 'SLOW_NOTICE' }),
          );
          dispatch({ type: 'ANALYZE_PROGRESS', current: i + 1, results: res.data });
          dispatch({ type: 'SET_SHOT_STATUS', localId: shot.id, entry: { status: 'done', foundCount: res.data.length } });
          dispatch({
            type: 'LOG',
            text: `Photo ${i + 1} of ${total}: found ${res.data.length} item${res.data.length !== 1 ? 's' : ''}`,
          });
          succeeded = true;
        } catch (e: unknown) {
          lastError = e;
          if (attempt < ANALYZE_MAX_ATTEMPTS) {
            dispatch({ type: 'LOG', text: `Photo ${i + 1} of ${total}: attempt ${attempt} failed, retrying…` });
          }
        }
      }
      if (!succeeded) {
        failures++;
        const msg = apiError(lastError, 'Analysis failed');
        dispatch({ type: 'SET_SHOT_STATUS', localId: shot.id, entry: { status: 'error' } });
        dispatch({ type: 'LOG', text: `Photo ${i + 1} of ${total}: failed after ${ANALYZE_MAX_ATTEMPTS} attempts — ${msg}` });
      }
    }
    dispatch({ type: 'FINISH_ANALYZE' });
    dispatch({
      type: 'LOG',
      text: failures === 0
        ? `Done analyzing ${total} photo${total !== 1 ? 's' : ''}.`
        : `Done analyzing ${total} photo${total !== 1 ? 's' : ''} — ${failures} failed. Tap a failed photo's badge to retry it individually.`,
    });
    if (failures > 0) {
      dispatch({ type: 'CAPTURE_ERROR', errorMsg: `${failures} photo${failures !== 1 ? 's' : ''} couldn't be analyzed — see the activity log.` });
    }
  };

  const shoot = () => {
    const base64 = captureFrame(0.85, 0, VISION_MAX_DIMENSION);
    if (!base64) {
      // Previously a silent no-op — a tap that visibly did nothing, with zero way to tell why
      // (reported live: "I take a picture and nothing happens"). Surface it to the user and log
      // the actual video-element state so a repeat is diagnosable from the Settings page's log
      // viewer instead of unreproducible.
      const video = videoRef.current;
      const diagnostics = {
        readyState: video?.readyState, videoWidth: video?.videoWidth, videoHeight: video?.videoHeight,
        cameraReady, cameraError,
      };
      console.warn('[shelf] captureFrame returned null', diagnostics);
      void apiClient.debugLog({ event: 'shelf-capture-failed', ...diagnostics });
      dispatch({ type: 'CAPTURE_ERROR', errorMsg: "Couldn't capture a photo — try again, or leave and re-enter this trip if it keeps happening." });
      return;
    }
    dispatch({ type: 'ADD_CAMERA_SHOT', shot: { id: crypto.randomUUID(), dataUrl: `data:image/jpeg;base64,${base64}`, base64 } });
    setTimeout(() => dispatch({ type: 'FLASH_OFF' }), 300);
  };

  // Persists shots to the backend the moment they're "committed" (camera "Done" or an upload
  // completing) — deliberately not the instant each shot is taken in-camera, so CANCEL_CAMERA's
  // existing "discard this batch" semantics stay correct (an in-progress camera batch the user
  // backs out of was never meant to be saved). Runs independent of/in parallel with analysis:
  // persistence isn't gated on whether AI vision finds anything, and a failure here is soft —
  // logged, not surfaced as an error — since the shot still displays fine for the rest of this
  // session even if it won't survive a reload.
  const persistShots = (newShots: Shot[]) => {
    for (const shot of newShots) {
      if (!shot.base64) continue;
      apiClient.saveThriftShelfPhoto(sessionId, shot.base64)
        .then((res) => dispatch({ type: 'SET_SHOT_PHOTO_ID', localId: shot.id, photoId: res.data.id }))
        .catch((e: unknown) => console.warn('[shelf] failed to persist shot', apiError(e, 'unknown error')));
    }
  };

  // "Done" — merge this camera session's shots into the trip's gallery and auto-analyze exactly
  // that batch. No manual Analyze button anywhere in this flow.
  const finishCamera = () => {
    const toAnalyze = cameraShots;
    dispatch({ type: 'FINISH_CAMERA' });
    persistShots(toAnalyze);
    void runAnalyze(toAnalyze);
  };

  const handleUpload = async (fileList: FileList | null) => {
    if (!fileList || fileList.length === 0) return;
    try {
      const newShots = await Promise.all(Array.from(fileList).map(fileToShot));
      dispatch({ type: 'ADD_UPLOADED_SHOTS', shots: newShots });
      persistShots(newShots);
      void runAnalyze(newShots);
    } catch (e: unknown) {
      dispatch({ type: 'CAPTURE_ERROR', errorMsg: apiError(e, "Couldn't read one of those files") });
    }
  };

  const removeShot = (shot: Shot) => {
    dispatch({ type: 'REMOVE_SHOT', id: shot.id });
    if (shot.photoId != null) {
      void apiClient.deleteThriftShelfPhoto(sessionId, shot.photoId).catch(() => {});
    }
  };

  // Re-runs analysis for exactly one failed shot — reuses runAnalyze with a single-shot batch
  // rather than duplicating its retry/status-dispatch logic. Only possible for a shot taken this
  // session (has base64) — a restored shot has none to re-send, so its badge isn't clickable.
  const retryShot = (shot: Shot) => {
    if (!shot.base64) return;
    void runAnalyze([shot]);
  };

  const downloadShot = (photo: { id: string | number; src: string }) => {
    const a = document.createElement('a');
    a.href = photo.src;
    a.download = `thrift-${photo.id}.jpg`;
    a.click();
  };

  const selectedSighting = results.find((r) => r.id === selectedSightingId) ?? null;
  const selectedPhoto = selectedSighting?.photos[selectedPhotoIndex] ?? null;
  const overlayItem: ThriftItem | null = selectedSighting && selectedPhoto?.bboxW != null
    ? {
        title: selectedSighting.title,
        artistOrAuthor: selectedSighting.artistOrAuthor,
        category: selectedSighting.category,
        format: selectedSighting.format,
        bbox: { x: selectedPhoto.bboxX ?? 0, y: selectedPhoto.bboxY ?? 0, w: selectedPhoto.bboxW ?? 0.1, h: selectedPhoto.bboxH ?? 0.1 },
        confidence: selectedSighting.confidence ?? 'MEDIUM',
        ownedStatus: selectedSighting.ownedStatus,
        itemId: selectedSighting.itemId,
      }
    : null;

  // Categories offered in the filter are only ones actually present in the results — same
  // data-driven convention as the catalogue's own filter panel, never a fixed static list that
  // could filter down to zero by construction.
  const availableCategories = [...new Set(results.map((r) => r.category).filter((c): c is MediaCategory => !!c))];
  const filteredResults = results
    .filter((r) => categoryFilter === 'ALL' || r.category === categoryFilter)
    .filter((r) => !searchQuery.trim() || r.title.toLowerCase().includes(searchQuery.trim().toLowerCase()))
    .sort((a, b) => (sortBy === 'TITLE' ? a.title.localeCompare(b.title) : (b.matchScore ?? 0) - (a.matchScore ?? 0)));

  if (view === 'CAMERA') {
    // Full-bleed over AppLayout's header/tab-bar and this page's own trip-header/mode-tabs —
    // `fixed inset-0` escapes the normal document flow to cover them, same technique
    // ScanCapturePage's fullscreen capture view uses, rather than restructuring the component
    // tree to bypass AppLayout entirely. z-[60], not z-50: AppLayout's BottomTabBar is also
    // z-50 and sits later in the DOM (a sibling of this panel, not an ancestor), so an equal
    // z-index left it winning the stacking tie and visibly peeking through underneath — confirmed
    // live, the tab bar showed through the bottom of an otherwise-fullscreen camera view.
    return (
      <div className="fixed inset-0 z-[60] bg-black overflow-hidden" style={{ paddingTop: 'env(safe-area-inset-top, 0px)', paddingBottom: 'env(safe-area-inset-bottom, 0px)' }}>
        <CameraPreview ref={videoRef} scanning={false} fill className="absolute inset-0 rounded-none" />

        {flash && <div className="absolute inset-0 bg-white pointer-events-none animate-[capture-flash_300ms_ease-out] z-10" />}

        {cameraError && (
          <div className="absolute inset-0 flex items-center justify-center bg-gray-900 p-6">
            <p className="text-red-400 text-sm text-center">{cameraError}</p>
          </div>
        )}

        <div className="absolute top-0 left-0 right-0 flex items-center justify-between p-3.5">
          <button
            onClick={() => dispatch({ type: 'CANCEL_CAMERA' })}
            title="Cancel"
            className="w-9 h-9 rounded-full bg-black/45 flex items-center justify-center text-white"
          >
            <X size={20} />
          </button>
          <div className="bg-black/45 text-white text-[13px] font-medium px-3 py-1.5 rounded-full">
            Shoot as many shelves as you like
          </div>
          <div className="w-9" />
        </div>

        <div className="absolute left-0 right-0 bottom-0 bg-gradient-to-t from-black/75 to-transparent px-4 pt-5 pb-7 flex flex-col gap-4">
          {cameraShots.length > 0 && (
            <div className="flex gap-2 overflow-x-auto">
              {cameraShots.map((s) => (
                <div key={s.id} className="relative shrink-0">
                  <img src={s.dataUrl} alt="" className="h-[52px] w-[52px] object-cover rounded-lg border-2 border-white/50" />
                  <button
                    onClick={() => dispatch({ type: 'REMOVE_CAMERA_SHOT', id: s.id })}
                    className="absolute -top-1.5 -right-1.5 bg-gray-900 text-white rounded-full w-4 h-4 flex items-center justify-center text-[10px] leading-none"
                  >
                    ×
                  </button>
                </div>
              ))}
            </div>
          )}
          <div className="flex items-center justify-between">
            <span className="w-16 text-white text-sm font-medium">
              {cameraShots.length} shot{cameraShots.length !== 1 ? 's' : ''}
            </span>
            <button
              onClick={shoot}
              disabled={!cameraReady}
              title="Shoot"
              className="w-[72px] h-[72px] rounded-full bg-white border-4 border-white/40 disabled:opacity-40 active:scale-95 transition-transform shrink-0"
            />
            <button
              onClick={finishCamera}
              disabled={cameraShots.length === 0}
              className="w-16 bg-indigo-600 text-white rounded-full px-3.5 py-2 text-sm font-semibold disabled:opacity-40 whitespace-nowrap"
            >
              Done
            </button>
          </div>
        </div>
      </div>
    );
  }

  return (
    <div className="flex-1 min-h-0 overflow-y-auto bg-gray-50 dark:bg-gray-900">
      <input
        ref={fileInputRef}
        type="file"
        accept="image/*"
        multiple
        className="hidden"
        onChange={(e) => { void handleUpload(e.target.files); e.target.value = ''; }}
      />

      {/* Capture entry point */}
      <div className="p-4 flex gap-2">
        <button
          onClick={() => dispatch({ type: 'OPEN_CAMERA' })}
          className="flex-1 flex items-center justify-center gap-2 bg-indigo-600 text-white rounded-xl py-3.5 text-sm font-semibold hover:bg-indigo-700"
        >
          <CameraIcon size={18} /> Take Photos
        </button>
        <button
          onClick={() => fileInputRef.current?.click()}
          className="flex-1 flex items-center justify-center gap-2 bg-white dark:bg-gray-800 border border-gray-300 dark:border-gray-600 text-gray-700 dark:text-gray-300 rounded-xl py-3.5 text-sm font-semibold hover:bg-gray-50 dark:hover:bg-gray-700"
        >
          <Upload size={18} /> Upload from Device
        </button>
      </div>

      {errorMsg && (
        <div className="mx-4 mb-2 bg-red-50 dark:bg-red-950 border border-red-200 dark:border-red-800 rounded-xl p-3 text-sm text-red-700 dark:text-red-400">
          {errorMsg}
        </div>
      )}

      {/* Background-activity status — mirrors bulk-scan mode's collapsible status drawer. Always
          shown once there's history to show (even after analyzing finishes) so the trip's
          activity log stays reachable, not just visible mid-analyze. */}
      {(analyzing || statusLog.length > 0) && (
        <div className="mx-4 mb-2 bg-white dark:bg-gray-800 border border-gray-200 dark:border-gray-700 rounded-xl overflow-hidden">
          <button
            onClick={() => dispatch({ type: 'TOGGLE_LOG' })}
            className="w-full flex items-center gap-2 px-3 py-2.5 text-left"
          >
            {analyzing && <Spinner size="sm" />}
            <span className="flex-1 text-sm text-gray-700 dark:text-gray-300 truncate">
              {analyzing
                ? slowNotice
                  ? STILL_WORKING_MESSAGE
                  : analyzeProgress
                    ? `Processing ${Math.min(analyzeProgress.current + 1, analyzeProgress.total)} of ${analyzeProgress.total} images with AI Vision…`
                    : 'Analysing photos…'
                : (statusLog[statusLog.length - 1]?.text ?? 'Idle')}
            </span>
            {logOpen ? <ChevronUp size={16} className="text-gray-400 dark:text-gray-500 shrink-0" /> : <ChevronDown size={16} className="text-gray-400 dark:text-gray-500 shrink-0" />}
          </button>
          {logOpen && (
            <div className="border-t border-gray-200 dark:border-gray-700 max-h-48 overflow-y-auto px-3 py-2 space-y-1.5">
              {statusLog.length === 0 ? (
                <p className="text-xs text-gray-400 dark:text-gray-500">No activity yet.</p>
              ) : (
                statusLog.map((entry) => (
                  <p key={entry.id} className="text-xs text-gray-500 dark:text-gray-400">{entry.text}</p>
                ))
              )}
            </div>
          )}
        </div>
      )}

      {/* Photo carousel */}
      {shots.length > 0 && (
        <div className="px-4 pb-2">
          <div className="text-xs font-semibold text-gray-500 dark:text-gray-400 uppercase tracking-wide mb-2">
            {shots.length} photo{shots.length !== 1 ? 's' : ''} this trip
          </div>
          <div className="flex gap-2.5 overflow-x-auto pb-1">
            {shots.map((s, i) => {
              const analysis = shotAnalysis[s.id];
              return (
                <div key={s.id} className="relative shrink-0">
                  <button onClick={() => dispatch({ type: 'OPEN_LIGHTBOX', index: i })}>
                    <img src={s.dataUrl} alt="" className="w-[72px] h-[72px] object-cover rounded-lg" />
                  </button>
                  <button
                    onClick={() => removeShot(s)}
                    title="Delete photo"
                    className="absolute -top-1.5 -right-1.5 bg-gray-900 text-white rounded-full w-5 h-5 flex items-center justify-center border-2 border-gray-50 dark:border-gray-900"
                  >
                    <X size={11} strokeWidth={3} />
                  </button>
                  {/* AI-vision status badge — no entry means not queued/analyzed yet (e.g. this
                      shot is still mid-camera-batch, before "Done"). Clickable only in the error
                      state, to retry that one photo without re-sending the whole batch. */}
                  {analysis?.status === 'analyzing' && (
                    <div title="Analyzing…" className="absolute -bottom-1.5 -right-1.5 bg-indigo-600 text-white rounded-full w-5 h-5 flex items-center justify-center border-2 border-gray-50 dark:border-gray-900">
                      <Loader2 size={11} className="animate-spin" />
                    </div>
                  )}
                  {analysis?.status === 'done' && (analysis.foundCount ?? 0) > 0 && (
                    <div title={`${analysis.foundCount} item${analysis.foundCount !== 1 ? 's' : ''} found`} className="absolute -bottom-1.5 -right-1.5 bg-emerald-600 text-white rounded-full min-w-5 h-5 px-1 flex items-center justify-center border-2 border-gray-50 dark:border-gray-900 text-[10px] font-bold">
                      {analysis.foundCount}
                    </div>
                  )}
                  {analysis?.status === 'done' && !((analysis.foundCount ?? 0) > 0) && (
                    <div title="Analyzed — nothing found" className="absolute -bottom-1.5 -right-1.5 bg-gray-400 dark:bg-gray-600 text-white rounded-full w-5 h-5 flex items-center justify-center border-2 border-gray-50 dark:border-gray-900">
                      <Check size={11} strokeWidth={3} />
                    </div>
                  )}
                  {analysis?.status === 'error' && (
                    <button
                      onClick={() => retryShot(s)}
                      title="Analysis failed — tap to retry"
                      className="absolute -bottom-1.5 -right-1.5 bg-red-600 text-white rounded-full w-5 h-5 flex items-center justify-center border-2 border-gray-50 dark:border-gray-900"
                    >
                      <AlertTriangle size={11} />
                    </button>
                  )}
                  {!analysis && (
                    <div title="Queued for AI Vision" className="absolute -bottom-1.5 -right-1.5 bg-gray-300 dark:bg-gray-600 text-gray-600 dark:text-gray-300 rounded-full w-5 h-5 flex items-center justify-center border-2 border-gray-50 dark:border-gray-900">
                      <Clock size={11} />
                    </div>
                  )}
                </div>
              );
            })}
          </div>
        </div>
      )}

      {shots.length === 0 && !analyzing && (
        <div className="flex flex-col items-center justify-center gap-2 text-center px-8 py-10 text-gray-400 dark:text-gray-500">
          <CameraIcon size={36} className="text-gray-300 dark:text-gray-600" />
          <p className="text-sm font-medium text-gray-600 dark:text-gray-400">No photos yet</p>
          <p className="text-xs leading-relaxed">Shoot a shelf or upload photos to see what's here</p>
        </div>
      )}

      {/* Found items */}
      {results.length > 0 && (
        <div className="p-4">
          <div className="flex items-center justify-between mb-2.5">
            <span className="text-[15px] font-bold text-gray-900 dark:text-gray-100">Found items</span>
            <span className="text-xs text-gray-500 dark:text-gray-400">
              {filteredResults.length} of {results.length} result{results.length !== 1 ? 's' : ''}
            </span>
          </div>

          <div className="flex gap-2 mb-3">
            <div className="flex-1 relative">
              <Search size={15} className="absolute left-2.5 top-1/2 -translate-y-1/2 text-gray-400 dark:text-gray-500" />
              <input
                value={searchQuery}
                onChange={(e) => dispatch({ type: 'SET_SEARCH', q: e.target.value })}
                placeholder="Search found items"
                className="w-full border border-gray-300 dark:border-gray-600 rounded-lg pl-8 pr-3 py-2 text-sm bg-white dark:bg-gray-800 focus:outline-none focus:ring-2 focus:ring-indigo-500"
              />
            </div>
            <button
              onClick={() => dispatch({ type: 'SET_SORT', sortBy: sortBy === 'MATCH' ? 'TITLE' : 'MATCH' })}
              title={sortBy === 'MATCH' ? 'Sorted by best match — tap for title A–Z' : 'Sorted by title — tap for best match'}
              className="w-9 h-9 shrink-0 border border-gray-300 dark:border-gray-600 rounded-lg bg-white dark:bg-gray-800 flex items-center justify-center text-gray-600 dark:text-gray-400"
            >
              <ArrowUpDown size={15} />
            </button>
          </div>

          {availableCategories.length > 1 && (
            <div className="flex gap-1.5 mb-3 overflow-x-auto">
              <button
                onClick={() => dispatch({ type: 'SET_CATEGORY_FILTER', category: 'ALL' })}
                className={`text-xs rounded-full px-2.5 py-1 font-medium whitespace-nowrap ${categoryFilter === 'ALL' ? 'bg-indigo-100 dark:bg-indigo-900 text-indigo-700 dark:text-indigo-300' : 'bg-gray-100 dark:bg-gray-700 text-gray-600 dark:text-gray-400'}`}
              >
                All categories
              </button>
              {availableCategories.map((c) => (
                <button
                  key={c}
                  onClick={() => dispatch({ type: 'SET_CATEGORY_FILTER', category: c })}
                  className={`text-xs rounded-full px-2.5 py-1 font-medium whitespace-nowrap ${categoryFilter === c ? 'bg-indigo-100 dark:bg-indigo-900 text-indigo-700 dark:text-indigo-300' : 'bg-gray-100 dark:bg-gray-700 text-gray-600 dark:text-gray-400'}`}
                >
                  {CATEGORY_LABELS[c]}
                </button>
              ))}
            </div>
          )}

          {filteredResults.length === 0 ? (
            <p className="text-sm text-gray-400 dark:text-gray-500 text-center py-8">No results match that search/filter.</p>
          ) : (
            <div className="space-y-2">
              {filteredResults.map((sighting) => {
                const previewPhoto = sighting.photos[0];
                const previewBbox = previewPhoto?.bboxW != null
                  ? { x: previewPhoto.bboxX ?? 0, y: previewPhoto.bboxY ?? 0, w: previewPhoto.bboxW, h: previewPhoto.bboxH ?? 0.1 }
                  : undefined;
                // Preference order: real catalogue cover (OWNED/DIFFERENT_VERSION, has an itemId)
                // > a title-looked-up cover the backend already fetched for anything without one
                // (see ThriftSightingResponse.coverUrl) > a cropped shelf photo as the last resort
                // for whatever neither source found anything for.
                const itemCover = sighting.itemId != null ? itemCovers[sighting.itemId] : undefined;
                const cover = itemCover ?? sighting.coverUrl;
                const subtitle = [sighting.artistOrAuthor, sighting.releaseYear, sighting.format]
                  .filter((v): v is string | number => v != null && v !== '')
                  .join(' · ');
                return (
                  <button
                    key={sighting.id}
                    onClick={() => dispatch({ type: 'SELECT_SIGHTING', id: sighting.id })}
                    className="w-full flex items-center gap-3 bg-white dark:bg-gray-800 border border-gray-200 dark:border-gray-700 rounded-xl p-3 text-left hover:bg-gray-50 dark:hover:bg-gray-700"
                  >
                    <div className="w-14 h-14 rounded-lg bg-gray-100 dark:bg-gray-700 shrink-0 overflow-hidden">
                      {cover ? (
                        <img src={mediaUrl(cover) ?? cover} alt="" className="w-full h-full object-cover" />
                      ) : (
                        previewPhoto && (
                          <BboxThumbnail
                            photoUrl={mediaUrl(previewPhoto.url) ?? ''}
                            bbox={previewBbox}
                            className="w-full h-full"
                          />
                        )
                      )}
                    </div>
                    <span className="w-2.5 h-2.5 rounded-full shrink-0" style={{ backgroundColor: OWNED_STATUS_COLOR[sighting.ownedStatus] }} />
                    <div className="flex-1 min-w-0">
                      <p className="font-medium text-gray-900 dark:text-gray-100 truncate">{sighting.title}</p>
                      {subtitle && <p className="text-xs text-gray-600 dark:text-gray-300 truncate">{subtitle}</p>}
                      <p className="text-xs text-gray-500 dark:text-gray-400">
                        {OWNED_STATUS_LABEL[sighting.ownedStatus]}
                        {sighting.photos.length > 1 ? ` · seen in ${sighting.photos.length} photos` : ''}
                      </p>
                    </div>
                  </button>
                );
              })}
            </div>
          )}
        </div>
      )}

      {lightboxIndex !== null && (
        <PhotoLightbox
          photos={shots.map((s) => ({ id: s.id, src: s.dataUrl }))}
          index={lightboxIndex}
          onIndexChange={(i) => dispatch({ type: 'OPEN_LIGHTBOX', index: i })}
          onClose={() => dispatch({ type: 'CLOSE_LIGHTBOX' })}
          onDelete={(id) => {
            const shot = shots.find((s) => s.id === id);
            if (shot) removeShot(shot);
          }}
          onDownload={downloadShot}
        />
      )}

      {selectedSighting && (
        <div className="fixed inset-0 z-40 bg-black/90 flex flex-col">
          <div className="flex items-center justify-between px-4 py-3 shrink-0">
            <span className="text-white/80 text-sm truncate">{selectedSighting.title}</span>
            <button onClick={() => dispatch({ type: 'SELECT_SIGHTING', id: null })} className="text-white/70 hover:text-white p-1 shrink-0">
              <X size={20} />
            </button>
          </div>

          <div className="flex-1 min-h-0 relative flex items-center justify-center">
            {selectedPhoto ? (
              overlayItem ? (
                <ThriftResultOverlay imageDataUrl={mediaUrl(selectedPhoto.url) ?? ''} items={[overlayItem]} selectedIndex={0} onSelect={() => {}} />
              ) : (
                <img src={mediaUrl(selectedPhoto.url)} alt="" className="max-w-full max-h-full object-contain" />
              )
            ) : (
              <p className="text-white/60 text-sm">No photo evidence for this sighting.</p>
            )}

            {selectedSighting.photos.length > 1 && (
              <>
                <button
                  onClick={() => dispatch({ type: 'SELECT_PHOTO', index: (selectedPhotoIndex - 1 + selectedSighting.photos.length) % selectedSighting.photos.length })}
                  className="absolute left-2 top-1/2 -translate-y-1/2 bg-black/50 text-white rounded-full p-2"
                >
                  <ChevronLeft size={20} />
                </button>
                <button
                  onClick={() => dispatch({ type: 'SELECT_PHOTO', index: (selectedPhotoIndex + 1) % selectedSighting.photos.length })}
                  className="absolute right-2 top-1/2 -translate-y-1/2 bg-black/50 text-white rounded-full p-2"
                >
                  <ChevronRight size={20} />
                </button>
                <div className="absolute bottom-2 left-0 right-0 text-center text-white/70 text-xs">
                  {selectedPhotoIndex + 1} / {selectedSighting.photos.length}
                </div>
              </>
            )}
          </div>

          <ThriftItemCard item={selectedSighting} onClose={() => dispatch({ type: 'SELECT_SIGHTING', id: null })} />
        </div>
      )}
    </div>
  );
}

function HeldItemModePanel({ sessionId, collectionIds }: { sessionId: number; collectionIds: number[] }) {
  const {
    videoRef, cameraError, isNative, moduleStatus, phase, statusMessage, result, flash, moveOn, identifyWithoutBarcode,
  } = useHeldItemLoop(sessionId, collectionIds);

  // On native, the ML Kit feed shows through (transparent hole) except during the brief
  // getUserMedia handoff a barcode-confirmation/OCR capture needs — see capturePhoto() in
  // useHeldItemLoop. On web there's nothing to be transparent to, so it's always opaque there.
  const transparent = isNative && phase !== 'IDENTIFYING';

  return (
    <div className="p-4 max-w-lg mx-auto w-full space-y-3">
      <div className="relative">
        <CameraPreview
          ref={videoRef}
          scanning={phase === 'IDLE' || phase === 'IDENTIFYING'}
          transparent={transparent}
          className="aspect-video"
        />
        {flash && <div className="absolute inset-0 bg-white pointer-events-none animate-[capture-flash_300ms_ease-out] rounded-xl" />}
      </div>

      {cameraError && (
        <div className="bg-red-50 dark:bg-red-950 border border-red-200 dark:border-red-800 rounded-xl p-3 text-sm text-red-700 dark:text-red-400">
          Camera error: {cameraError}
        </div>
      )}

      {(moduleStatus === 'checking' || moduleStatus === 'installing') && (
        <div className="flex items-center gap-2 bg-amber-50 dark:bg-amber-950 border border-amber-200 dark:border-amber-800 rounded-xl p-3 text-sm text-amber-700 dark:text-amber-400">
          <Spinner size="sm" />
          Preparing barcode scanner (one-time download)…
        </div>
      )}
      {moduleStatus === 'unavailable' && (
        <div className="bg-red-50 dark:bg-red-950 border border-red-200 dark:border-red-800 rounded-xl p-3 text-sm text-red-700 dark:text-red-400">
          Couldn't set up the barcode scanner on this device.
        </div>
      )}

      <div className="flex items-start gap-2 bg-gray-100 dark:bg-gray-700 rounded-xl px-4 py-2.5">
        {(phase === 'IDENTIFYING' || phase === 'CONFIRMING' || phase === 'CLASSIFYING') && <Spinner size="sm" />}
        <span className="text-sm text-gray-700 dark:text-gray-300">{statusMessage}</span>
      </div>

      {/* Native has no continuous presence signal to auto-fire OCR from (see useHeldItemLoop) —
          an item with no readable barcode needs an explicit way in instead of the web's automatic
          presence+timer trigger. */}
      {isNative && phase === 'IDLE' && (
        <button
          onClick={identifyWithoutBarcode}
          className="w-full border border-gray-300 dark:border-gray-600 text-gray-700 dark:text-gray-300 rounded-lg py-2 text-sm font-medium hover:bg-gray-50 transition-colors"
        >
          Can't read a barcode — tap to identify
        </button>
      )}

      {phase === 'RESULT' && result && (
        <ThriftItemCard item={result} onClose={moveOn} />
      )}
    </div>
  );
}
