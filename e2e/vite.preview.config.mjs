// e2e-only Vite config for `vite preview`: serves the built frontend/dist and proxies /api to
// the e2e backend (the main vite.config.ts only proxies in dev, `server.proxy` does not apply
// to preview). Deliberately does not import frontend/vite.config.ts.
import path from 'node:path';

const backend = process.env.E2E_BACKEND_URL ?? 'http://localhost:18081';

export default {
  root: path.resolve(import.meta.dirname, '../frontend'),
  preview: {
    host: '127.0.0.1',
    port: Number(process.env.E2E_PREVIEW_PORT ?? 5191),
    strictPort: true,
    proxy: { '/api': { target: backend, changeOrigin: false } },
  },
};
