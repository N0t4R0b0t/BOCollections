import { useEffect, useState } from 'react';
import { RefreshCw, Download, Trash2, Sun, Moon, Monitor, UserPlus, UserX, UserCheck, Star, Plus, X } from 'lucide-react';
import { apiClient } from '../api/apiClient';
import { AppLayout } from '../components/layout/AppLayout';
import { Spinner } from '../components/ui/Spinner';
import { apiError } from '../utils/apiError';
import { downloadBlob } from '../utils/downloadBlob';
import { useThemeStore, type Theme } from '../store/themeStore';
import { useAuthStore } from '../store/authStore';
import type { UserSummary, WishlistItem, WishlistItemType } from '../types';

const THEME_OPTIONS: { value: Theme; label: string; icon: typeof Sun }[] = [
  { value: 'light', label: 'Light', icon: Sun },
  { value: 'dark', label: 'Dark', icon: Moon },
  { value: 'system', label: 'System', icon: Monitor },
];

const WISHLIST_TYPE_LABELS: Record<WishlistItemType, string> = {
  TITLE: 'Title',
  PERSON: 'Actor / Author',
  FRANCHISE: 'Franchise',
};

export function SettingsPage() {
  const { theme, setTheme } = useThemeStore();
  const { user } = useAuthStore();
  const [clearing, setClearing] = useState(false);
  const [clearResult, setClearResult] = useState<string | null>(null);
  const [clearError, setClearError] = useState<string | null>(null);

  const [logs, setLogs] = useState<string | null>(null);
  const [logsLoading, setLogsLoading] = useState(false);
  const [logsError, setLogsError] = useState<string | null>(null);

  const [registrationEnabled, setRegistrationEnabled] = useState<boolean | null>(null);
  const [registrationSaving, setRegistrationSaving] = useState(false);
  const [registrationError, setRegistrationError] = useState<string | null>(null);

  const [users, setUsers] = useState<UserSummary[] | null>(null);
  const [usersLoading, setUsersLoading] = useState(true);
  const [usersError, setUsersError] = useState<string | null>(null);
  const [statusChangingId, setStatusChangingId] = useState<number | null>(null);

  const [wishlist, setWishlist] = useState<WishlistItem[] | null>(null);
  const [wishlistLoading, setWishlistLoading] = useState(true);
  const [wishlistError, setWishlistError] = useState<string | null>(null);
  const [newWishlistType, setNewWishlistType] = useState<WishlistItemType>('TITLE');
  const [newWishlistValue, setNewWishlistValue] = useState('');
  const [wishlistSaving, setWishlistSaving] = useState(false);
  const [deletingWishlistId, setDeletingWishlistId] = useState<number | null>(null);

  useEffect(() => {
    apiClient.getAppSettings()
      .then((res) => setRegistrationEnabled(res.data.registrationEnabled))
      .catch(() => {});
    apiClient.getUsers()
      .then((res) => setUsers(res.data))
      .catch((e) => setUsersError(apiError(e, 'Failed to load users')))
      .finally(() => setUsersLoading(false));
    apiClient.getWishlist()
      .then((res) => setWishlist(res.data))
      .catch((e) => setWishlistError(apiError(e, 'Failed to load wishlist')))
      .finally(() => setWishlistLoading(false));
  }, []);

  const handleAddWishlistItem = async () => {
    const value = newWishlistValue.trim();
    if (!value) return;
    setWishlistSaving(true);
    setWishlistError(null);
    try {
      const res = await apiClient.addWishlistItem(newWishlistType, value);
      setWishlist((prev) => [res.data, ...(prev ?? [])]);
      setNewWishlistValue('');
    } catch (e) {
      setWishlistError(apiError(e, 'Failed to add wishlist item'));
    } finally {
      setWishlistSaving(false);
    }
  };

  const handleDeleteWishlistItem = async (id: number) => {
    setDeletingWishlistId(id);
    setWishlistError(null);
    try {
      await apiClient.deleteWishlistItem(id);
      setWishlist((prev) => prev?.filter((w) => w.id !== id) ?? null);
    } catch (e) {
      setWishlistError(apiError(e, 'Failed to remove wishlist item'));
    } finally {
      setDeletingWishlistId(null);
    }
  };

  const handleToggleRegistration = async () => {
    if (registrationEnabled === null) return;
    const next = !registrationEnabled;
    setRegistrationSaving(true);
    setRegistrationError(null);
    try {
      const res = await apiClient.updateAppSettings(next);
      setRegistrationEnabled(res.data.registrationEnabled);
    } catch (e) {
      setRegistrationError(apiError(e, 'Failed to update registration setting'));
    } finally {
      setRegistrationSaving(false);
    }
  };

  const handleToggleUserStatus = async (target: UserSummary) => {
    const nextStatus = target.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE';
    setStatusChangingId(target.id);
    setUsersError(null);
    try {
      const res = await apiClient.updateUserStatus(target.id, nextStatus);
      setUsers((prev) => prev?.map((u) => (u.id === target.id ? res.data : u)) ?? null);
    } catch (e) {
      setUsersError(apiError(e, 'Failed to update user'));
    } finally {
      setStatusChangingId(null);
    }
  };

  const handleClearCache = async () => {
    if (!confirm('Clear the scanner cache? Every cached barcode lookup will be re-fetched on next scan.')) return;
    setClearing(true);
    setClearError(null);
    setClearResult(null);
    try {
      const res = await apiClient.clearScannerCache();
      setClearResult(`Cleared ${res.data.cleared} cached ${res.data.cleared === 1 ? 'entry' : 'entries'}.`);
    } catch (e) {
      setClearError(apiError(e, 'Failed to clear scanner cache'));
    } finally {
      setClearing(false);
    }
  };

  const handleTailLogs = async () => {
    setLogsLoading(true);
    setLogsError(null);
    try {
      const res = await apiClient.tailLogs(200);
      setLogs(res.data);
    } catch (e) {
      setLogsError(apiError(e, 'Failed to load logs'));
    } finally {
      setLogsLoading(false);
    }
  };

  const handleDownloadLogs = async () => {
    try {
      const res = await apiClient.downloadLogs();
      downloadBlob(res.data, 'bocollections-backend.log');
    } catch (e) {
      setLogsError(apiError(e, 'Failed to download logs'));
    }
  };

  return (
    <AppLayout>
      <div className="p-6 max-w-3xl mx-auto space-y-6">
        <h1 className="text-2xl font-bold text-gray-900 dark:text-gray-100">Settings</h1>

        <section className="bg-white dark:bg-gray-800 rounded-xl shadow-sm border border-gray-200 dark:border-gray-700 p-5">
          <h2 className="text-base font-semibold text-gray-900 dark:text-gray-100 mb-1">Appearance</h2>
          <p className="text-sm text-gray-500 dark:text-gray-400 mb-4">
            Choose how BOCollections looks, or follow your device's setting.
          </p>
          <div className="flex gap-2">
            {THEME_OPTIONS.map(({ value, label, icon: Icon }) => (
              <button
                key={value}
                onClick={() => setTheme(value)}
                className={`flex-1 flex flex-col items-center gap-1.5 rounded-lg border px-3 py-3 text-sm font-medium transition-colors ${
                  theme === value
                    ? 'border-indigo-600 bg-indigo-50 text-indigo-700 dark:border-indigo-500 dark:bg-indigo-950 dark:text-indigo-300'
                    : 'border-gray-200 text-gray-600 hover:bg-gray-50 dark:border-gray-700 dark:text-gray-400 dark:hover:bg-gray-700'
                }`}
              >
                <Icon size={18} />
                {label}
              </button>
            ))}
          </div>
        </section>

        <section className="bg-white dark:bg-gray-800 rounded-xl shadow-sm border border-gray-200 dark:border-gray-700 p-5">
          <h2 className="text-base font-semibold text-gray-900 dark:text-gray-100 mb-1">Registration</h2>
          <p className="text-sm text-gray-500 dark:text-gray-400 mb-4">
            Whether new accounts can be created from the login/register screen. Turn this off once
            everyone in the household has an account, so a stranger who finds the server can't
            just sign themselves up.
          </p>
          {registrationEnabled === null ? (
            <Spinner size="sm" />
          ) : (
            <button
              onClick={handleToggleRegistration}
              disabled={registrationSaving}
              className={`flex items-center gap-2 rounded-lg px-4 py-2 text-sm font-medium transition-colors disabled:opacity-50 ${
                registrationEnabled
                  ? 'bg-red-50 dark:bg-red-950 text-red-600 dark:text-red-400 hover:bg-red-100'
                  : 'bg-emerald-50 dark:bg-emerald-950 text-emerald-600 dark:text-emerald-400 hover:bg-emerald-100'
              }`}
            >
              {registrationSaving ? <Spinner size="sm" /> : <UserPlus size={16} />}
              {registrationEnabled ? 'Disable new registrations' : 'Enable new registrations'}
            </button>
          )}
          {registrationError && <p className="text-sm text-red-600 dark:text-red-400 mt-3">{registrationError}</p>}
        </section>

        <section className="bg-white dark:bg-gray-800 rounded-xl shadow-sm border border-gray-200 dark:border-gray-700 p-5">
          <h2 className="text-base font-semibold text-gray-900 dark:text-gray-100 mb-1">Users</h2>
          <p className="text-sm text-gray-500 dark:text-gray-400 mb-4">
            Everyone here shares the same collections. Disabling a user blocks them from logging
            back in (their next token refresh is rejected) without deleting anything they've added.
          </p>
          {usersLoading ? (
            <Spinner size="sm" />
          ) : users && users.length > 0 ? (
            <div className="space-y-2">
              {users.map((u) => {
                const isSelf = u.id === user?.userId;
                const isDisabled = u.status !== 'ACTIVE';
                return (
                  <div
                    key={u.id}
                    className="flex items-center justify-between gap-3 rounded-lg border border-gray-200 dark:border-gray-700 px-3 py-2.5"
                  >
                    <div className="min-w-0">
                      <p className="text-sm font-medium text-gray-900 dark:text-gray-100 truncate">
                        {u.displayName || u.email}
                        {isSelf && <span className="text-gray-400 dark:text-gray-500 font-normal"> (you)</span>}
                      </p>
                      <p className="text-xs text-gray-500 dark:text-gray-400 truncate">
                        {u.email}{isDisabled ? ' · Disabled' : ''}
                      </p>
                    </div>
                    {!isSelf && (
                      <button
                        onClick={() => handleToggleUserStatus(u)}
                        disabled={statusChangingId === u.id}
                        title={isDisabled ? 'Re-enable this user' : 'Disable this user'}
                        className={`flex items-center gap-1.5 shrink-0 rounded-lg px-3 py-1.5 text-xs font-medium transition-colors disabled:opacity-50 ${
                          isDisabled
                            ? 'bg-emerald-50 dark:bg-emerald-950 text-emerald-600 dark:text-emerald-400 hover:bg-emerald-100'
                            : 'bg-red-50 dark:bg-red-950 text-red-600 dark:text-red-400 hover:bg-red-100'
                        }`}
                      >
                        {statusChangingId === u.id ? <Spinner size="sm" /> : isDisabled ? <UserCheck size={14} /> : <UserX size={14} />}
                        {isDisabled ? 'Enable' : 'Disable'}
                      </button>
                    )}
                  </div>
                );
              })}
            </div>
          ) : (
            <p className="text-sm text-gray-400 dark:text-gray-500">No users found.</p>
          )}
          {usersError && <p className="text-sm text-red-600 dark:text-red-400 mt-3">{usersError}</p>}
        </section>

        <section className="bg-white dark:bg-gray-800 rounded-xl shadow-sm border border-gray-200 dark:border-gray-700 p-5">
          <h2 className="text-base font-semibold text-gray-900 dark:text-gray-100 mb-1">Wishlist</h2>
          <p className="text-sm text-gray-500 dark:text-gray-400 mb-4">
            A shared household list — a title, actor/author, or franchise. When shelf-mode AI
            Vision spots a match while thrifting, it's flagged with a <Star size={12} className="inline text-amber-500 fill-amber-500 -mt-0.5" /> in the results.
          </p>
          <div className="flex gap-2 mb-3">
            <select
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

        <section className="bg-white dark:bg-gray-800 rounded-xl shadow-sm border border-gray-200 dark:border-gray-700 p-5">
          <h2 className="text-base font-semibold text-gray-900 dark:text-gray-100 mb-1">Scanner cache</h2>
          <p className="text-sm text-gray-500 dark:text-gray-400 mb-4">
            Clears every cached barcode lookup (both real matches and confirmed misses), forcing
            the next scan of any barcode to re-check the external lookup chain from scratch.
            Doesn't touch your catalogue or collections.
          </p>
          <button
            onClick={handleClearCache}
            disabled={clearing}
            className="flex items-center gap-2 bg-red-50 dark:bg-red-950 text-red-600 dark:text-red-400 hover:bg-red-100 rounded-lg px-4 py-2 text-sm font-medium transition-colors disabled:opacity-50"
          >
            {clearing ? <Spinner size="sm" /> : <Trash2 size={16} />}
            Clear scanner cache
          </button>
          {clearResult && <p className="text-sm text-green-600 dark:text-green-400 mt-3">{clearResult}</p>}
          {clearError && <p className="text-sm text-red-600 dark:text-red-400 mt-3">{clearError}</p>}
        </section>

        <section className="bg-white dark:bg-gray-800 rounded-xl shadow-sm border border-gray-200 dark:border-gray-700 p-5">
          <h2 className="text-base font-semibold text-gray-900 dark:text-gray-100 mb-1">Backend logs</h2>
          <p className="text-sm text-gray-500 dark:text-gray-400 mb-4">
            View the most recent log lines, or download the full current log file.
          </p>
          <div className="flex items-center gap-2 mb-4">
            <button
              onClick={handleTailLogs}
              disabled={logsLoading}
              className="flex items-center gap-2 bg-gray-900 dark:bg-gray-700 text-white hover:bg-gray-800 rounded-lg px-4 py-2 text-sm font-medium transition-colors disabled:opacity-50"
            >
              {logsLoading ? <Spinner size="sm" /> : <RefreshCw size={16} />}
              {logs === null ? 'Tail last 200 lines' : 'Refresh'}
            </button>
            <button
              onClick={handleDownloadLogs}
              className="flex items-center gap-2 bg-gray-100 dark:bg-gray-700 text-gray-700 dark:text-gray-300 hover:bg-gray-200 rounded-lg px-4 py-2 text-sm font-medium transition-colors"
            >
              <Download size={16} />
              Download full log
            </button>
          </div>
          {logsError && <p className="text-sm text-red-600 dark:text-red-400 mb-3">{logsError}</p>}
          {logs !== null && (
            <pre className="bg-gray-900 dark:bg-gray-700 text-gray-100 text-xs rounded-lg p-4 overflow-auto max-h-[28rem] whitespace-pre-wrap break-words">
              {logs}
            </pre>
          )}
        </section>
      </div>
    </AppLayout>
  );
}
