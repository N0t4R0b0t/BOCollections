import { create } from 'zustand';

export type Theme = 'light' | 'dark' | 'system';

const STORAGE_KEY = 'theme';

function systemPrefersDark(): boolean {
  return window.matchMedia('(prefers-color-scheme: dark)').matches;
}

function resolveIsDark(theme: Theme): boolean {
  return theme === 'system' ? systemPrefersDark() : theme === 'dark';
}

/** Applies (or removes) the `.dark` class on <html> — see global.css's @custom-variant. */
function applyTheme(theme: Theme) {
  document.documentElement.classList.toggle('dark', resolveIsDark(theme));
}

interface ThemeState {
  theme: Theme;
  setTheme: (theme: Theme) => void;
}

function loadStoredTheme(): Theme {
  const stored = localStorage.getItem(STORAGE_KEY);
  return stored === 'light' || stored === 'dark' || stored === 'system' ? stored : 'system';
}

const initialTheme = loadStoredTheme();
// Applied synchronously at module load (before React's first render) — same reasoning as
// authStore's loadStoredSession: waiting for a useEffect would paint one light-mode frame first
// on every load when the user has chosen dark, a visible flash.
applyTheme(initialTheme);

export const useThemeStore = create<ThemeState>((set) => ({
  theme: initialTheme,
  setTheme: (theme) => {
    localStorage.setItem(STORAGE_KEY, theme);
    applyTheme(theme);
    set({ theme });
  },
}));

// Re-resolve on OS theme change, but only while the user's actual choice is "system" — otherwise
// an explicit Light/Dark pick would get silently overridden by the OS flipping at sunset.
window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => {
  if (useThemeStore.getState().theme === 'system') applyTheme('system');
});
