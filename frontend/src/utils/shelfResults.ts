import type { MediaCategory } from '../types';
import type { ThriftItem } from '../types/thrift';
import type { ThriftSighting } from '../types/thriftSession';
import type { ShelfState, Shot, ShotAnalysisStatus } from './shelfReducer';

/** Shots with no shotAnalysis entry = still queued server-side (or not yet persisted at all). */
export function countQueued(shots: Shot[], shotAnalysis: Record<string, ShotAnalysisStatus>): number {
  return shots.filter((s) => !shotAnalysis[s.id]).length;
}

/** Builds the bbox overlay item for the selected sighting's selected photo, if it has a bbox. */
export function buildOverlayItem(
  selectedSighting: ThriftSighting | null,
  selectedPhoto: ThriftSighting['photos'][number] | null,
): ThriftItem | null {
  return selectedSighting && selectedPhoto?.bboxW != null
    ? {
        title: selectedSighting.title,
        artistOrAuthor: selectedSighting.artistOrAuthor,
        category: selectedSighting.category,
        format: selectedSighting.format,
        bbox: { x: selectedPhoto.bboxX ?? 0, y: selectedPhoto.bboxY ?? 0, w: selectedPhoto.bboxW ?? 0.1, h: selectedPhoto.bboxH ?? 0.1 },
        confidence: selectedSighting.confidence ?? 'MEDIUM',
        ownedStatus: selectedSighting.ownedStatus,
        itemId: selectedSighting.itemId,
      }
    : null;
}

// Categories offered in the filter are only ones actually present in the results — same
// data-driven convention as the catalogue's own filter panel, never a fixed static list that
// could filter down to zero by construction.
export function getAvailableCategories(results: ThriftSighting[]): MediaCategory[] {
  return [...new Set(results.map((r) => r.category).filter((c): c is MediaCategory => !!c))];
}

export function filterAndSortResults(
  results: ThriftSighting[],
  categoryFilter: ShelfState['categoryFilter'],
  searchQuery: string,
  sortBy: ShelfState['sortBy'],
): ThriftSighting[] {
  return results
    .filter((r) => categoryFilter === 'ALL' || r.category === categoryFilter)
    .filter((r) => !searchQuery.trim() || r.title.toLowerCase().includes(searchQuery.trim().toLowerCase()))
    .sort((a, b) => (sortBy === 'TITLE' ? a.title.localeCompare(b.title) : (b.matchScore ?? 0) - (a.matchScore ?? 0)));
}
