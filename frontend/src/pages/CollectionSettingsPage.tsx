import { useEffect, useState } from 'react';
import { useNavigate, useParams, Link } from 'react-router-dom';
import { ArrowLeft, Star, Plus, X, Trash2, AlertTriangle } from 'lucide-react';
import { apiClient } from '../api/apiClient';
import { useCollectionStore } from '../store/collectionStore';
import { AppLayout } from '../components/layout/AppLayout';
import { Spinner } from '../components/ui/Spinner';
import { apiError } from '../utils/apiError';
import { CATEGORY_LABELS } from '../types';
import type { Collection, MediaCategory, WishlistItem, WishlistItemType } from '../types';

const WISHLIST_TYPE_LABELS: Record<WishlistItemType, string> = {
  TITLE: 'Title',
  PERSON: 'Actor / Author',
  FRANCHISE: 'Franchise',
};

// This route is a single `:id` param — navigating from one collection's settings to another's
// re-renders the SAME mounted component (React Router doesn't remount just because a param
// changed), so without a per-id `key` here, all the useState below would keep the previous
// collection's already-loaded data on screen (no loading indicator) until the new fetch resolves,
// and a slower response for the OLD id landing after a faster one for the NEW id would silently
// overwrite it. `key={id}` forces a full remount on every id change instead, which resets every
// piece of state back to its initial value for free — no manual reset-in-effect needed (and
// avoids the react-hooks/set-state-in-effect footgun that approach runs into).
export function CollectionSettingsPage() {
  const { id } = useParams<{ id: string }>();
  return <CollectionSettingsPageInner key={id} />;
}

function CollectionSettingsPageInner() {
  const { id } = useParams<{ id: string }>();
  const collectionId = Number(id);
  const navigate = useNavigate();
  const { deleteCollection } = useCollectionStore();

  const [collection, setCollection] = useState<Collection | null>(null);
  const [loading, setLoading] = useState(true);

  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const [category, setCategory] = useState<MediaCategory | ''>('');
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);
  const [saved, setSaved] = useState(false);

  const [deleting, setDeleting] = useState(false);

  const [wishlist, setWishlist] = useState<WishlistItem[] | null>(null);
  const [wishlistLoading, setWishlistLoading] = useState(true);
  const [wishlistError, setWishlistError] = useState<string | null>(null);
  const [newWishlistType, setNewWishlistType] = useState<WishlistItemType>('TITLE');
  const [newWishlistValue, setNewWishlistValue] = useState('');
  const [wishlistSaving, setWishlistSaving] = useState(false);
  const [deletingWishlistId, setDeletingWishlistId] = useState<number | null>(null);

  useEffect(() => {
    // The outer key={id} wrapper already guarantees a fresh mount (and thus fresh state) per
    // collection, so this cancelled flag is just the ordinary unmount-during-fetch guard (e.g.
    // the user navigates away before the request resolves) — matches CollectionDetailPage's own
    // cancelled-flag pattern.
    let cancelled = false;

    apiClient.getCollection(collectionId)
      .then((res) => {
        if (cancelled) return;
        setCollection(res.data);
        setName(res.data.name);
        setDescription(res.data.description ?? '');
        setCategory(res.data.primaryCategory ?? '');
      })
      .finally(() => { if (!cancelled) setLoading(false); });
    apiClient.getWishlist(collectionId)
      .then((res) => { if (!cancelled) setWishlist(res.data); })
      .catch((e) => { if (!cancelled) setWishlistError(apiError(e, 'Failed to load wishlist')); })
      .finally(() => { if (!cancelled) setWishlistLoading(false); });

    return () => { cancelled = true; };
  }, [collectionId]);

  const handleSave = async (e: React.FormEvent) => {
    e.preventDefault();
    setSaving(true);
    setSaveError(null);
    setSaved(false);
    try {
      const res = await apiClient.updateCollection(collectionId, {
        name, description: description || undefined, primaryCategory: category || undefined,
      });
      setCollection(res.data);
      setSaved(true);
    } catch (e) {
      setSaveError(apiError(e, 'Failed to save changes'));
    } finally {
      setSaving(false);
    }
  };

  const handleDelete = async () => {
    if (!confirm(`Delete "${collection?.name}"? Items are not deleted, just removed from this collection.`)) return;
    setDeleting(true);
    try {
      await deleteCollection(collectionId);
      navigate('/collections');
    } catch (e) {
      setDeleting(false);
      alert(apiError(e, 'Failed to delete collection'));
    }
  };

  const handleAddWishlistItem = async () => {
    // Re-entrancy guard — the input's onKeyDown fires this on every Enter, including key-repeat
    // before the first request resolves and clears newWishlistValue, which would otherwise fire
    // two identical POSTs and create a duplicate entry.
    if (wishlistSaving) return;
    const value = newWishlistValue.trim();
    if (!value) return;
    setWishlistSaving(true);
    setWishlistError(null);
    try {
      const res = await apiClient.addWishlistItem(collectionId, newWishlistType, value);
      // Prepended only when the list is known-good (a prior failed load left wishlist === null) —
      // otherwise this would silently present one new item as the collection's ENTIRE wishlist,
      // hiding whatever the failed GET never actually fetched. Re-fetching instead recovers the
      // real full list in that case.
      if (wishlist !== null) {
        setWishlist((prev) => [res.data, ...(prev ?? [])]);
      } else {
        const refreshed = await apiClient.getWishlist(collectionId);
        setWishlist(refreshed.data);
      }
      setNewWishlistValue('');
    } catch (e) {
      setWishlistError(apiError(e, 'Failed to add wishlist item'));
    } finally {
      setWishlistSaving(false);
    }
  };

  const handleDeleteWishlistItem = async (itemId: number) => {
    setDeletingWishlistId(itemId);
    setWishlistError(null);
    try {
      await apiClient.deleteWishlistItem(collectionId, itemId);
      setWishlist((prev) => prev?.filter((w) => w.id !== itemId) ?? null);
    } catch (e) {
      setWishlistError(apiError(e, 'Failed to remove wishlist item'));
    } finally {
      setDeletingWishlistId(null);
    }
  };

  if (loading) {
    return <AppLayout><div className="flex justify-center py-24"><Spinner size="lg" /></div></AppLayout>;
  }
  if (!collection) {
    return <AppLayout><div className="p-6 text-gray-500 dark:text-gray-400">Collection not found.</div></AppLayout>;
  }

  return (
    <AppLayout>
      <div className="p-4 sm:p-6 max-w-2xl mx-auto space-y-6">
        <div className="flex items-center gap-3">
          <Link to={`/collections/${collectionId}`} className="text-gray-400 dark:text-gray-500 hover:text-gray-600">
            <ArrowLeft size={18} />
          </Link>
          <h1 className="text-xl font-bold text-gray-900 dark:text-gray-100 truncate">{collection.name} — Settings</h1>
        </div>

        <section className="bg-white dark:bg-gray-800 rounded-xl shadow-sm border border-gray-200 dark:border-gray-700 p-5">
          <h2 className="text-base font-semibold text-gray-900 dark:text-gray-100 mb-1">Details</h2>
          <p className="text-sm text-gray-500 dark:text-gray-400 mb-4">Rename this collection or change its attributes.</p>
          <form onSubmit={handleSave} className="space-y-3">
            <input
              required
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder="Collection name"
              className="w-full border border-gray-300 dark:border-gray-600 rounded-lg px-3 py-2 text-sm bg-white dark:bg-gray-800 dark:text-gray-100 focus:outline-none focus:ring-2 focus:ring-indigo-500"
            />
            <input
              value={description}
              onChange={(e) => setDescription(e.target.value)}
              placeholder="Description (optional)"
              className="w-full border border-gray-300 dark:border-gray-600 rounded-lg px-3 py-2 text-sm bg-white dark:bg-gray-800 dark:text-gray-100 focus:outline-none focus:ring-2 focus:ring-indigo-500"
            />
            <select
              aria-label="Category"
              value={category}
              onChange={(e) => setCategory(e.target.value as MediaCategory | '')}
              className="w-full border border-gray-300 dark:border-gray-600 rounded-lg px-3 py-2 text-sm bg-white dark:bg-gray-800 dark:text-gray-100 focus:outline-none focus:ring-2 focus:ring-indigo-500"
            >
              <option value="">Mixed / any category</option>
              {(Object.keys(CATEGORY_LABELS) as MediaCategory[]).map((c) => (
                <option key={c} value={c}>{CATEGORY_LABELS[c]}</option>
              ))}
            </select>
            <div className="flex items-center gap-3">
              <button
                type="submit"
                disabled={saving}
                className="bg-indigo-600 text-white px-4 py-2 rounded-lg text-sm font-medium hover:bg-indigo-700 disabled:opacity-50"
              >
                {saving ? 'Saving…' : 'Save changes'}
              </button>
              {saved && <span className="text-sm text-green-600 dark:text-green-400">Saved.</span>}
            </div>
            {saveError && <p className="text-sm text-red-600 dark:text-red-400">{saveError}</p>}
          </form>
        </section>

        <section className="bg-white dark:bg-gray-800 rounded-xl shadow-sm border border-gray-200 dark:border-gray-700 p-5">
          <h2 className="text-base font-semibold text-gray-900 dark:text-gray-100 mb-1">Wishlist</h2>
          <p className="text-sm text-gray-500 dark:text-gray-400 mb-4">
            A title, actor/author, or franchise you're hoping to find for this collection. When
            shelf-mode AI Vision spots a match while thrifting, it's flagged with a{' '}
            <Star size={12} className="inline text-amber-500 fill-amber-500 -mt-0.5" /> in the results.
          </p>
          <div className="flex gap-2 mb-3">
            <select
              aria-label="Wishlist item type"
              value={newWishlistType}
              onChange={(e) => setNewWishlistType(e.target.value as WishlistItemType)}
              className="border border-gray-300 dark:border-gray-600 rounded-lg px-2 text-sm bg-white dark:bg-gray-800 dark:text-gray-100 focus:outline-none focus:ring-2 focus:ring-indigo-500"
            >
              {(Object.keys(WISHLIST_TYPE_LABELS) as WishlistItemType[]).map((t) => (
                <option key={t} value={t}>{WISHLIST_TYPE_LABELS[t]}</option>
              ))}
            </select>
            <input
              value={newWishlistValue}
              onChange={(e) => setNewWishlistValue(e.target.value)}
              onKeyDown={(e) => { if (e.key === 'Enter') void handleAddWishlistItem(); }}
              placeholder="e.g. Harry Potter, Tom Hanks…"
              className="flex-1 min-w-0 border border-gray-300 dark:border-gray-600 rounded-lg px-3 py-2 text-sm bg-white dark:bg-gray-800 dark:text-gray-100 focus:outline-none focus:ring-2 focus:ring-indigo-500"
            />
            <button
              onClick={handleAddWishlistItem}
              disabled={wishlistSaving || !newWishlistValue.trim()}
              className="flex items-center gap-1.5 bg-indigo-600 text-white rounded-lg px-3 py-2 text-sm font-medium hover:bg-indigo-700 disabled:opacity-50 shrink-0"
            >
              {wishlistSaving ? <Spinner size="sm" /> : <Plus size={16} />}
              Add
            </button>
          </div>
          {wishlistLoading ? (
            <Spinner size="sm" />
          ) : wishlist && wishlist.length > 0 ? (
            <div className="space-y-2">
              {wishlist.map((w) => (
                <div
                  key={w.id}
                  className="flex items-center justify-between gap-3 rounded-lg border border-gray-200 dark:border-gray-700 px-3 py-2"
                >
                  <div className="min-w-0">
                    <span className="text-xs font-semibold text-gray-500 dark:text-gray-400 uppercase tracking-wide mr-2">
                      {WISHLIST_TYPE_LABELS[w.type]}
                    </span>
                    <span className="text-sm text-gray-900 dark:text-gray-100">{w.value}</span>
                  </div>
                  <button
                    onClick={() => handleDeleteWishlistItem(w.id)}
                    disabled={deletingWishlistId === w.id}
                    title="Remove from wishlist"
                    aria-label={`Remove ${w.value} from wishlist`}
                    className="shrink-0 text-gray-400 dark:text-gray-500 hover:text-red-500 disabled:opacity-50 p-1"
                  >
                    {deletingWishlistId === w.id ? <Spinner size="sm" /> : <X size={16} />}
                  </button>
                </div>
              ))}
            </div>
          ) : (
            <p className="text-sm text-gray-400 dark:text-gray-500">Nothing on the wishlist yet.</p>
          )}
          {wishlistError && <p className="text-sm text-red-600 dark:text-red-400 mt-3">{wishlistError}</p>}
        </section>

        <section className="bg-white dark:bg-gray-800 rounded-xl shadow-sm border border-red-200 dark:border-red-900 p-5">
          <h2 className="text-base font-semibold text-red-700 dark:text-red-400 mb-1 flex items-center gap-1.5">
            <AlertTriangle size={16} /> Danger zone
          </h2>
          <p className="text-sm text-gray-500 dark:text-gray-400 mb-4">
            Deletes this collection. An item that's also in another collection stays in the shared
            catalogue; an item that was only ever in this one is deleted along with it.
          </p>
          <button
            onClick={handleDelete}
            disabled={deleting}
            className="flex items-center gap-2 bg-red-50 dark:bg-red-950 text-red-600 dark:text-red-400 hover:bg-red-100 rounded-lg px-4 py-2 text-sm font-medium transition-colors disabled:opacity-50"
          >
            {deleting ? <Spinner size="sm" /> : <Trash2 size={16} />}
            Delete collection
          </button>
        </section>
      </div>
    </AppLayout>
  );
}
