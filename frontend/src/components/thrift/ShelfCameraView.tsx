import type { Dispatch, RefObject } from 'react';
import { X } from 'lucide-react';
import { CameraPreview } from '../scanner/CameraPreview';
import type { ShelfAction, Shot } from '../../utils/shelfReducer';

interface Props {
  videoRef: RefObject<HTMLVideoElement | null>;
  cameraReady: boolean;
  cameraError: string | null;
  flash: boolean;
  cameraShots: Shot[];
  dispatch: Dispatch<ShelfAction>;
  shoot: () => void;
  finishCamera: () => void;
}

export function ShelfCameraView({ videoRef, cameraReady, cameraError, flash, cameraShots, dispatch, shoot, finishCamera }: Props) {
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
