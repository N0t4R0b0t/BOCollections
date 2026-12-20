import { beforeEach, describe, expect, it, vi } from 'vitest';

const { login, register } = vi.hoisted(() => ({ login: vi.fn(), register: vi.fn() }));
vi.mock('../api/apiClient', () => ({ apiClient: { login, register } }));

// The store reads localStorage once at module load (so a page refresh stays logged in), so each
// test gets a freshly imported store after arranging storage.
async function loadStore() {
  vi.resetModules();
  const { useAuthStore } = await import('./authStore');
  return useAuthStore;
}

const session = {
  userId: 7,
  email: 'ann@example.com',
  displayName: 'Ann',
  accessToken: 'access-1',
  refreshToken: 'refresh-1',
};

function storeSession() {
  localStorage.setItem('accessToken', 'access-0');
  localStorage.setItem('refreshToken', 'refresh-0');
  localStorage.setItem('userId', '7');
  localStorage.setItem('email', 'ann@example.com');
  localStorage.setItem('displayName', 'Ann');
}

describe('authStore', () => {
  beforeEach(() => {
    login.mockReset();
    register.mockReset();
  });

  describe('session restore', () => {
    it('starts logged out with empty storage', async () => {
      const store = await loadStore();
      expect(store.getState()).toMatchObject({ user: null, isAuthenticated: false, isLoading: false, error: null });
    });

    it('restores a stored session synchronously at creation', async () => {
      storeSession();
      const store = await loadStore();
      expect(store.getState().isAuthenticated).toBe(true);
      expect(store.getState().user).toEqual({ userId: 7, email: 'ann@example.com', displayName: 'Ann' });
    });

    it('stays logged out when part of the stored session is missing', async () => {
      storeSession();
      localStorage.removeItem('email');
      const store = await loadStore();
      expect(store.getState().isAuthenticated).toBe(false);
      expect(store.getState().user).toBeNull();
    });

    it('initializeAuth picks up a session stored after creation', async () => {
      const store = await loadStore();
      storeSession();
      store.getState().initializeAuth();
      expect(store.getState().isAuthenticated).toBe(true);
      expect(store.getState().user?.userId).toBe(7);
    });
  });

  describe('login', () => {
    it('stores tokens and user on success', async () => {
      login.mockResolvedValue({ data: session });
      const store = await loadStore();
      await store.getState().login('ann@example.com', 'pw');

      expect(login).toHaveBeenCalledWith('ann@example.com', 'pw');
      expect(store.getState()).toMatchObject({
        user: { userId: 7, email: 'ann@example.com', displayName: 'Ann' },
        isAuthenticated: true,
        isLoading: false,
        error: null,
      });
      expect(localStorage.getItem('accessToken')).toBe('access-1');
      expect(localStorage.getItem('refreshToken')).toBe('refresh-1');
      expect(localStorage.getItem('userId')).toBe('7');
      expect(localStorage.getItem('email')).toBe('ann@example.com');
      expect(localStorage.getItem('displayName')).toBe('Ann');
    });

    it('is loading while the request is in flight', async () => {
      let resolve!: (v: unknown) => void;
      login.mockReturnValue(new Promise((r) => { resolve = r; }));
      const store = await loadStore();
      const pending = store.getState().login('ann@example.com', 'pw');
      expect(store.getState().isLoading).toBe(true);
      resolve({ data: session });
      await pending;
      expect(store.getState().isLoading).toBe(false);
    });

    it('does not store a displayName the server did not send', async () => {
      login.mockResolvedValue({ data: { ...session, displayName: null } });
      const store = await loadStore();
      await store.getState().login('ann@example.com', 'pw');
      expect(localStorage.getItem('displayName')).toBeNull();
    });

    it('records the server message and rethrows on failure', async () => {
      const err = { response: { status: 401, data: { message: 'Bad credentials' } } };
      login.mockRejectedValue(err);
      const store = await loadStore();

      await expect(store.getState().login('ann@example.com', 'wrong')).rejects.toBe(err);
      expect(store.getState()).toMatchObject({ isAuthenticated: false, isLoading: false, error: 'Bad credentials' });
      expect(localStorage.getItem('accessToken')).toBeNull();
    });

    it('uses a generic message when the failure has none', async () => {
      login.mockRejectedValue(new Error('Network Error'));
      const store = await loadStore();
      await expect(store.getState().login('a', 'b')).rejects.toThrow();
      expect(store.getState().error).toBe('Login failed');
    });

    it('clears a previous error when retrying', async () => {
      login.mockRejectedValueOnce(new Error('x')).mockResolvedValueOnce({ data: session });
      const store = await loadStore();
      await expect(store.getState().login('a', 'b')).rejects.toThrow();
      await store.getState().login('a', 'b');
      expect(store.getState().error).toBeNull();
    });
  });

  describe('register', () => {
    it('stores tokens and the chosen displayName on success', async () => {
      register.mockResolvedValue({ data: { ...session, displayName: undefined } });
      const store = await loadStore();
      await store.getState().register('ann@example.com', 'pw', 'Annie');

      expect(register).toHaveBeenCalledWith('ann@example.com', 'pw', 'Annie');
      expect(store.getState().user).toEqual({ userId: 7, email: 'ann@example.com', displayName: 'Annie' });
      expect(store.getState().isAuthenticated).toBe(true);
      expect(localStorage.getItem('accessToken')).toBe('access-1');
      expect(localStorage.getItem('displayName')).toBe('Annie');
    });

    it('records the server message and rethrows on failure', async () => {
      register.mockRejectedValue({ response: { data: { message: 'Registration is disabled' } } });
      const store = await loadStore();
      await expect(store.getState().register('a', 'b', 'c')).rejects.toBeDefined();
      expect(store.getState()).toMatchObject({ isAuthenticated: false, isLoading: false, error: 'Registration is disabled' });
    });

    it('uses a generic message when the failure has none', async () => {
      register.mockRejectedValue(new Error('Network Error'));
      const store = await loadStore();
      await expect(store.getState().register('a', 'b', 'c')).rejects.toThrow();
      expect(store.getState().error).toBe('Registration failed');
    });
  });

  describe('logout', () => {
    it('drops the session from state and storage', async () => {
      storeSession();
      const store = await loadStore();
      store.setState({ error: 'stale' });
      store.getState().logout();

      expect(store.getState()).toMatchObject({ user: null, isAuthenticated: false, error: null });
      for (const key of ['accessToken', 'refreshToken', 'userId', 'email', 'displayName']) {
        expect(localStorage.getItem(key)).toBeNull();
      }
    });

    it('stays logged out after a reload', async () => {
      storeSession();
      (await loadStore()).getState().logout();
      expect((await loadStore()).getState().isAuthenticated).toBe(false);
    });

    // BUG: logout() calls localStorage.clear(), which also deletes non-auth settings: the native
    // app's configured server URL ('apiServerUrl', see utils/serverUrl) and the theme choice. On
    // Android, logging out therefore sends the user back to /connect (RequireServerUrl) to retype
    // the server address. Remove this `.fails` once logout removes only the auth keys.
    it.fails('BUG: keeps the configured server URL and theme', async () => {
      storeSession();
      localStorage.setItem('apiServerUrl', 'https://collections.example.com');
      localStorage.setItem('theme', 'dark');
      (await loadStore()).getState().logout();
      expect(localStorage.getItem('apiServerUrl')).toBe('https://collections.example.com');
      expect(localStorage.getItem('theme')).toBe('dark');
    });
  });
});
