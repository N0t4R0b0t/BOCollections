import { defineConfig, devices } from '@playwright/test';

// The stack (backend jar + Vite preview) is started by scripts/run-local.sh, which then runs
// this config. Pointing E2E_BASE_URL at an already-running stack also works.
const baseURL = process.env.E2E_BASE_URL ?? 'http://localhost:5191';

export default defineConfig({
  testDir: './tests',
  // Tests share one backend/database; each test registers its own unique user, so they are
  // independent, but flows are serial inside a file.
  fullyParallel: false,
  workers: 1,
  retries: process.env.CI ? 1 : 0,
  forbidOnly: !!process.env.CI,
  reporter: process.env.CI ? [['list'], ['html', { open: 'never' }]] : [['list']],
  use: {
    baseURL,
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
  },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
});
