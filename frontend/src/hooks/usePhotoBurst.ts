import { useCallback, useEffect, useRef, useState } from 'react';
import type { Dispatch, SetStateAction } from 'react';
import { App as CapacitorApp } from '@capacitor/app';
import { Camera, CameraResultType, CameraSource } from '@capacitor/camera';
import type { useCamera } from './useCamera';
import { apiError } from '../utils/apiError';
import type { Rotation } from '../utils/drawRotatedFrame';
import { DEFAULT_ANGLES, VISION_MAX_DIMENSION, type CapturedPhoto } from '../utils/captureLoopModel';

type CameraApi = ReturnType<typeof useCamera>;

interface PhotoBurstDeps {
  isNative: boolean;
  rotation: Rotation;
  startCamera: CameraApi['start'];
  stopCamera: CameraApi['stop'];
  captureFrame: CameraApi['captureFrame'];
  pauseDetector: () => void | Promise<unknown>;
  resumeDetector: () => void | Promise<unknown>;
  startDetector: () => void | Promise<unknown>;
  setStatusMessage: Dispatch<SetStateAction<string>>;
  setPhotos: Dispatch<SetStateAction<CapturedPhoto[]>>;
}

// Extracted verbatim from useCaptureLoop (task F5): the native camera handoff for photo bursts.
// Must be called at the position the burst code used to occupy, after useScannerBarcodeDetector.
export function usePhotoBurst({
  isNative, rotation, startCamera, stopCamera, captureFrame, pauseDetector, resumeDetector,
  startDetector, setStatusMessage, setPhotos,
}: PhotoBurstDeps) {

  // True from the first photo of a capture burst until resumeScanning() (see below) explicitly
  // ends it — lets capturePhoto skip the pause+delay handoff for every photo after the first, so
  // shooting several photos of one item back-to-back doesn't pay the ~400ms camera-release delay
  // and a full round-trip to the barcode scanner each time. Also tells the app-resume handler
  // below that the scanner being paused right now is intentional, not something to "fix". Mirrored
  // into state (inPhotoBurstRef for synchronous checks inside async flows, the state for the UI
  // to show a "resume scanning" control) rather than just one or the other.
  const inPhotoBurstRef = useRef(false);
  const [inPhotoBurst, setInPhotoBurstState] = useState(false);
  const setInPhotoBurst = useCallback((v: boolean) => {
    inPhotoBurstRef.current = v;
    setInPhotoBurstState(v);
  }, []);

  const resumeScanning = useCallback(async () => {
    if (!inPhotoBurstRef.current) return;
    setInPhotoBurst(false);
    stopCamera();
    await new Promise((resolve) => setTimeout(resolve, 400));
    try {
      await resumeDetector();
    } catch {
      try {
        await startDetector();
      } catch (e) {
        setStatusMessage(apiError(e, 'Could not restart the barcode scanner — leave and re-enter this screen'));
      }
    }
  }, [stopCamera, resumeDetector, startDetector, setInPhotoBurst, setStatusMessage]);

  useEffect(() => {
    if (!isNative) return;
    // Android can silently release the camera when the app is backgrounded (app switcher, lock
    // screen, a system permission dialog, etc.) — our JS-side `status` has no way to find out
    // this happened, so on return it still thinks it's "scanning" while the native session is
    // actually dead, leaving a black/frozen preview until the screen is manually left and
    // re-entered. Forcing a full stop+restart on every resume, regardless of what state thinks
    // it's in, means a real resume always gets a live camera back. Skipped entirely during a
    // photo-capture burst: launching the system camera app for a photo *is* an app
    // background/resume cycle, and forcing a scanner restart on every single one of those would
    // fight capturePhoto's own handoff and undo the point of not resuming between shots.
    const listenerPromise = CapacitorApp.addListener('appStateChange', ({ isActive }) => {
      if (!isActive || inPhotoBurstRef.current) return;
      void (async () => {
        try { await pauseDetector(); } catch { /* already stopped/idle — fine */ }
        await new Promise((resolve) => setTimeout(resolve, 400));
        try { await startDetector(); } catch (e) {
          setStatusMessage(apiError(e, 'Could not restart the barcode scanner — leave and re-enter this screen'));
        }
      })();
    });
    return () => { void listenerPromise.then((l) => l.remove()); };
  }, [isNative, pauseDetector, startDetector, setStatusMessage]);

  // Tapping "Capture" the first time should just open the live preview — not also take a photo
  // on that same tap, which was surprising (you'd get a photo you didn't frame yet). Actually
  // taking a shot is a separate, explicit action (the on-screen shutter or "Capture another").
  const enterPhotoMode = useCallback(async () => {
    if (inPhotoBurstRef.current) return;

    // Hand the camera from the native ML Kit scanner to getUserMedia once for the whole burst,
    // not once per photo. Same class of hardware race every other camera handoff in this file
    // has to account for (see the app-resume handler above) — getUserMedia and the ML Kit
    // scanner are still two separate camera stacks — just paid twice per burst instead of twice
    // per photo. Probes with a throwaway captureFrame() to confirm the feed actually came up
    // before committing to burst mode; falls back to the OS camera for one photo instead of
    // leaving the user stuck with a dead capture button if it didn't.
    await pauseDetector();
    await new Promise((resolve) => setTimeout(resolve, 400));
    await startCamera('environment');
    let probeOk = captureFrame(0.85, 0, VISION_MAX_DIMENSION) !== null;
    if (!probeOk) {
      await new Promise((resolve) => setTimeout(resolve, 500));
      probeOk = captureFrame(0.85, 0, VISION_MAX_DIMENSION) !== null;
    }

    if (probeOk) {
      setInPhotoBurst(true);
      setStatusMessage('Live preview ready — tap the shutter to take photos.');
      return;
    }

    stopCamera();
    setStatusMessage('Live preview unavailable — using the camera app for this photo instead.');
    try {
      // No width/height cap — this becomes a permanent gallery photo like every other capture
      // path here, not just a vision-model input (see capturePhoto/analyzePhotos above).
      const photo = await Camera.getPhoto({
        quality: 90,
        resultType: CameraResultType.Base64,
        source: CameraSource.Camera,
        saveToGallery: false,
      });
      if (photo.base64String) {
        const data = photo.base64String;
        setPhotos((prev) => [...prev, { id: crypto.randomUUID(), data, angle: DEFAULT_ANGLES[prev.length % DEFAULT_ANGLES.length] }]);
      }
    } catch (e) {
      // Cancelling the native camera UI (back button, etc.) rejects too — not an error.
      const message = e instanceof Error ? e.message : String(e);
      if (!/cancel/i.test(message)) setStatusMessage(apiError(e, 'Could not take that photo'));
    } finally {
      // Never entered burst mode (inPhotoBurstRef is still false) — this was effectively a
      // one-off single-shot capture, so the scanner needs to come back now.
      try {
        await resumeDetector();
      } catch {
        try {
          await startDetector();
        } catch (e) {
          setStatusMessage(apiError(e, 'Could not restart the barcode scanner — leave and re-enter this screen'));
        }
      }
    }
  }, [pauseDetector, startCamera, stopCamera, captureFrame, resumeDetector, startDetector, setInPhotoBurst, setStatusMessage, setPhotos]);

  const capturePhoto = useCallback(async () => {
    if (isNative) {
      if (!inPhotoBurstRef.current) {
        // Capture was somehow invoked before the live preview opened (shouldn't happen — the UI
        // gates this button on inPhotoBurst) — enter capture mode instead of silently no-op-ing.
        await enterPhotoMode();
        return;
      }
      // No maxDimension here — this frame becomes the item's own permanent gallery photo (see
      // analyzePhotos, which derives its own downscaled copy just for the vision upload), not
      // just a vision-model input, so it shouldn't be capped down to VISION_MAX_DIMENSION.
      const frame = captureFrame(0.92, 0);
      if (frame) setPhotos((prev) => [...prev, { id: crypto.randomUUID(), data: frame, angle: DEFAULT_ANGLES[prev.length % DEFAULT_ANGLES.length] }]);
      else setStatusMessage("Couldn't read a frame from the live preview — try again.");
      return;
    }
    const frame = captureFrame(0.92, rotation);
    if (frame) setPhotos((prev) => [...prev, { id: crypto.randomUUID(), data: frame, angle: DEFAULT_ANGLES[prev.length % DEFAULT_ANGLES.length] }]);
  }, [isNative, captureFrame, rotation, enterPhotoMode, setPhotos, setStatusMessage]);

  return { inPhotoBurst, resumeScanning, enterPhotoMode, capturePhoto };
}
