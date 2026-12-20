import { useEffect, useState } from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import { X, ShoppingBag } from 'lucide-react';
import { AppLayout } from '../components/layout/AppLayout';
import { ShelfModePanel } from '../components/thrift/ShelfModePanel';
import { HeldItemModePanel } from '../components/thrift/HeldItemModePanel';
import { useCollectionStore } from '../store/collectionStore';
import { apiClient } from '../api/apiClient';
import type { ThriftSession } from '../types/thriftSession';

type Mode = 'SHELF' | 'HELD_ITEM';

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
