import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const bridgeMocks = vi.hoisted(() => ({
  seal: vi.fn(async (value: string): Promise<string | null> => `v1:${value}`),
  unseal: vi.fn(async (value: string) => value.startsWith('v1:') ? value.slice(3) : null),
  notify: vi.fn(async () => true),
}));

vi.mock('@/utils/native-secure-bridge', () => ({
  hasSecureNativeBridge: () => Boolean((globalThis as Record<string, unknown>).cmsNativeSecure),
}));

vi.mock('@/utils/native-bridge', () => ({
  isSealedValue: (value: string) => value.startsWith('v1:'),
  hasUnsupportedLegacyNativeShell: () => Boolean((globalThis as Record<string, unknown>).CmsNative),
  sealForLocalPersistenceAsync: bridgeMocks.seal,
  unsealForLocalPersistenceAsync: bridgeMocks.unseal,
  nativeNotifyWebSessionEndedAsync: bridgeMocks.notify,
}));

import {
  ACCESS_TOKEN_KEY,
  REFRESH_TOKEN_KEY,
  REMEMBER_ME_FLAG,
  readSession,
  restoreDurableSessionAsync,
  writeRotatedTokens,
  writeSession,
} from '@/services/session-store';

type MutableGlobal = Record<string, unknown>;
const legacyMethod = vi.fn(() => 'must-not-run');
const TOKENS = { accessToken: 'access.jwt.value', refreshToken: 'refresh.jwt.value' };
const ROTATED = { accessToken: 'access.jwt.rotated', refreshToken: 'refresh.jwt.rotated' };

function installLegacyShell(): void {
  (globalThis as unknown as MutableGlobal).CmsNative = {
    hasNativeShell: () => true,
    getPlatform: legacyMethod,
    sealForLocalPersistence: legacyMethod,
    unsealForLocalPersistence: legacyMethod,
    notifyWebSessionEnded: legacyMethod,
  };
}

describe('remember-me token persistence uses only the secure native channel', () => {
  beforeEach(() => {
    window.sessionStorage.clear();
    window.localStorage.clear();
    delete (globalThis as unknown as MutableGlobal).CmsNative;
    delete (globalThis as unknown as MutableGlobal).cmsNativeSecure;
    bridgeMocks.seal.mockReset().mockImplementation(async (value: string) => `v1:${value}`);
    bridgeMocks.unseal.mockReset().mockImplementation(async (value: string) => value.startsWith('v1:') ? value.slice(3) : null);
    bridgeMocks.notify.mockReset();
    legacyMethod.mockClear();
  });

  afterEach(() => {
    window.sessionStorage.clear();
    window.localStorage.clear();
    delete (globalThis as unknown as MutableGlobal).CmsNative;
    delete (globalThis as unknown as MutableGlobal).cmsNativeSecure;
  });

  it('retains browser remember-me behavior outside native shells', () => {
    writeSession(TOKENS, true);
    expect(localStorage.getItem(ACCESS_TOKEN_KEY)).toBe(TOKENS.accessToken);
    expect(localStorage.getItem(REFRESH_TOKEN_KEY)).toBe(TOKENS.refreshToken);
    expect(readSession()).toEqual(TOKENS);
  });

  it('keeps a legacy-shell login tab-scoped and never invokes CmsNative methods', () => {
    installLegacyShell();
    writeSession(TOKENS, true);

    expect(sessionStorage.getItem(ACCESS_TOKEN_KEY)).toBe(TOKENS.accessToken);
    expect(sessionStorage.getItem(REFRESH_TOKEN_KEY)).toBe(TOKENS.refreshToken);
    expect(localStorage.getItem(ACCESS_TOKEN_KEY)).toBeNull();
    expect(localStorage.getItem(REFRESH_TOKEN_KEY)).toBeNull();
    expect(localStorage.getItem(REMEMBER_ME_FLAG)).toBeNull();
    expect(readSession()).toEqual(TOKENS);
    writeRotatedTokens(ROTATED);
    expect(readSession()).toEqual(ROTATED);
    expect(localStorage.getItem(ACCESS_TOKEN_KEY)).toBeNull();
    expect(legacyMethod).not.toHaveBeenCalled();
  });

  it('persists only sealed values in a supported secure shell and restores them asynchronously', async () => {
    (globalThis as unknown as MutableGlobal).cmsNativeSecure = {};
    writeSession(TOKENS, true);
    await vi.waitFor(() => expect(localStorage.getItem(REFRESH_TOKEN_KEY)).toBe(`v1:${TOKENS.refreshToken}`));

    expect(localStorage.getItem(ACCESS_TOKEN_KEY)).toBe(`v1:${TOKENS.accessToken}`);
    expect(sessionStorage.getItem(ACCESS_TOKEN_KEY)).toBe(TOKENS.accessToken);
    window.sessionStorage.clear();
    await restoreDurableSessionAsync();
    expect(readSession()).toEqual(TOKENS);
  });

  it('does not write raw durable tokens when secure sealing fails', async () => {
    (globalThis as unknown as MutableGlobal).cmsNativeSecure = {};
    bridgeMocks.seal.mockResolvedValue(null);
    writeSession(TOKENS, true);

    await vi.waitFor(() => expect(localStorage.getItem(REMEMBER_ME_FLAG)).toBeNull());
    expect(localStorage.getItem(ACCESS_TOKEN_KEY)).toBeNull();
    expect(localStorage.getItem(REFRESH_TOKEN_KEY)).toBeNull();
    expect(sessionStorage.getItem(ACCESS_TOKEN_KEY)).toBe(TOKENS.accessToken);
    expect(readSession()).toEqual(TOKENS);
  });

  it('rejects raw durable values during secure-shell restore', async () => {
    (globalThis as unknown as MutableGlobal).cmsNativeSecure = {};
    localStorage.setItem(ACCESS_TOKEN_KEY, TOKENS.accessToken);
    localStorage.setItem(REFRESH_TOKEN_KEY, TOKENS.refreshToken);

    await restoreDurableSessionAsync();
    expect(localStorage.getItem(ACCESS_TOKEN_KEY)).toBeNull();
    expect(localStorage.getItem(REFRESH_TOKEN_KEY)).toBeNull();
    expect(readSession()).toBeNull();
    expect(bridgeMocks.unseal).not.toHaveBeenCalled();
  });
});
