import { create } from 'zustand';
import { apiClient } from '../api/apiClient';
import { AUTH_STORAGE_KEYS as K, clearAuthStorage } from '../utils/authStorage';
import type { User } from '../types';

interface AuthState {
  user: User | null;
  isAuthenticated: boolean;
  isLoading: boolean;
  error: string | null;
  login: (email: string, password: string) => Promise<void>;
  register: (email: string, password: string, displayName: string) => Promise<void>;
  logout: () => void;
  initializeAuth: () => void;
}

/**
 * Computed synchronously at store-creation time (before React's first render), not just inside
 * initializeAuth()'s useEffect — otherwise ProtectedRoute's very first render sees
 * isAuthenticated: false and redirects to /login before the effect ever restores the session,
 * which breaks a plain browser refresh (or any direct navigation) on every protected route.
 */
function loadStoredSession(): Pick<AuthState, 'user' | 'isAuthenticated'> {
  const token = localStorage.getItem(K.accessToken);
  const userId = localStorage.getItem(K.userId);
  const email = localStorage.getItem(K.email);
  const displayName = localStorage.getItem(K.displayName);
  if (token && userId && email) {
    return { user: { userId: parseInt(userId), email, displayName }, isAuthenticated: true };
  }
  return { user: null, isAuthenticated: false };
}

export const useAuthStore = create<AuthState>((set) => ({
  ...loadStoredSession(),
  isLoading: false,
  error: null,

  login: async (email, password) => {
    set({ isLoading: true, error: null });
    try {
      const res = await apiClient.login(email, password);
      const { userId, email: e, displayName, accessToken, refreshToken } = res.data;
      localStorage.setItem(K.accessToken, accessToken);
      localStorage.setItem(K.refreshToken, refreshToken);
      localStorage.setItem(K.userId, String(userId));
      localStorage.setItem(K.email, e);
      if (displayName) localStorage.setItem(K.displayName, displayName);
      set({ user: { userId, email: e, displayName }, isAuthenticated: true, isLoading: false });
    } catch (err: unknown) {
      const message = (err as { response?: { data?: { message?: string } } })?.response?.data?.message ?? 'Login failed';
      set({ error: message, isLoading: false });
      throw err;
    }
  },

  register: async (email, password, displayName) => {
    set({ isLoading: true, error: null });
    try {
      const res = await apiClient.register(email, password, displayName);
      const { userId, email: e, accessToken, refreshToken } = res.data;
      localStorage.setItem(K.accessToken, accessToken);
      localStorage.setItem(K.refreshToken, refreshToken);
      localStorage.setItem(K.userId, String(userId));
      localStorage.setItem(K.email, e);
      localStorage.setItem(K.displayName, displayName);
      set({ user: { userId, email: e, displayName }, isAuthenticated: true, isLoading: false });
    } catch (err: unknown) {
      const message = (err as { response?: { data?: { message?: string } } })?.response?.data?.message ?? 'Registration failed';
      set({ error: message, isLoading: false });
      throw err;
    }
  },

  logout: () => {
    clearAuthStorage();
    set({ user: null, isAuthenticated: false, error: null });
  },

  initializeAuth: () => {
    set(loadStoredSession());
  },
}));
