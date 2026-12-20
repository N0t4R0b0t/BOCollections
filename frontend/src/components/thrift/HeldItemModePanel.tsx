import { CameraPreview } from '../scanner/CameraPreview';
import { ThriftItemCard } from './ThriftItemCard';
import { Spinner } from '../ui/Spinner';
import { useHeldItemLoop } from '../../hooks/useHeldItemLoop';

export function HeldItemModePanel({ sessionId, collectionIds }: { sessionId: number; collectionIds: number[] }) {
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
