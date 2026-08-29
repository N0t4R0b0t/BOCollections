import { useEffect, useReducer, useRef, useState } from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import {
  X, ShoppingBag, Camera as CameraIcon, ChevronLeft, ChevronRight,
  Upload, Search, ArrowUpDown, ChevronDown, ChevronUp, Check, AlertTriangle, Clock, Star, RefreshCw,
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
import { mediaUrl } from '../utils/mediaUrl';
import { CATEGORY_LABELS } from '../types';
import { OWNED_STATUS_COLOR, OWNED_STATUS_LABEL } from '../types/thrift';
import type { MediaCategory } from '../types';
import type { ThriftItem } from '../types/thrift';
import type { ThriftSession, ThriftSighting } from '../types/thriftSession';

type Mode = 'SHELF' | 'HELD_ITEM';
type ShelfView = 'TRIP' | 'CAMERA';
// Shots are captured/uploaded and STORED at full resolution (so the carousel/lightbox can be
// zoomed into to read a spine or back-cover by eye) — a separate, downscaled copy is produced
// server-side just for the vision model (see ThriftSessionService.downscaleForVision), since
// analysis now runs entirely in the background there (see ShelfPhotoProcessingTask), not driven
// by this page at all.
// Uploaded camera-roll photos can be 4000px+ on a side — that's an unreasonably large base64
// payload for what's still "zoomable enough to read a spine," so uploads (unlike live camera
// captures, which are already naturally bounded by the getUserMedia stream's own resolution) get
// a generous but real cap.
const UPLOAD_MAX_DIMENSION = 3000;
// A brief settle delay before grabbing the camera — mirrors useHeldItemLoop's own handoff
// discipline. Switching tabs from held-item mode (or a fast re-entry into shelf mode) may not
// have fully released the camera hardware yet; "could not start video source" is Android's raw
// NotReadableError surfacing exactly that race (see CLAUDE.md's native camera section).
const CAMERA_SETTLE_MS = 400;
// How often the trip page polls for background-analyze progress while it's open — the backend
// has no push mechanism (no SSE/WebSocket anywhere in this app), so this is the only way the
// found-items list and per-shot badges pick up work that finished while this page (or the whole
// app) wasn't even open, e.g. the phone was locked in a pocket for a few minutes.
const POLL_INTERVAL_MS = 4000;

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
          ? <ShelfModePanel sessionId={id} />
          : <HeldItemModePanel sessionId={id} collectionIds={collectionIds} />}
      </div>
    </AppLayout>
  );
}

interface Shot {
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

interface StatusLogEntry {
  id: string;
  text: string;
}

// Keeps the log panel's scroll area bounded — this is a running activity log for the whole trip,
// not just the current analyze pass, so it grows across camera/upload rounds without this cap.
const STATUS_LOG_LIMIT = 50;

/** Per-shot AI-vision outcome, shown as a badge on that shot's carousel thumbnail — entirely
 * server-tracked (see ThriftShelfPhotoResponse.analyzed/foundCount/failed), not something the
 * client drives itself: analysis runs continuously in the background regardless of whether this
 * page is even open (see ShelfPhotoProcessingTask), so 'queued' vs 'done' is just whatever the
 * last poll saw, not a local state machine. No 'analyzing' state — the client has no way to know
 * exactly which photo the backend is working on at any given moment, only what's finished. */
type ShotAnalysisStatus =
  | { status: 'done'; foundCount?: number }
  | { status: 'failed' };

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

const initialShelfState: ShelfState = {
  view: 'TRIP', shots: [], cameraShots: [], results: [],
  shotAnalysis: {}, itemCovers: {},
  errorMsg: null,
  statusLog: [], logOpen: false,
  lightboxIndex: null, coverLightboxUrl: null, selectedSightingId: null, selectedPhotoIndex: 0, flash: false,
  searchQuery: '', categoryFilter: 'ALL', sortBy: 'MATCH',
};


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

/** Reads a File as a data URL and (only if it exceeds UPLOAD_MAX_DIMENSION) downscales it onto a
 * canvas — kept at as close to full resolution as practical, unlike the old blanket 1024px cap,
 * so the stored photo can actually be zoomed into to read a spine/back-cover by eye. The separate,
 * more aggressively downscaled copy actually sent to the vision model is produced on demand by
 * toVisionCopy, right before each analyze call. */
function fileToShot(file: File): Promise<Shot> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onerror = () => reject(reader.error ?? new Error('Failed to read file'));
    reader.onload = () => {
      const img = new Image();
      img.onerror = () => reject(new Error('Failed to decode image'));
      img.onload = () => {
        let { width, height } = img;
        if (width > UPLOAD_MAX_DIMENSION || height > UPLOAD_MAX_DIMENSION) {
          const scale = UPLOAD_MAX_DIMENSION / Math.max(width, height);
          width = Math.round(width * scale);
          height = Math.round(height * scale);
        }
        const canvas = document.createElement('canvas');
        canvas.width = width;
        canvas.height = height;
        const ctx = canvas.getContext('2d');
        if (!ctx) { reject(new Error('Canvas unavailable')); return; }
        ctx.drawImage(img, 0, 0, width, height);
        const dataUrl = canvas.toDataURL('image/jpeg', 0.92);
        resolve({ id: crypto.randomUUID(), dataUrl, base64: dataUrl.split(',')[1] ?? '' });
      };
      img.src = reader.result as string;
    };
    reader.readAsDataURL(file);
  });
}

function ShelfModePanel({ sessionId }: { sessionId: number }) {
  const videoRef = useRef<HTMLVideoElement>(null);
  const { ready: cameraReady, error: cameraError, start: startCamera, stop: stopCamera, captureFrame } = useCamera(videoRef);
  const fileInputRef = useRef<HTMLInputElement>(null);

  const [
    {
      view, shots, cameraShots, results, shotAnalysis, itemCovers, errorMsg,
      statusLog, logOpen, lightboxIndex, coverLightboxUrl, selectedSightingId, selectedPhotoIndex, flash,
      searchQuery, categoryFilter, sortBy,
    },
    dispatch,
  ] = useReducer(shelfReducer, initialShelfState);

  // Restores both "Found items" and the raw photo carousel after leaving and re-entering a trip
  // (nav away, screen lock causing the WebView to suspend/reload, app killed in the background,
  // etc.) — sightings and (now) shelf photos are both real DB rows, so a fresh mount can just
  // re-fetch them instead of starting from an empty reducer. Only an in-progress, not-yet-"Done"
  // camera batch (cameraShots) is still unrecoverable — see persistShots.
  // The single source of truth for shot-analysis status — analysis itself runs entirely in the
  // background on the server (see ShelfPhotoProcessingTask), continuing whether or not this page
  // (or the app at all) is open, so this page's only job is to reflect whatever's true right now:
  // once on mount, then on a fixed interval for as long as the trip page stays open. This is what
  // makes "shoot a batch, lock the phone, walk the store floor, come back a few minutes later"
  // actually work — results and per-shot badges are never something this page's own JS drove,
  // just what the last poll observed.
  useEffect(() => {
    let cancelled = false;

    const poll = () => {
      apiClient.getThriftShelfPhotos(sessionId)
        .then((res) => {
          if (cancelled || res.data.length === 0) return;
          dispatch({
            type: 'SYNC_SHELF_PHOTOS',
            photos: res.data.map((p) => ({
              photoId: p.id,
              dataUrl: mediaUrl(p.url) ?? '',
              status: p.analyzed
                ? { status: 'done' as const, foundCount: p.foundCount ?? undefined }
                : p.failed
                  ? { status: 'failed' as const }
                  : undefined,
            })),
          });
        })
        .catch(() => {});
      apiClient.getThriftSightings(sessionId)
        .then((res) => {
          if (cancelled) return;
          // No length guard here (unlike the shelf-photos poll above) — this always reflects the
          // session's complete current list, including a drop to zero after reprocessAllShelfPhotos
          // clears everything out to start over.
          dispatch({ type: 'LOAD_RESULTS', results: res.data });
        })
        .catch(() => {});
    };

    poll();
    const interval = setInterval(poll, POLL_INTERVAL_MS);
    return () => { cancelled = true; clearInterval(interval); };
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

  // Persists each shot the moment it's "committed" (camera "Done" or an upload completing) —
  // deliberately not any earlier (e.g. the instant each shot is taken in-camera), so
  // CANCEL_CAMERA's existing "discard this batch" semantics stay correct. That's this page's
  // entire involvement in analysis now — actually analyzing is the background worker's job (see
  // the poll effect above), not something triggered from here.
  const persistShots = (newShots: Shot[]) => {
    for (const shot of newShots) {
      if (!shot.base64) continue;
      apiClient.saveThriftShelfPhoto(sessionId, shot.base64)
        .then((res) => dispatch({ type: 'SET_SHOT_PHOTO_ID', localId: shot.id, photoId: res.data.id }))
        .catch((e: unknown) => console.warn('[shelf] failed to persist shot', apiError(e, 'unknown error')));
    }
  };

  const shoot = () => {
    // No maxDimension — captured at whatever resolution the camera stream itself provides (see
    // captureFrame's own doc comment: omitting it skips the downscale-on-capture step entirely).
    // The vision-sized copy is produced separately, on demand, in runAnalyze (see toVisionCopy).
    const base64 = captureFrame(0.92, 0);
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

  // "Done" — merge this camera session's shots into the trip's gallery and persist them (the
  // background worker picks up analysis on its own — see the poll effect above). Deliberately not
  // persisted any earlier than this (e.g. the instant each shot is taken in-camera), so
  // CANCEL_CAMERA's existing "discard this batch" semantics stay correct — a camera session the
  // user backs out of was never meant to be saved.
  const finishCamera = () => {
    const toSave = cameraShots;
    dispatch({ type: 'FINISH_CAMERA' });
    persistShots(toSave);
  };

  const handleUpload = async (fileList: FileList | null) => {
    if (!fileList || fileList.length === 0) return;
    try {
      const newShots = await Promise.all(Array.from(fileList).map(fileToShot));
      dispatch({ type: 'ADD_UPLOADED_SHOTS', shots: newShots });
      persistShots(newShots);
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

  // Resets the failed photo's attempt count server-side — the background worker picks it back up
  // within a poll cycle or two, at which point the badge naturally clears back to queued/done on
  // its own (no local status dispatch needed; nothing analysis-related is tracked client-side).
  const retryShot = (shot: Shot) => {
    if (shot.photoId == null) return;
    void apiClient.retryThriftShelfPhoto(sessionId, shot.photoId).catch((e: unknown) => {
      dispatch({ type: 'CAPTURE_ERROR', errorMsg: apiError(e, "Couldn't retry that photo") });
    });
  };

  // Reprocesses every persisted photo this trip — same reset as retryShot, applied session-wide.
  // Useful when older detections (e.g. bounding boxes) look off and a newer build might do
  // better; nothing local to reset here either — the next poll picks up the cleared badges.
  const [reprocessingAll, setReprocessingAll] = useState(false);
  const reprocessAll = async () => {
    if (reprocessingAll) return;
    setReprocessingAll(true);
    try {
      await apiClient.reprocessAllThriftShelfPhotos(sessionId);
      // The server just dropped every shelf-mode sighting for a clean re-run (held-item-mode
      // sightings are untouched) — reflect that immediately instead of waiting up to
      // POLL_INTERVAL_MS for the next poll to catch up.
      dispatch({ type: 'LOAD_RESULTS', results: results.filter((r) => r.sourceMode !== 'SHELF') });
    } catch (e: unknown) {
      dispatch({ type: 'CAPTURE_ERROR', errorMsg: apiError(e, "Couldn't reprocess photos") });
    } finally {
      setReprocessingAll(false);
    }
  };

  const downloadShot = (photo: { id: string | number; src: string }) => {
    const a = document.createElement('a');
    a.href = photo.src;
    a.download = `thrift-${photo.id}.jpg`;
    a.click();
  };

  // No shotAnalysis entry = still queued server-side (or not yet persisted at all) — see the poll
  // effect above for how entries get set.
  const queuedCount = shots.filter((s) => !shotAnalysis[s.id]).length;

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

      {/* Background-activity status — reflects the server-side worker's own progress (see the
          poll effect above), not anything this page drives. Shown whenever there's something
          queued or history to show, so it stays reachable across a reload/come-back-later too. */}
      {(queuedCount > 0 || statusLog.length > 0) && (
        <div className="mx-4 mb-2 bg-white dark:bg-gray-800 border border-gray-200 dark:border-gray-700 rounded-xl overflow-hidden">
          <button
            onClick={() => dispatch({ type: 'TOGGLE_LOG' })}
            className="w-full flex items-center gap-2 px-3 py-2.5 text-left"
          >
            {queuedCount > 0 && <Spinner size="sm" />}
            <span className="flex-1 text-sm text-gray-700 dark:text-gray-300 truncate">
              {queuedCount > 0
                ? `AI Vision is working through your photos — ${shots.length - queuedCount} of ${shots.length} done…`
                : (statusLog[statusLog.length - 1]?.text ?? 'Idle')}
            </span>
            {logOpen ? <ChevronUp size={16} className="text-gray-400 dark:text-gray-500 shrink-0" /> : <ChevronDown size={16} className="text-gray-400 dark:text-gray-500 shrink-0" />}
          </button>
          {/* A real progress bar rather than just text — this trip could easily have 200+ photos
              queued (e.g. a full shelf reorganization), where a bare spinner gives no sense of how
              much is actually left. Keeps moving even while this page is closed and reopened —
              it's just reading shots.length/queuedCount, both derived from the server's own state. */}
          {queuedCount > 0 && (
            <div className="h-1 bg-gray-100 dark:bg-gray-700">
              <div
                className="h-full bg-indigo-600 dark:bg-indigo-400 transition-all duration-300"
                style={{ width: `${Math.round(((shots.length - queuedCount) / shots.length) * 100)}%` }}
              />
            </div>
          )}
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
          <div className="flex items-center justify-between mb-2">
            <div className="text-xs font-semibold text-gray-500 dark:text-gray-400 uppercase tracking-wide">
              {shots.length} photo{shots.length !== 1 ? 's' : ''} this trip
            </div>
            <button
              onClick={() => void reprocessAll()}
              disabled={reprocessingAll}
              title="Re-run AI Vision on every photo this trip — useful if results (like bounding boxes) look off"
              className="flex items-center gap-1 text-xs font-medium text-gray-500 dark:text-gray-400 hover:text-gray-700 dark:hover:text-gray-200 disabled:opacity-50"
            >
              <RefreshCw size={12} className={reprocessingAll ? 'animate-spin' : ''} />
              Reprocess all
            </button>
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
                  {/* AI-vision status badge — purely a reflection of the last poll (see the poll
                      effect above); no entry means still queued (including a shot not yet
                      persisted at all, mid-camera-batch before "Done"). */}
                  {analysis?.status === 'done' && (analysis.foundCount ?? 0) > 0 && (
                    <button
                      onClick={() => retryShot(s)}
                      title={`${analysis.foundCount} item${analysis.foundCount !== 1 ? 's' : ''} found — tap to reprocess this photo`}
                      className="absolute -bottom-1.5 -right-1.5 bg-emerald-600 text-white rounded-full min-w-5 h-5 px-1 flex items-center justify-center border-2 border-gray-50 dark:border-gray-900 text-[10px] font-bold"
                    >
                      {analysis.foundCount}
                    </button>
                  )}
                  {analysis?.status === 'done' && !((analysis.foundCount ?? 0) > 0) && (
                    <button
                      onClick={() => retryShot(s)}
                      title="Analyzed — nothing found. Tap to reprocess this photo."
                      className="absolute -bottom-1.5 -right-1.5 bg-gray-400 dark:bg-gray-600 text-white rounded-full w-5 h-5 flex items-center justify-center border-2 border-gray-50 dark:border-gray-900"
                    >
                      <Check size={11} strokeWidth={3} />
                    </button>
                  )}
                  {analysis?.status === 'failed' && (
                    <button
                      onClick={() => retryShot(s)}
                      title="AI Vision couldn't analyze this photo after several attempts — tap to retry"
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

      {shots.length === 0 && (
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
                const coverSrc = cover ? (mediaUrl(cover) ?? cover) : null;
                const subtitle = [sighting.artistOrAuthor, sighting.releaseYear, sighting.genre, sighting.publisher, sighting.format]
                  .filter((v): v is string | number => v != null && v !== '')
                  .join(' · ');
                const matchPct = sighting.matchScore != null ? Math.round(sighting.matchScore * 100) : null;
                return (
                  // A plain div, not a <button> — the cover thumbnail is its own nested button
                  // (tap it → fullscreen cover), and nested interactive elements aren't valid
                  // HTML. Clicking anywhere else on the row still opens the shelf-shot detail view.
                  <div
                    key={sighting.id}
                    onClick={() => dispatch({ type: 'SELECT_SIGHTING', id: sighting.id })}
                    className="w-full flex items-center gap-3 bg-white dark:bg-gray-800 border border-gray-200 dark:border-gray-700 rounded-xl p-3 text-left hover:bg-gray-50 dark:hover:bg-gray-700 cursor-pointer"
                  >
                    <button
                      onClick={(e) => { e.stopPropagation(); if (coverSrc) dispatch({ type: 'OPEN_COVER_LIGHTBOX', url: coverSrc }); }}
                      className="w-14 h-14 rounded-lg bg-gray-100 dark:bg-gray-700 shrink-0 overflow-hidden"
                    >
                      {coverSrc ? (
                        <img src={coverSrc} alt="" className="w-full h-full object-cover" />
                      ) : (
                        previewPhoto && (
                          <BboxThumbnail
                            photoUrl={mediaUrl(previewPhoto.url) ?? ''}
                            bbox={previewBbox}
                            className="w-full h-full"
                          />
                        )
                      )}
                    </button>
                    <span className="w-2.5 h-2.5 rounded-full shrink-0" style={{ backgroundColor: OWNED_STATUS_COLOR[sighting.ownedStatus] }} />
                    <div className="flex-1 min-w-0">
                      <p className="font-medium text-gray-900 dark:text-gray-100 truncate flex items-center gap-1">
                        {sighting.wishlistMatch && (
                          <span title={`On your wishlist: "${sighting.wishlistMatch}"`} className="shrink-0">
                            <Star size={13} className="text-amber-500 fill-amber-500" />
                          </span>
                        )}
                        <span className="truncate">{sighting.title}</span>
                      </p>
                      {subtitle && <p className="text-xs text-gray-600 dark:text-gray-300 truncate">{subtitle}</p>}
                      <p className="text-xs text-gray-500 dark:text-gray-400">
                        {OWNED_STATUS_LABEL[sighting.ownedStatus]}
                        {sighting.photos.length > 1 ? ` · seen in ${sighting.photos.length} photos` : ''}
                      </p>
                    </div>
                    {matchPct != null && (
                      <span
                        title="Collection-relevance match score"
                        className="text-xs font-semibold text-indigo-600 dark:text-indigo-400 shrink-0"
                      >
                        {matchPct}%
                      </span>
                    )}
                  </div>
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

      {coverLightboxUrl && (
        <PhotoLightbox
          photos={[{ id: 'cover', src: coverLightboxUrl }]}
          index={0}
          onIndexChange={() => {}}
          onClose={() => dispatch({ type: 'CLOSE_COVER_LIGHTBOX' })}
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
