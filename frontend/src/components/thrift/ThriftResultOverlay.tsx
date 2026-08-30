import { useCallback, useEffect, useRef } from 'react';
import type { ThriftItem } from '../../types/thrift';
import { OWNED_STATUS_COLOR } from '../../types/thrift';

interface Props {
  imageDataUrl: string;
  items: ThriftItem[];
  selectedIndex: number | null;
  onSelect: (index: number) => void;
}

export function ThriftResultOverlay({ imageDataUrl, items, selectedIndex, onSelect }: Props) {
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const imgRef = useRef<HTMLImageElement | null>(null);

  const draw = useCallback((ctx: CanvasRenderingContext2D, img: HTMLImageElement) => {
    const { width: W, height: H } = ctx.canvas;
    ctx.clearRect(0, 0, W, H);
    ctx.drawImage(img, 0, 0, W, H);

    // Line width and font size below are all sized in absolute canvas px. The canvas is set to
    // the photo's full native resolution (often 3000-4000px for a phone photo) and then scaled
    // down to fit its container via CSS object-contain — fixed absolute sizes tuned for a
    // ~1200px-wide canvas would render as barely-visible slivers on a full-res photo. Scale every
    // size by the canvas's actual width relative to that baseline so the on-screen (post-CSS-scale)
    // appearance stays roughly constant regardless of the source photo's resolution.
    const scale = Math.max(1, W / 700);

    items.forEach((item, i) => {
      const { x, y, w, h } = item.bbox;
      const color = OWNED_STATUS_COLOR[item.ownedStatus];
      const isSelected = i === selectedIndex;

      // A circled general area rather than an arrow pointing at an exact spot — detected
      // positions are estimates, not pixel-precise, so an arrow tip promised more precision than
      // the underlying data actually has. "The item is roughly in this circle" is honest about
      // that and still enough for someone scanning the shelf to find it. A true circle (not an
      // ellipse matching the box's aspect) reads more clearly as "somewhere in here" rather than
      // implying a precise shape, and is sized off the box's larger dimension with generous
      // padding so a somewhat-off detection still lands the true item inside it.
      const centerX = (x + w / 2) * W;
      const centerY = (y + h / 2) * H;
      const pad = 1.1;
      const radius = Math.max((Math.max(w * W, h * H) / 2) * pad, 16 * scale);

      ctx.globalAlpha = 1;
      ctx.strokeStyle = color;
      ctx.lineWidth = (isSelected ? 5 : 3.5) * scale;
      ctx.beginPath();
      ctx.arc(centerX, centerY, radius, 0, Math.PI * 2);
      ctx.stroke();

      // Label chip just below the circle, or above it when there's no room below, clamped so it
      // never runs off either edge of the canvas.
      const label = item.title.length > 22 ? item.title.slice(0, 20) + '…' : item.title;
      const fontSize = 14 * scale;
      ctx.font = `bold ${fontSize}px sans-serif`;
      const textW = ctx.measureText(label).width;
      const chipH = fontSize + 10 * scale;
      const chipW = textW + 12 * scale;
      const chipX = Math.min(Math.max(centerX - textW / 2 - 6 * scale, 4 * scale), W - chipW - 4 * scale);
      const roomBelow = centerY + radius + chipH + 8 * scale < H;
      const chipY = roomBelow ? centerY + radius + 4 * scale : centerY - radius - chipH - 4 * scale;

      ctx.globalAlpha = 0.9;
      ctx.fillStyle = color;
      ctx.beginPath();
      ctx.roundRect(chipX, chipY, chipW, chipH, 6 * scale);
      ctx.fill();

      ctx.globalAlpha = 1;
      ctx.fillStyle = '#fff';
      ctx.fillText(label, chipX + 6 * scale, chipY + chipH - 7 * scale);
    });
  }, [items, selectedIndex]);

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const ctx = canvas.getContext('2d');
    if (!ctx) return;

    const img = new Image();
    imgRef.current = img;
    img.onload = () => {
      canvas.width = img.naturalWidth;
      canvas.height = img.naturalHeight;
      draw(ctx, img);
    };
    img.src = imageDataUrl;
  }, [imageDataUrl, draw]);

  function handleClick(e: React.MouseEvent<HTMLCanvasElement>) {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const rect = canvas.getBoundingClientRect();
    const scaleX = canvas.width / rect.width;
    const scaleY = canvas.height / rect.height;
    const cx = (e.clientX - rect.left) * scaleX;
    const cy = (e.clientY - rect.top) * scaleY;
    const W = canvas.width;
    const H = canvas.height;

    // Hit-test against the same padded circle that's actually drawn (see draw()), in reverse
    // order so top-most (last drawn) wins.
    const scale = Math.max(1, W / 700);
    const pad = 2.2;
    for (let i = items.length - 1; i >= 0; i--) {
      const { x, y, w, h } = items[i].bbox;
      const centerX = (x + w / 2) * W;
      const centerY = (y + h / 2) * H;
      const radius = Math.max((Math.max(w * W, h * H) / 2) * pad, 32 * scale);
      const dx = cx - centerX;
      const dy = cy - centerY;
      if (dx * dx + dy * dy <= radius * radius) {
        onSelect(i);
        return;
      }
    }
    onSelect(-1);
  }

  return (
    <canvas
      ref={canvasRef}
      onClick={handleClick}
      className="w-full h-full object-contain cursor-pointer"
      style={{ display: 'block' }}
    />
  );
}
