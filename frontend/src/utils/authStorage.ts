/** The only localStorage keys owned by auth. Logout must remove exactly these, never clear(). */
export const AUTH_STORAGE_KEYS = {
  accessToken: 'accessToken',
  refreshToken: 'refreshToken',
  userId: 'userId',
  email: 'email',
  displayName: 'displayName',
} as const;

/** Removes the session but keeps unrelated settings (apiServerUrl, theme). */
export function clearAuthStorage(): void {
  Object.values(AUTH_STORAGE_KEYS).forEach((k) => localStorage.removeItem(k));
}
