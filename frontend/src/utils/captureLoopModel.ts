import type { ExtractResponse, LookupResult } from '../types/scan';
import type { MatchKind, PhotoAngle, ScanDraft, ScanDraftInput } from '../types/scanSession';
import type { MediaCategory } from '../types';

export type FindingSource = 'BARCODE' | 'VISION';

export interface FindingData {
  title?: string;
  subtitle?: string;
  description?: string;
  publisher?: string;
  releaseYear?: number;
  category?: MediaCategory;
  format?: string;
  barcode?: string;
  coverUrl?: string;
  existingItemId?: number;
  ownedInCollections?: number[];
  // Structured "extra details" JSON (director/cast/tracklist/etc.) from the barcode source —
  // see backend TmdbService/DiscogsService/MusicBrainzService/OpenLibraryService. Carried through
  // mergeFindings like any other field so it ends up on the draft/item, not just in `raw`.
  metadata?: string;
  // The barcode lookup provider that produced this finding (TMDB/OPEN_LIBRARY/MUSICBRAINZ/
  // DISCOGS) — undefined for CATALOGUE (matched our own catalogue, not an external source),
  // NOT_FOUND, and VISION findings (see externalSourceOf's original filtering, mirrored here so
  // it flows through the standard FIELD_KEYS merge onto the draft/item's own externalSource).
  externalSource?: string;
}

export interface Finding {
  id: string;
  source: FindingSource;
  createdAt: number;
  confidence?: 'HIGH' | 'MEDIUM' | 'LOW';
  rejected: boolean;
  data: FindingData;
  raw?: unknown; // full raw API response — kept for the metadata debug trail
}

// description and metadata are handled specially below, not via plain first-wins — see mergeFindings.
const FIELD_KEYS: (keyof FindingData)[] = [
  'title', 'subtitle', 'publisher', 'releaseYear',
  'category', 'format', 'barcode', 'coverUrl', 'existingItemId', 'ownedInCollections', 'externalSource',
];

/**
 * Barcode findings outrank vision findings for identity fields (title, category, etc. — barcode
 * data is the more reliable source there); within a source, the most recently added finding
 * wins. Rejected findings are excluded entirely. Pure function so it's trivial to preview "what
 * if I reject this one".
 *
 * Two fields get smarter treatment instead of plain source-priority, because a strict
 * first-source-wins rule was actively throwing away good data:
 * - `description`: whichever candidate is actually longer wins, regardless of source — a
 *   barcode-sourced one-line blurb shouldn't permanently block a much richer vision-read
 *   description just because barcode normally goes first.
 * - `metadata` (the "extra details" JSON — director/cast/tracklist/etc.): every source's JSON is
 *   shallow-merged together instead of one source's whole blob winning outright, so a barcode
 *   match with rich TMDB details and a vision read that separately flagged e.g. "special edition
 *   sticker" (see analyzePhotos' aiNotes) both survive in the same object, keys from
 *   higher-priority sources winning only on an actual collision.
 */
export function mergeFindings(findings: Finding[]): FindingData {
  const active = findings.filter((f) => !f.rejected);
  const barcode = active.filter((f) => f.source === 'BARCODE').slice().reverse();
  const vision = active.filter((f) => f.source === 'VISION').slice().reverse();
  const ordered = [...barcode, ...vision]; // highest priority first

  const merged: FindingData = {};
  for (const finding of ordered) {
    for (const key of FIELD_KEYS) {
      const value = finding.data[key];
      if (value !== undefined && value !== null && value !== '' && merged[key] === undefined) {
        (merged as Record<string, unknown>)[key] = value;
      }
    }
  }

  let bestDescription: string | undefined;
  for (const finding of ordered) {
    const d = finding.data.description;
    if (d && (!bestDescription || d.length > bestDescription.length)) bestDescription = d;
  }
  if (bestDescription) merged.description = bestDescription;

  const mergedExtra: Record<string, unknown> = {};
  for (const finding of [...ordered].reverse()) { // lowest priority first, so higher priority overwrites on collision
    Object.assign(mergedExtra, parseJsonObject(finding.data.metadata));
  }
  if (Object.keys(mergedExtra).length > 0) merged.metadata = JSON.stringify(mergedExtra);

  return merged;
}

// Default guess for a newly-captured photo's tag, cycling FRONT -> BACK -> SPINE -> DISC -> DISC…
// — always overridable per-photo (see setPhotoAngle), this just saves a tap for the common case
// of shooting front/back/spine in that order.
export const DEFAULT_ANGLES: PhotoAngle[] = ['FRONT', 'BACK', 'SPINE', 'DISC'];

export interface CapturedPhoto {
  id: string;
  data: string; // base64 JPEG
  angle: PhotoAngle;
}

export interface ItemSnapshot {
  findings: Finding[];
  photos: CapturedPhoto[];
}

// Native photo capture hands the camera to a separate OS Activity (see capturePhoto below) —
// if Android reclaims this app's backgrounded process under memory pressure while that's
// happening, everything in React state is gone when it comes back, and only the just-returned
// photo (which Capacitor's plugin bridge restores from its own saved-call state) survives.
// Mirroring the in-progress item into sessionStorage means a resurrection restores the rest too,
// instead of silently keeping only the latest photo.
export function captureStateKey(sessionId: number) {
  return `boc-capture-state-${sessionId}`;
}

export function parseJsonObject(raw: string | undefined): Record<string, unknown> {
  if (!raw) return {};
  try {
    const parsed: unknown = JSON.parse(raw);
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? (parsed as Record<string, unknown>) : {};
  } catch {
    return {};
  }
}

// Identifies which in-progress item a running AI analysis belongs to, so pressing Next doesn't
// have to wait for analysis to finish (it can take a couple of minutes). Each item in progress
// gets one Batch; analyzePhotos captures the current batch when it starts, and — if the user has
// already moved on to the next item by the time the vision call resolves — routes the result into
// the draft that batch became (via draftPromise, resolved once next() finishes creating it)
// instead of the new item's in-progress findings.
export interface Batch {
  id: number;
  draftPromise: Promise<ScanDraft | null>;
  resolveDraft: (d: ScanDraft | null) => void;
}
export function makeBatch(id: number): Batch {
  let resolveDraft!: (d: ScanDraft | null) => void;
  const draftPromise = new Promise<ScanDraft | null>((resolve) => { resolveDraft = resolve; });
  return { id, draftPromise, resolveDraft };
}

export function loadCaptureState(sessionId: number): { findings: Finding[]; photos: CapturedPhoto[]; hint: string } | null {
  try {
    const raw = sessionStorage.getItem(captureStateKey(sessionId));
    return raw ? JSON.parse(raw) : null;
  } catch {
    return null;
  }
}


/** Builds the patch a background-completed vision analysis applies onto an already-created draft —
 * only fields the draft doesn't already have (a barcode-confirmed field always wins over a slower
 * vision guess). Empty object = nothing to patch. */
export function buildVisionDraftPatch(draft: ScanDraft, result: ExtractResponse): Partial<ScanDraftInput> {
  const patch: Partial<ScanDraftInput> = {};
  if (!draft.title && result.title) patch.title = result.title;
  if (!draft.subtitle && result.subtitle) patch.subtitle = result.subtitle;
  if (!draft.description && result.description) patch.description = result.description;
  if (!draft.publisher && result.publisher) patch.publisher = result.publisher;
  if (!draft.releaseYear && result.releaseYear) patch.releaseYear = result.releaseYear;
  if (!draft.category && result.category) patch.category = result.category;
  if (!draft.format && result.format) patch.format = result.format;
  if (!draft.externalSource) patch.externalSource = 'AI_VISION';
  const visionExtra = (result.notes || result.metadata)
    ? { ...parseJsonObject(result.metadata), ...(result.notes ? { aiNotes: result.notes } : {}) }
    : null;
  if (visionExtra) patch.metadata = JSON.stringify({ ...parseJsonObject(draft.metadata), ...visionExtra });
  return patch;
}

/** How the finished item is classified when it becomes a draft (see next()). */
export function deriveMatchKind(findings: Finding[], merged: FindingData, collectionId: number): { matchKind: MatchKind; alreadyOwned: boolean } {
  const alreadyOwned = merged.existingItemId != null && (merged.ownedInCollections ?? []).includes(collectionId);
  const hasBarcode = findings.some((f) => f.source === 'BARCODE' && !f.rejected);
  const hasVision = findings.some((f) => f.source === 'VISION' && !f.rejected);
  const matchKind: MatchKind = alreadyOwned ? 'ALREADY_OWNED' : hasBarcode ? 'CONFIDENT' : hasVision ? 'UNMATCHED' : 'MANUAL';
  return { matchKind, alreadyOwned };
}

/** External source ('DISCOGS'/'MUSICBRAINZ'/'TMDB'/'OPEN_LIBRARY') that produced a barcode
 * finding — kept only in `raw` (the original LookupResult), not on the Finding itself. */
export const externalSourceOf = (f: Finding): string | undefined => {
  const source = (f.raw as LookupResult | undefined)?.source;
  return source && source !== 'CATALOGUE' && source !== 'NOT_FOUND' ? source : undefined;
};

/** Which sources / TMDB ids a barcode re-lookup should exclude after `rejectedId` is rejected —
 * see rejectFinding. */
export function computeRetryExclusions(findings: Finding[], rejectedId: string, barcode: string) {
  const rejectedForBarcode = findings
    .map((f) => (f.id === rejectedId ? { ...f, rejected: true } : f))
    .filter((f) => f.source === 'BARCODE' && f.rejected && f.data.barcode === barcode);

  const excludeExternalIds = [...new Set(
    rejectedForBarcode
      .filter((f) => externalSourceOf(f) === 'TMDB')
      .map((f) => (f.raw as LookupResult | undefined)?.externalId)
      .filter((extId): extId is string => !!extId)
  )];
  const excludeSources = [...new Set(
    rejectedForBarcode
      .map(externalSourceOf)
      .filter((s): s is string => !!s && s !== 'TMDB')
  )];
  return { excludeSources, excludeExternalIds };
}

/** Maps a barcode LookupResult onto a Finding's data (shared by first lookup and reject-retry). */
export function lookupToFindingData(lookup: LookupResult, barcode: string): FindingData {
  return {
    title: lookup.title, subtitle: lookup.subtitle, description: lookup.description,
    publisher: lookup.publisher, releaseYear: lookup.releaseYear, category: lookup.category,
    format: lookup.format, barcode, coverUrl: lookup.coverUrl,
    existingItemId: lookup.existingItemId, ownedInCollections: lookup.ownedInCollections, metadata: lookup.metadata,
    // 'NOT_FOUND' is already excluded by the callers' early return — only 'CATALOGUE' (matched
    // our own catalogue, not an external source) still needs filtering out here.
    externalSource: lookup.source !== 'CATALOGUE' ? lookup.source : undefined,
  };
}

/** Maps a vision ExtractResponse onto a Finding's data. */
export function visionResultToFindingData(result: ExtractResponse): FindingData {
  return {
    title: result.title, subtitle: result.subtitle, description: result.description,
    publisher: result.publisher, releaseYear: result.releaseYear, category: result.category,
    format: result.format,
    // Never trust a vision model's guess at a barcode — it's OCR-off-a-photo at best and
    // outright fabrication at worst (confirmed on a real item: it invented two different
    // "barcode" strings, neither matching anything real). The scanner is the only source
    // that should ever populate this field; keeping it out of `data` (still visible in
    // `raw` for the debug trail) means mergeFindings can never let it win over — or
    // silently fill in for — an actual scanned barcode.
    //
    // `result.metadata` is everything vision read off the box beyond the core fields —
    // edition, disc count, region, special features, credits, pressing details, etc. (see
    // backend VisualScanService's extract prompt) — already assembled server-side as JSON.
    // `notes` rides along as `aiNotes` inside the same blob rather than a dedicated field,
    // so it merges through the same shallow-merge as every other "extra detail" (see
    // mergeFindings) and survives even when a barcode match wins every other field.
    metadata: (result.notes || result.metadata)
      ? JSON.stringify({ ...parseJsonObject(result.metadata), ...(result.notes ? { aiNotes: result.notes } : {}) })
      : undefined,
    externalSource: 'AI_VISION',
  };
}

// Full-resolution frames are wasted on a vision model — most VL models internally resize to a
// few hundred/thousand px anyway, and every extra pixel is tokens the (often small) context
// window has to pay for. This is what blew a batched multi-photo request past 4096 tokens.
export const VISION_MAX_DIMENSION = 1024;
