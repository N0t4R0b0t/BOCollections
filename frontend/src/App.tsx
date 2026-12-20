import { lazy, Suspense, useEffect, type ComponentType } from 'react';
import { BrowserRouter as Router, Routes, Route, Navigate } from 'react-router-dom';
import { useAuthStore } from './store/authStore';
import { reportBootDiagnostic } from './utils/bootDiagnostics';
import { isNativePlatform } from './utils/platform';
import { ProtectedRoute } from './components/ProtectedRoute';
import { RequireServerUrl } from './components/RequireServerUrl';
import { Spinner } from './components/ui/Spinner';
// The pre-auth entry points stay in the main chunk: they are small, and they are the first
// screen on a fresh install or after logout, so they should paint without a second request.
import { ConnectServerPage } from './pages/ConnectServerPage';
import { LoginPage } from './pages/LoginPage';
import { RegisterPage } from './pages/RegisterPage';

const CHUNK_RELOAD_KEY = 'bocollections:chunk-reload';

/**
 * React.lazy for a page module that uses a named export. If the chunk fails to load — typically
 * a tab left open across a redeploy, whose index still points at chunk hashes that no longer
 * exist — reload once to pick up the new index. A sessionStorage flag stops a reload loop when
 * the failure is real (offline, server down); then the error reaches ErrorBoundary instead of
 * leaving a blank screen.
 */
function lazyPage<K extends string>(
  load: () => Promise<Record<K, ComponentType>>,
  name: K,
) {
  return lazy(() =>
    load().then(
      (module) => {
        sessionStorage.removeItem(CHUNK_RELOAD_KEY);
        return { default: module[name] };
      },
      (error: unknown) => {
        if (!sessionStorage.getItem(CHUNK_RELOAD_KEY)) {
          sessionStorage.setItem(CHUNK_RELOAD_KEY, '1');
          window.location.reload();
          // Keep Suspense showing its fallback while the page reloads.
          return new Promise<never>(() => {});
        }
        sessionStorage.removeItem(CHUNK_RELOAD_KEY);
        throw error;
      },
    ),
  );
}

const CollectionsPage = lazyPage(() => import('./pages/CollectionsPage'), 'CollectionsPage');
const CollectionDetailPage = lazyPage(() => import('./pages/CollectionDetailPage'), 'CollectionDetailPage');
const CollectionSettingsPage = lazyPage(() => import('./pages/CollectionSettingsPage'), 'CollectionSettingsPage');
const CataloguePage = lazyPage(() => import('./pages/CataloguePage'), 'CataloguePage');
const ItemDetailPage = lazyPage(() => import('./pages/ItemDetailPage'), 'ItemDetailPage');
const ItemFormPage = lazyPage(() => import('./pages/ItemFormPage'), 'ItemFormPage');
const ScanSessionsPage = lazyPage(() => import('./pages/ScanSessionsPage'), 'ScanSessionsPage');
const ScanCapturePage = lazyPage(() => import('./pages/ScanCapturePage'), 'ScanCapturePage');
const ScanReviewPage = lazyPage(() => import('./pages/ScanReviewPage'), 'ScanReviewPage');
const AddPhotosPage = lazyPage(() => import('./pages/AddPhotosPage'), 'AddPhotosPage');
const ThriftSessionsPage = lazyPage(() => import('./pages/ThriftSessionsPage'), 'ThriftSessionsPage');
const ThriftCapturePage = lazyPage(() => import('./pages/ThriftCapturePage'), 'ThriftCapturePage');
const SettingsPage = lazyPage(() => import('./pages/SettingsPage'), 'SettingsPage');

function PageFallback() {
  return (
    <div className="flex min-h-screen items-center justify-center">
      <Spinner size="lg" />
    </div>
  );
}

function App() {
  const { initializeAuth } = useAuthStore();

  useEffect(() => {
    reportBootDiagnostic({ event: 'app-effect-ran', isNative: isNativePlatform() });
    initializeAuth();
  }, [initializeAuth]);

  return (
    <Router>
      <Suspense fallback={<PageFallback />}>
        <Routes>
          <Route path="/connect" element={<ConnectServerPage />} />
          <Route path="/login" element={<RequireServerUrl><LoginPage /></RequireServerUrl>} />
          <Route path="/register" element={<RequireServerUrl><RegisterPage /></RequireServerUrl>} />
          <Route path="/" element={<Navigate to="/collections" replace />} />

          <Route path="/collections" element={<ProtectedRoute><CollectionsPage /></ProtectedRoute>} />
          <Route path="/collections/:id" element={<ProtectedRoute><CollectionDetailPage /></ProtectedRoute>} />
          <Route path="/collections/:id/settings" element={<ProtectedRoute><CollectionSettingsPage /></ProtectedRoute>} />

          <Route path="/items" element={<ProtectedRoute><CataloguePage /></ProtectedRoute>} />
          <Route path="/items/new" element={<ProtectedRoute><ItemFormPage /></ProtectedRoute>} />
          <Route path="/items/:id" element={<ProtectedRoute><ItemDetailPage /></ProtectedRoute>} />
          <Route path="/items/:id/edit" element={<ProtectedRoute><ItemFormPage /></ProtectedRoute>} />
          <Route path="/items/:itemId/photos" element={<ProtectedRoute><AddPhotosPage /></ProtectedRoute>} />

          <Route path="/scan" element={<ProtectedRoute><ScanSessionsPage /></ProtectedRoute>} />
          <Route path="/scan/:sessionId" element={<ProtectedRoute><ScanCapturePage /></ProtectedRoute>} />
          <Route path="/scan/:sessionId/review" element={<ProtectedRoute><ScanReviewPage /></ProtectedRoute>} />
          <Route path="/scan/:sessionId/drafts/:draftId/photos" element={<ProtectedRoute><AddPhotosPage /></ProtectedRoute>} />
          <Route path="/thrift" element={<ProtectedRoute><ThriftSessionsPage /></ProtectedRoute>} />
          <Route path="/thrift/:sessionId" element={<ProtectedRoute><ThriftCapturePage /></ProtectedRoute>} />
          <Route path="/thrift/:sessionId/sightings/:sightingId/photos" element={<ProtectedRoute><AddPhotosPage /></ProtectedRoute>} />

          <Route path="/settings" element={<ProtectedRoute><SettingsPage /></ProtectedRoute>} />
        </Routes>
      </Suspense>
    </Router>
  );
}

export default App;
