import type { Dispatch } from 'react';
import { ChevronDown, ChevronUp } from 'lucide-react';
import { Spinner } from '../ui/Spinner';
import type { ShelfAction, StatusLogEntry } from '../../utils/shelfReducer';

interface Props {
  queuedCount: number;
  shotsCount: number;
  statusLog: StatusLogEntry[];
  logOpen: boolean;
  dispatch: Dispatch<ShelfAction>;
}

export function ShelfStatusLog({ queuedCount, shotsCount, statusLog, logOpen, dispatch }: Props) {
  return (
    <>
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
                ? `AI Vision is working through your photos — ${shotsCount - queuedCount} of ${shotsCount} done…`
                : (statusLog[statusLog.length - 1]?.text ?? 'Idle')}
            </span>
            {logOpen ? <ChevronUp size={16} className="text-gray-400 dark:text-gray-500 shrink-0" /> : <ChevronDown size={16} className="text-gray-400 dark:text-gray-500 shrink-0" />}
          </button>
          {/* A real progress bar rather than just text — this trip could easily have 200+ photos
              queued (e.g. a full shelf reorganization), where a bare spinner gives no sense of how
              much is actually left. Keeps moving even while this page is closed and reopened —
              it's just reading shotsCount/queuedCount, both derived from the server's own state. */}
          {queuedCount > 0 && (
            <div className="h-1 bg-gray-100 dark:bg-gray-700">
              <div
                className="h-full bg-indigo-600 dark:bg-indigo-400 transition-all duration-300"
                style={{ width: `${Math.round(((shotsCount - queuedCount) / shotsCount) * 100)}%` }}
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
    </>
  );
}
