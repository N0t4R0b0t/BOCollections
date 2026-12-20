import { beforeEach, describe, expect, it, vi } from 'vitest';
import { downscaleJpeg } from './downscaleImage';

// jsdom neither decodes images nor implements canvas, so both are faked: FakeImage "loads"
// whatever size the test asks for, and the canvas 2d context / toDataURL are spied.
let nextImage: { width: number; height: number } | 'error';
const loadedSrcs: string[] = [];

class FakeImage {
  onload: (() => void) | null = null;
  onerror: (() => void) | null = null;
  naturalWidth = 0;
  naturalHeight = 0;
  set src(value: string) {
    loadedSrcs.push(value);
    queueMicrotask(() => {
      if (nextImage === 'error') {
        this.onerror?.();
      } else {
        this.naturalWidth = nextImage.width;
        this.naturalHeight = nextImage.height;
        this.onload?.();
      }
    });
  }
}

const drawImage = vi.fn();

function fakeCanvas({ context = true } = {}) {
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockImplementation(
    (() => (context ? { drawImage } : null)) as unknown as HTMLCanvasElement['getContext'],
  );
  return vi
    .spyOn(HTMLCanvasElement.prototype, 'toDataURL')
    .mockReturnValue('data:image/jpeg;base64,RESIZED');
}

describe('downscaleJpeg', () => {
  beforeEach(() => {
    vi.stubGlobal('Image', FakeImage);
    loadedSrcs.length = 0;
    drawImage.mockReset();
  });

  it('loads the input as a JPEG data URL', async () => {
    nextImage = { width: 10, height: 10 };
    await downscaleJpeg('ORIGINAL', 100);
    expect(loadedSrcs).toEqual(['data:image/jpeg;base64,ORIGINAL']);
  });

  it('scales a landscape image so its width matches maxDimension', async () => {
    nextImage = { width: 4000, height: 3000 };
    const toDataURL = fakeCanvas();
    await expect(downscaleJpeg('ORIGINAL', 1000)).resolves.toBe('RESIZED');
    expect(drawImage).toHaveBeenCalledWith(expect.any(FakeImage), 0, 0, 1000, 750);
    expect(toDataURL).toHaveBeenCalledWith('image/jpeg', 0.85);
  });

  it('scales a portrait image by its height and rounds the other side', async () => {
    nextImage = { width: 1001, height: 3000 };
    fakeCanvas();
    await downscaleJpeg('ORIGINAL', 1500);
    expect(drawImage).toHaveBeenCalledWith(expect.any(FakeImage), 0, 0, 501, 1500);
  });

  it('passes a custom JPEG quality through', async () => {
    nextImage = { width: 2000, height: 2000 };
    const toDataURL = fakeCanvas();
    await downscaleJpeg('ORIGINAL', 500, 0.6);
    expect(toDataURL).toHaveBeenCalledWith('image/jpeg', 0.6);
  });

  it('returns the input untouched when it is already small enough', async () => {
    nextImage = { width: 800, height: 600 };
    const toDataURL = fakeCanvas();
    await expect(downscaleJpeg('ORIGINAL', 800)).resolves.toBe('ORIGINAL');
    expect(drawImage).not.toHaveBeenCalled();
    expect(toDataURL).not.toHaveBeenCalled();
  });

  it('rejects when no 2d context is available', async () => {
    nextImage = { width: 4000, height: 3000 };
    fakeCanvas({ context: false });
    await expect(downscaleJpeg('ORIGINAL', 1000)).rejects.toThrow('Could not get 2d context');
  });

  it('rejects when the image cannot be decoded', async () => {
    nextImage = 'error';
    await expect(downscaleJpeg('GARBAGE', 1000)).rejects.toThrow('Failed to load image for downscale');
  });
});
