import type { Dispatch } from 'react';
import { X, ChevronLeft, ChevronRight } from 'lucide-react';
import { ThriftResultOverlay } from './ThriftResultOverlay';
import { ThriftItemCard } from './ThriftItemCard';
import { mediaUrl } from '../../utils/mediaUrl';
import type { ThriftItem } from '../../types/thrift';
import type { ThriftSighting } from '../../types/thriftSession';
import type { ShelfAction } from '../../utils/shelfReducer';

interface Props {
  selectedSighting: ThriftSighting | null;
  selectedPhoto: ThriftSighting['photos'][number] | null;
  overlayItem: ThriftItem | null;
  selectedPhotoIndex: number;
  dispatch: Dispatch<ShelfAction>;
}

export function SightingDetailOverlay({ selectedSighting, selectedPhoto, overlayItem, selectedPhotoIndex, dispatch }: Props) {
  return (
    <>
      {selectedSighting && (
        <div className="fixed inset-0 z-40 bg-black/90 flex flex-col">
          <div className="flex items-center justify-between px-4 py-3 shrink-0">
            <span className="text-white/80 text-sm truncate">{selectedSighting.title}</span>
            <button onClick={() => dispatch({ type: 'SELECT_SIGHTING', id: null })} className="text-white/70 hover:text-white p-1 shrink-0">
              <X size={20} />
            </button>
          </div>

          <div className="flex-1 min-h-0 relative flex items-center justify-center">
            {selectedPhoto ? (
              overlayItem ? (
                <ThriftResultOverlay imageDataUrl={mediaUrl(selectedPhoto.url) ?? ''} items={[overlayItem]} selectedIndex={0} onSelect={() => {}} />
              ) : (
                <img src={mediaUrl(selectedPhoto.url)} alt="" className="max-w-full max-h-full object-contain" />
              )
            ) : (
              <p className="text-white/60 text-sm">No photo evidence for this sighting.</p>
            )}

            {selectedSighting.photos.length > 1 && (
              <>
                <button
                  onClick={() => dispatch({ type: 'SELECT_PHOTO', index: (selectedPhotoIndex - 1 + selectedSighting.photos.length) % selectedSighting.photos.length })}
                  className="absolute left-2 top-1/2 -translate-y-1/2 bg-black/50 text-white rounded-full p-2"
                >
                  <ChevronLeft size={20} />
                </button>
                <button
                  onClick={() => dispatch({ type: 'SELECT_PHOTO', index: (selectedPhotoIndex + 1) % selectedSighting.photos.length })}
                  className="absolute right-2 top-1/2 -translate-y-1/2 bg-black/50 text-white rounded-full p-2"
                >
                  <ChevronRight size={20} />
                </button>
                <div className="absolute bottom-2 left-0 right-0 text-center text-white/70 text-xs">
                  {selectedPhotoIndex + 1} / {selectedSighting.photos.length}
                </div>
              </>
            )}
          </div>

          <ThriftItemCard item={selectedSighting} onClose={() => dispatch({ type: 'SELECT_SIGHTING', id: null })} />
        </div>
      )}
    </>
  );
}
