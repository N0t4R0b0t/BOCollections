import { useEffect, useReducer, useRef, useState } from 'react';
import { Camera as CameraIcon, Upload } from 'lucide-react';
import { ShelfCameraView } from './ShelfCameraView';
import { ShelfStatusLog } from './ShelfStatusLog';
import { ShelfPhotoCarousel } from './ShelfPhotoCarousel';
import { FoundItemsList } from './FoundItemsList';
import { SightingDetailOverlay } from './SightingDetailOverlay';
import { PhotoLightbox } from '../ui/PhotoLightbox';
import { useCamera } from '../../hooks/useCamera';
import { apiClient } from '../../api/apiClient';
import { apiError } from '../../utils/apiError';
import { mediaUrl } from '../../utils/mediaUrl';
import { fileToShot } from '../../utils/fileToShot';
import { initialShelfState, shelfReducer, type Shot } from '../../utils/shelfReducer';
import { buildOverlayItem, countQueued, filterAndSortResults, getAvailableCategories } from '../../utils/shelfResults';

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

export function ShelfModePanel({ sessionId }: { sessionId: number }) {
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
  // No shotAnalysis entry = still queued server-side (or not yet persisted at all) — see the poll
  // effect above for how entries get set.
  const queuedCount = countQueued(shots, shotAnalysis);

  const selectedSighting = results.find((r) => r.id === selectedSightingId) ?? null;
  const selectedPhoto = selectedSighting?.photos[selectedPhotoIndex] ?? null;
  const overlayItem = buildOverlayItem(selectedSighting, selectedPhoto);

  const availableCategories = getAvailableCategories(results);
  const filteredResults = filterAndSortResults(results, categoryFilter, searchQuery, sortBy);

  if (view === 'CAMERA') {
    return (
      <ShelfCameraView
        videoRef={videoRef}
        cameraReady={cameraReady}
        cameraError={cameraError}
        flash={flash}
        cameraShots={cameraShots}
        dispatch={dispatch}
        shoot={shoot}
        finishCamera={finishCamera}
      />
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

      <ShelfStatusLog queuedCount={queuedCount} shotsCount={shots.length} statusLog={statusLog} logOpen={logOpen} dispatch={dispatch} />

      <ShelfPhotoCarousel
        shots={shots}
        shotAnalysis={shotAnalysis}
        reprocessingAll={reprocessingAll}
        reprocessAll={reprocessAll}
        removeShot={removeShot}
        retryShot={retryShot}
        dispatch={dispatch}
      />

      <FoundItemsList
        results={results}
        filteredResults={filteredResults}
        availableCategories={availableCategories}
        itemCovers={itemCovers}
        searchQuery={searchQuery}
        categoryFilter={categoryFilter}
        sortBy={sortBy}
        dispatch={dispatch}
      />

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

      <SightingDetailOverlay
        selectedSighting={selectedSighting}
        selectedPhoto={selectedPhoto}
        overlayItem={overlayItem}
        selectedPhotoIndex={selectedPhotoIndex}
        dispatch={dispatch}
      />
    </div>
  );
}
