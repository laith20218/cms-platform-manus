import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  getNativeAppVersion,
  getNativeInstallationId,
  getNativePlatform,
  hasNativeShell,
  hasUnsupportedLegacyNativeShell,
  isSealedValue,
  isTokenSealAvailable,
  nativeNotifyWebSessionEnded,
  nativePublishStudentIdentity,
  sealForLocalPersistence,
  unsealForLocalPersistence,
} from './native-bridge';
import { getOrCreateInstallationId } from '@/utils';

type MutableGlobal = Record<string, unknown>;

const legacy = {
  hasNativeShell: vi.fn(() => true),
  getPlatform: vi.fn(() => 'android'),
  getAppVersion: vi.fn(() => '0.1.0'),
  getInstallationId: vi.fn(() => '11111111-2222-4333-8444-555555555555'),
  sealForLocalPersistence: vi.fn((plaintext: string) => `v1:${plaintext}`),
  unsealForLocalPersistence: vi.fn((sealed: string) => sealed.slice(3)),
  notifyWebSessionEnded: vi.fn(() => 'wiped'),
  publishStudentIdentity: vi.fn(() => 'published'),
};

function installLegacyBridge(): void {
  (globalThis as unknown as MutableGlobal).CmsNative = legacy;
}

function removeBridges(): void {
  delete (globalThis as unknown as MutableGlobal).CmsNative;
  delete (globalThis as unknown as MutableGlobal).cmsNativeSecure;
}

function expectNoLegacyCalls(): void {
  for (const method of Object.values(legacy)) expect(method).not.toHaveBeenCalled();
}

beforeEach(() => {
  localStorage.clear();
  sessionStorage.clear();
  removeBridges();
  vi.clearAllMocks();
});

afterEach(() => {
  removeBridges();
  localStorage.clear();
  sessionStorage.clear();
});

describe('secure-only native bridge', () => {
  it('reports no shell in a plain browser and preserves the browser installation identity', () => {
    expect(hasNativeShell()).toBe(false);
    expect(hasUnsupportedLegacyNativeShell()).toBe(false);
    expect(getNativePlatform()).toBeNull();
    expect(getNativeAppVersion()).toBeNull();
    expect(getNativeInstallationId()).toBeNull();

    const installationId = getOrCreateInstallationId();
    expect(installationId).toMatch(/^web-[a-f0-9]{32}$/i);
    expect(localStorage.getItem('cms-device-fingerprint')).toBe(installationId);
  });

  it('detects an unsupported legacy shell without invoking any legacy method', () => {
    installLegacyBridge();

    // Presence-only detection lets the UI explain that this shell needs an update.
    expect(hasNativeShell()).toBe(true);
    expect(hasUnsupportedLegacyNativeShell()).toBe(true);

    // No identity, persistence, logout, or offline capability falls back to CmsNative.
    expect(getNativePlatform()).toBeNull();
    expect(getNativeAppVersion()).toBeNull();
    expect(getNativeInstallationId()).toBeNull();
    expect(isTokenSealAvailable()).toBe(false);
    expect(sealForLocalPersistence('secret')).toBeNull();
    expect(unsealForLocalPersistence('v1:secret')).toBeNull();
    expect(nativeNotifyWebSessionEnded()).toBeNull();
    expect(nativePublishStudentIdentity({ fullName: 'طالب' })).toBe(false);

    // Online identity stays in the ordinary browser namespace; no legacy call is made.
    expect(getOrCreateInstallationId()).toMatch(/^web-[a-f0-9]{32}$/i);
    expectNoLegacyCalls();
  });

  it('never claims a synchronous token sealer is available without a secure channel', () => {
    installLegacyBridge();
    expect(isTokenSealAvailable()).toBe(false);
    expect(sealForLocalPersistence('blob')).toBeNull();
    expect(unsealForLocalPersistence('v1:blob')).toBeNull();
    expectNoLegacyCalls();
  });

  it('recognizes sealed-envelope values without consulting a native bridge', () => {
    expect(isSealedValue('v1:opaque-ciphertext')).toBe(true);
    expect(isSealedValue('raw-token')).toBe(false);
    expectNoLegacyCalls();
  });
});
