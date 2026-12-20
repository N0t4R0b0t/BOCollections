import axios, { AxiosError, type AxiosResponse, type InternalAxiosRequestConfig } from 'axios';
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

// Every request — the app's own `http` instance and the bare-axios refresh call — goes through
// this fake adapter, so the 401 → refresh → retry / logout transitions run with no network.
type Handler = (config: InternalAxiosRequestConfig) => { status: number; data?: unknown };
let handler: Handler;
const requests: InternalAxiosRequestConfig[] = [];
// The retry reuses (and mutates) the original config object, so record headers at send time.
const sentAuth: unknown[] = [];

function respond(config: InternalAxiosRequestConfig, status: number, data: unknown = {}): Promise<AxiosResponse> {
  const response: AxiosResponse = { status, statusText: '', data, headers: {}, config };
  if (status >= 200 && status < 300) return Promise.resolve(response);
  return Promise.reject(new AxiosError(`HTTP ${status}`, 'ERR_BAD_REQUEST', config, null, response));
}

let apiClient: typeof import('./apiClient').apiClient;

beforeAll(async () => {
  // axios.create() copies the defaults at creation, so the adapter must be in place before
  // apiClient's module body runs.
  axios.defaults.adapter = (config) => {
    requests.push(config);
    // The interceptor has no retry guard (see the BUG test below), so a regression can loop
    // forever on resolved promises, which starves the test timeout. Fail fast instead.
    if (requests.length > 20) return Promise.reject(new Error('runaway request loop'));
    sentAuth.push(config.headers?.Authorization);
    const { status, data } = handler(config);
    return respond(config, status, data);
  };
  ({ apiClient } = await import('./apiClient'));
});

const isRefresh = (c: InternalAxiosRequestConfig) => c.url?.endsWith('/auth/refresh') ?? false;
const authHeader = (c: InternalAxiosRequestConfig) => c.headers?.Authorization;

describe('apiClient auth interceptors', () => {
  beforeEach(() => {
    requests.length = 0;
    sentAuth.length = 0;
    // jsdom cannot navigate; the interceptor's redirect to /login only logs "not implemented".
    vi.spyOn(console, 'error').mockImplementation(() => {});
  });

  it('sends the stored access token as a bearer header', async () => {
    localStorage.setItem('accessToken', 'access-1');
    handler = () => ({ status: 200, data: [] });
    await apiClient.getCollections();
    expect(requests[0].url).toBe('/collections');
    expect(requests[0].baseURL).toBe('/api');
    expect(sentAuth[0]).toBe('Bearer access-1');
  });

  it('sends no auth header when logged out', async () => {
    handler = () => ({ status: 200, data: [] });
    await apiClient.getCollections();
    expect(sentAuth[0]).toBeUndefined();
  });

  it('on 401 refreshes the tokens and retries the request with the new access token', async () => {
    localStorage.setItem('accessToken', 'expired');
    localStorage.setItem('refreshToken', 'refresh-1');
    handler = (c) => {
      if (isRefresh(c)) return { status: 200, data: { accessToken: 'access-2', refreshToken: 'refresh-2' } };
      return authHeader(c) === 'Bearer access-2' ? { status: 200, data: [{ id: 1 }] } : { status: 401 };
    };

    const res = await apiClient.getCollections();

    expect(res.data).toEqual([{ id: 1 }]);
    const refresh = requests.filter(isRefresh);
    expect(refresh).toHaveLength(1);
    expect(refresh[0].url).toBe('/api/auth/refresh');
    expect(JSON.parse(refresh[0].data as string)).toEqual({ refreshToken: 'refresh-1' });
    expect(localStorage.getItem('accessToken')).toBe('access-2');
    expect(localStorage.getItem('refreshToken')).toBe('refresh-2');
    expect(sentAuth.filter((_, i) => !isRefresh(requests[i]))).toEqual(['Bearer expired', 'Bearer access-2']);
  });

  it('on 401 with a rejected refresh token logs out and rejects', async () => {
    localStorage.setItem('accessToken', 'expired');
    localStorage.setItem('refreshToken', 'revoked');
    localStorage.setItem('userId', '7');
    handler = (c) => (isRefresh(c) ? { status: 403 } : { status: 401 });

    await expect(apiClient.getCollections()).rejects.toMatchObject({ response: { status: 401 } });
    expect(localStorage.getItem('accessToken')).toBeNull();
    expect(localStorage.getItem('refreshToken')).toBeNull();
    expect(localStorage.getItem('userId')).toBeNull();
  });

  it('on 401 without a refresh token logs out without trying to refresh', async () => {
    localStorage.setItem('accessToken', 'expired');
    handler = () => ({ status: 401 });

    await expect(apiClient.getCollections()).rejects.toMatchObject({ response: { status: 401 } });
    expect(requests.filter(isRefresh)).toHaveLength(0);
    expect(localStorage.getItem('accessToken')).toBeNull();
  });

  it('leaves the session alone for non-401 errors', async () => {
    localStorage.setItem('accessToken', 'access-1');
    localStorage.setItem('refreshToken', 'refresh-1');
    handler = () => ({ status: 500 });

    await expect(apiClient.getCollections()).rejects.toMatchObject({ response: { status: 500 } });
    expect(requests.filter(isRefresh)).toHaveLength(0);
    expect(localStorage.getItem('accessToken')).toBe('access-1');
  });

  // BUG: the retried request goes back through the same interceptor with no "already retried"
  // flag, so if the endpoint still answers 401 after a successful refresh, the client refreshes
  // and retries again, indefinitely (here capped by the fake server giving in on the 5th try).
  // Remove this `.fails` once the interceptor marks the retried config and refreshes at most once.
  it.fails('BUG: refreshes at most once when the retried request is still unauthorized', async () => {
    localStorage.setItem('accessToken', 'expired');
    localStorage.setItem('refreshToken', 'refresh-1');
    let attempts = 0;
    handler = (c) => {
      if (isRefresh(c)) return { status: 200, data: { accessToken: 'still-bad', refreshToken: 'refresh-1' } };
      attempts += 1;
      return attempts < 5 ? { status: 401 } : { status: 200, data: [] };
    };

    await apiClient.getCollections().catch(() => {});
    expect(requests.filter(isRefresh)).toHaveLength(1);
  });
});
