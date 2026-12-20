import type { Dispatch } from 'react';
import { Search, ArrowUpDown, Star } from 'lucide-react';
import { BboxThumbnail } from './BboxThumbnail';
import { mediaUrl } from '../../utils/mediaUrl';
import { CATEGORY_LABELS } from '../../types';
import { OWNED_STATUS_COLOR, OWNED_STATUS_LABEL } from '../../types/thrift';
import type { MediaCategory } from '../../types';
import type { ThriftSighting } from '../../types/thriftSession';
import type { ShelfAction, ShelfState } from '../../utils/shelfReducer';

interface Props {
  results: ThriftSighting[];
  filteredResults: ThriftSighting[];
  availableCategories: MediaCategory[];
  itemCovers: ShelfState['itemCovers'];
  searchQuery: string;
  categoryFilter: ShelfState['categoryFilter'];
  sortBy: ShelfState['sortBy'];
  dispatch: Dispatch<ShelfAction>;
}

export function FoundItemsList({ results, filteredResults, availableCategories, itemCovers, searchQuery, categoryFilter, sortBy, dispatch }: Props) {
  return (
    <>
      {/* Found items */}
      {results.length > 0 && (
        <div className="p-4">
          <div className="flex items-center justify-between mb-2.5">
            <span className="text-[15px] font-bold text-gray-900 dark:text-gray-100">Found items</span>
            <span className="text-xs text-gray-500 dark:text-gray-400">
              {filteredResults.length} of {results.length} result{results.length !== 1 ? 's' : ''}
            </span>
          </div>

          <div className="flex gap-2 mb-3">
            <div className="flex-1 relative">
              <Search size={15} className="absolute left-2.5 top-1/2 -translate-y-1/2 text-gray-400 dark:text-gray-500" />
              <input
                value={searchQuery}
                onChange={(e) => dispatch({ type: 'SET_SEARCH', q: e.target.value })}
                placeholder="Search found items"
                className="w-full border border-gray-300 dark:border-gray-600 rounded-lg pl-8 pr-3 py-2 text-sm bg-white dark:bg-gray-800 focus:outline-none focus:ring-2 focus:ring-indigo-500"
              />
            </div>
            <button
              onClick={() => dispatch({ type: 'SET_SORT', sortBy: sortBy === 'MATCH' ? 'TITLE' : 'MATCH' })}
              title={sortBy === 'MATCH' ? 'Sorted by best match — tap for title A–Z' : 'Sorted by title — tap for best match'}
              className="w-9 h-9 shrink-0 border border-gray-300 dark:border-gray-600 rounded-lg bg-white dark:bg-gray-800 flex items-center justify-center text-gray-600 dark:text-gray-400"
            >
              <ArrowUpDown size={15} />
            </button>
          </div>

          {availableCategories.length > 1 && (
            <div className="flex gap-1.5 mb-3 overflow-x-auto">
              <button
                onClick={() => dispatch({ type: 'SET_CATEGORY_FILTER', category: 'ALL' })}
                className={`text-xs rounded-full px-2.5 py-1 font-medium whitespace-nowrap ${categoryFilter === 'ALL' ? 'bg-indigo-100 dark:bg-indigo-900 text-indigo-700 dark:text-indigo-300' : 'bg-gray-100 dark:bg-gray-700 text-gray-600 dark:text-gray-400'}`}
              >
                All categories
              </button>
              {availableCategories.map((c) => (
                <button
                  key={c}
                  onClick={() => dispatch({ type: 'SET_CATEGORY_FILTER', category: c })}
                  className={`text-xs rounded-full px-2.5 py-1 font-medium whitespace-nowrap ${categoryFilter === c ? 'bg-indigo-100 dark:bg-indigo-900 text-indigo-700 dark:text-indigo-300' : 'bg-gray-100 dark:bg-gray-700 text-gray-600 dark:text-gray-400'}`}
                >
                  {CATEGORY_LABELS[c]}
                </button>
              ))}
            </div>
          )}

          {filteredResults.length === 0 ? (
            <p className="text-sm text-gray-400 dark:text-gray-500 text-center py-8">No results match that search/filter.</p>
          ) : (
            <div className="space-y-2">
              {filteredResults.map((sighting) => {
                const previewPhoto = sighting.photos[0];
                const previewBbox = previewPhoto?.bboxW != null
                  ? { x: previewPhoto.bboxX ?? 0, y: previewPhoto.bboxY ?? 0, w: previewPhoto.bboxW, h: previewPhoto.bboxH ?? 0.1 }
                  : undefined;
                // Preference order: real catalogue cover (OWNED/DIFFERENT_VERSION, has an itemId)
                // > a title-looked-up cover the backend already fetched for anything without one
                // (see ThriftSightingResponse.coverUrl) > a cropped shelf photo as the last resort
                // for whatever neither source found anything for.
                const itemCover = sighting.itemId != null ? itemCovers[sighting.itemId] : undefined;
                const cover = itemCover ?? sighting.coverUrl;
                const coverSrc = cover ? (mediaUrl(cover) ?? cover) : null;
                const subtitle = [sighting.artistOrAuthor, sighting.releaseYear, sighting.genre, sighting.publisher, sighting.format]
                  .filter((v): v is string | number => v != null && v !== '')
                  .join(' · ');
                const matchPct = sighting.matchScore != null ? Math.round(sighting.matchScore * 100) : null;
                return (
                  // A plain div, not a <button> — the cover thumbnail is its own nested button
                  // (tap it → fullscreen cover), and nested interactive elements aren't valid
                  // HTML. Clicking anywhere else on the row still opens the shelf-shot detail view.
                  <div
                    key={sighting.id}
                    onClick={() => dispatch({ type: 'SELECT_SIGHTING', id: sighting.id })}
                    className="w-full flex items-center gap-3 bg-white dark:bg-gray-800 border border-gray-200 dark:border-gray-700 rounded-xl p-3 text-left hover:bg-gray-50 dark:hover:bg-gray-700 cursor-pointer"
                  >
                    <button
                      onClick={(e) => { e.stopPropagation(); if (coverSrc) dispatch({ type: 'OPEN_COVER_LIGHTBOX', url: coverSrc }); }}
                      className="w-14 h-14 rounded-lg bg-gray-100 dark:bg-gray-700 shrink-0 overflow-hidden"
                    >
                      {coverSrc ? (
                        <img src={coverSrc} alt="" className="w-full h-full object-cover" />
                      ) : (
                        previewPhoto && (
                          <BboxThumbnail
                            photoUrl={mediaUrl(previewPhoto.url) ?? ''}
                            bbox={previewBbox}
                            className="w-full h-full"
                          />
                        )
                      )}
                    </button>
                    <span className="w-2.5 h-2.5 rounded-full shrink-0" style={{ backgroundColor: OWNED_STATUS_COLOR[sighting.ownedStatus] }} />
                    <div className="flex-1 min-w-0">
                      <p className="font-medium text-gray-900 dark:text-gray-100 truncate flex items-center gap-1">
                        {sighting.wishlistMatch && (
                          <span title={`On your wishlist: "${sighting.wishlistMatch}"`} className="shrink-0">
                            <Star size={13} className="text-amber-500 fill-amber-500" />
                          </span>
                        )}
                        <span className="truncate">{sighting.title}</span>
                      </p>
                      {subtitle && <p className="text-xs text-gray-600 dark:text-gray-300 truncate">{subtitle}</p>}
                      <p className="text-xs text-gray-500 dark:text-gray-400">
                        {OWNED_STATUS_LABEL[sighting.ownedStatus]}
                        {sighting.photos.length > 1 ? ` · seen in ${sighting.photos.length} photos` : ''}
                      </p>
                    </div>
                    {matchPct != null && (
                      <span
                        title="Collection-relevance match score"
                        className="text-xs font-semibold text-indigo-600 dark:text-indigo-400 shrink-0"
                      >
                        {matchPct}%
                      </span>
                    )}
                  </div>
                );
              })}
            </div>
          )}
        </div>
      )}
    </>
  );
}
