import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { clearServerUrl, getServerUrl, setServerUrl, testServerUrl } from './serverUrl';

describe('server URL storage', () => {
  it('is null until one is set', () => {
    expect(getServerUrl()).toBeNull();
  });

  it('stores a normalized URL without whitespace or trailing slashes', () => {
    expect(setServerUrl('  https://collections.example.com///  ')).toBe('https://collections.example.com');
    expect(getServerUrl()).toBe('https://collections.example.com');
  });

  it('leaves an already-clean URL unchanged', () => {
    expect(setServerUrl('http://192.168.1.20:8080')).toBe('http://192.168.1.20:8080');
  });

  it('can be cleared', () => {
    setServerUrl('http://host');
    clearServerUrl();
    expect(getServerUrl()).toBeNull();
  });
});

describe('testServerUrl', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    fetchMock.mockReset();
    vi.stubGlobal('fetch', fetchMock);
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it('probes the health endpoint on the normalized URL and reports success', async () => {
    fetchMock.mockResolvedValue(new Response('{"status":"UP"}', { status: 200 }));
    await expect(testServerUrl(' http://host:8080/ ')).resolves.toBe(true);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(fetchMock.mock.calls[0][0]).toBe('http://host:8080/api/actuator/health');
  });

  it('reports failure for a non-2xx response', async () => {
    fetchMock.mockResolvedValue(new Response('nope', { status: 404 }));
    await expect(testServerUrl('http://host')).resolves.toBe(false);
  });

  it('reports failure when the request throws', async () => {
    fetchMock.mockRejectedValue(new TypeError('Failed to fetch'));
    await expect(testServerUrl('http://unreachable')).resolves.toBe(false);
  });

  it('gives up after 5 seconds', async () => {
    vi.useFakeTimers();
    fetchMock.mockImplementation(
      (_url, init) =>
        new Promise((_resolve, reject) => {
          init?.signal?.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')));
        }),
    );
    const result = testServerUrl('http://slow');
    await vi.advanceTimersByTimeAsync(4999);
    expect(fetchMock.mock.calls[0][1]?.signal?.aborted).toBe(false);
    await vi.advanceTimersByTimeAsync(1);
    await expect(result).resolves.toBe(false);
  });
});
