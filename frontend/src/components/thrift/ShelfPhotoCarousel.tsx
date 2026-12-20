import type { Dispatch } from 'react';
import { X, Check, AlertTriangle, Clock, Camera as CameraIcon, RefreshCw } from 'lucide-react';
import type { ShelfAction, Shot, ShotAnalysisStatus } from '../../utils/shelfReducer';

interface Props {
  shots: Shot[];
  shotAnalysis: Record<string, ShotAnalysisStatus>;
  reprocessingAll: boolean;
  reprocessAll: () => Promise<void>;
  removeShot: (shot: Shot) => void;
  retryShot: (shot: Shot) => void;
  dispatch: Dispatch<ShelfAction>;
}

export function ShelfPhotoCarousel({ shots, shotAnalysis, reprocessingAll, reprocessAll, removeShot, retryShot, dispatch }: Props) {
  return (
    <>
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
    </>
  );
}
