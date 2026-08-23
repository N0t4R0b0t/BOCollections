import { Link, useNavigate } from 'react-router-dom';
import { BookOpen, Music, Film, Gamepad2, LogOut, Download, FlaskConical, Settings } from 'lucide-react';
import { useAuthStore } from '../../store/authStore';
import { isNativePlatform } from '../../utils/platform';

export function MobileHeader() {
  const { user, logout } = useAuthStore();
  const navigate = useNavigate();

  const handleLogout = () => {
    logout();
    navigate('/login');
  };

  // User initial for avatar
  const initial = (user?.displayName ?? user?.email ?? '?')[0].toUpperCase();

  return (
    // Height grows by env(safe-area-inset-top) on top of AppLayout's assumed fixed 48px — Android
    // 15+/targetSdk 36 draws the WebView edge-to-edge under the status bar by default, so without
    // this the Settings/avatar/sign-out row renders underneath the (non-interactive) status bar.
    <header
      className="fixed top-0 left-0 right-0 z-50 bg-white dark:bg-gray-800 border-b border-gray-200 dark:border-gray-700"
      style={{ paddingTop: 'env(safe-area-inset-top, 0px)' }}
    >
      <div className="h-12 flex items-center justify-between px-4">
        <div className="flex items-center gap-1 text-indigo-600 dark:text-indigo-400">
          <BookOpen size={15} />
          <Music size={13} />
          <Film size={15} />
          <Gamepad2 size={13} />
          <span className="font-bold text-gray-900 dark:text-gray-100 text-sm ml-1.5">BOCollections</span>
        </div>

        <div className="flex items-center gap-3">
          {/* Local-build download — only ever present when this bundle was itself served by the
              live Vite dev server (import.meta.env.DEV), never in a production build (the LXC's
              nginx-served frontend or anything bundled into the native APK) — so a real
              deployment's behavior is untouched. Backed by DebugController's /debug/local-apk,
              populated by a local `./gradlew assembleDebug` run, not CI. */}
          {!isNativePlatform() && import.meta.env.DEV && (
            <a
              href="/api/debug/local-apk"
              download="bocollections-debug.apk"
              title="Download latest local build (from this dev server)"
              className="text-gray-400 dark:text-gray-500 hover:text-emerald-600 transition-colors p-1"
            >
              <FlaskConical size={18} />
            </a>
          )}
          {/* Debug APK sideload link — only useful in a plain browser, not inside the app itself */}
          {!isNativePlatform() && (
            <a
              href="https://pub-73de8ecb4a9644fc8072f4e6bb9c700a.r2.dev/bocollections/releases/latest/bocollections-debug.apk"
              download="bocollections-debug.apk"
              title="Download Android app (debug build)"
              className="text-gray-400 dark:text-gray-500 hover:text-indigo-600 transition-colors p-1"
            >
              <Download size={18} />
            </a>
          )}
          <Link
            to="/settings"
            className="text-gray-400 dark:text-gray-500 hover:text-indigo-600 transition-colors p-1"
            aria-label="Settings"
          >
            <Settings size={18} />
          </Link>
          {/* User initial badge */}
          <div className="w-7 h-7 rounded-full bg-indigo-100 dark:bg-indigo-900 text-indigo-700 dark:text-indigo-300 text-xs font-bold flex items-center justify-center">
            {initial}
          </div>
          <button
            onClick={handleLogout}
            className="text-gray-400 dark:text-gray-500 hover:text-red-500 transition-colors p-1"
            aria-label="Sign out"
          >
            <LogOut size={18} />
          </button>
        </div>
      </div>
    </header>
  );
}
