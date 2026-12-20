import type { Shot } from './shelfReducer';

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
/** Reads a File as a data URL and (only if it exceeds UPLOAD_MAX_DIMENSION) downscales it onto a
 * canvas — kept at as close to full resolution as practical, unlike the old blanket 1024px cap,
 * so the stored photo can actually be zoomed into to read a spine/back-cover by eye. The separate,
 * more aggressively downscaled copy actually sent to the vision model is produced on demand by
 * toVisionCopy, right before each analyze call. */
export function fileToShot(file: File): Promise<Shot> {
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
