import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  getNativeAppVersion,
  getNativeInstallationId,
  getNativePlatform,
  hasNativeShell,
  isSealedValue,
  isTokenSealAvailable,
  nativeNotifyWebSessionEnded,
  nativePublishStudentIdentity,
  sealForLocalPersistence,
  unsealForLocalPersistence,
} from './native-bridge';
import { getOrCreateInstallationId } from '@/utils';

type MutableGlobal = Record<string, unknown>;

function installNativeBridge(overrides: Record<string, unknown> = {}): void {
  (globalThis as unknown as MutableGlobal).CmsNative = {
    hasNativeShell: () => true,
    getPlatform: () => 'android',
    getAppVersion: () => '0.1.0',
    getInstallationId: () => '11111111-2222-4333-8444-555555555555',
    ...overrides,
  };
}

function removeNativeBridge(): void {
  delete (globalThis as unknown as MutableGlobal).CmsNative;
}

/** D-JS-AUTH fixture: a fake seal shaped like the real AndroidKeyStore envelope. */
function installSealingBridge(overrides: Record<string, unknown> = {}): void {
  installNativeBridge({
    sealForLocalPersistence: (plaintext: string) => `v1:${plaintext}`,
    unsealForLocalPersistence: (sealed: string) => sealed.slice(3),
    ...overrides,
  });
}

describe('native shell bridge helper (Batch 3)', () => {
  beforeEach(() => {
    localStorage.clear();
    removeNativeBridge();
  });

  afterEach(() => {
    removeNativeBridge();
    localStorage.clear();
  });

  it('returns falsy for every helper when window.CmsNative is absent', () => {
    expect(hasNativeShell()).toBe(false);
    expect(getNativePlatform()).toBeNull();
    expect(getNativeAppVersion()).toBeNull();
    expect(getNativeInstallationId()).toBeNull();
  });

  it('detects the native shell when the bridge answers affirmatively', () => {
    installNativeBridge();

    expect(hasNativeShell()).toBe(true);
    expect(getNativePlatform()).toBe('android');
    expect(getNativeAppVersion()).toBe('0.1.0');
    expect(getNativeInstallationId()).toBe('11111111-2222-4333-8444-555555555555');
  });

  it('rejects malformed bridge objects instead of trusting partial surfaces', () => {
    (globalThis as unknown as MutableGlobal).CmsNative = {
      hasNativeShell: () => true,
      getPlatform: () => 'android',
      // getAppVersion / getInstallationId missing — must degrade to falsy everywhere.
    };

    expect(hasNativeShell()).toBe(false);
    expect(getNativePlatform()).toBeNull();
    expect(getNativeAppVersion()).toBeNull();
    expect(getNativeInstallationId()).toBeNull();
  });

  it('treats a throwing bridge as absent (fail closed, never propagate)', () => {
    installNativeBridge({
      hasNativeShell: () => {
        throw new Error('bridge unavailable');
      },
      getInstallationId: () => {
        throw new Error('bridge unavailable');
      },
    });

    expect(hasNativeShell()).toBe(false);
    expect(getNativeInstallationId()).toBeNull();
  });

  it('ignores blank, oversized, or non-string installation ids from the bridge', () => {
    installNativeBridge({ getInstallationId: () => '' });
    expect(getNativeInstallationId()).toBeNull();

    installNativeBridge({ getInstallationId: () => '   ' });
    expect(getNativeInstallationId()).toBeNull();

    installNativeBridge({ getInstallationId: () => 'x'.repeat(65) });
    expect(getNativeInstallationId()).toBeNull();

    installNativeBridge({ getInstallationId: () => 12345 as unknown as string });
    expect(getNativeInstallationId()).toBeNull();
  });

  it('keeps the browser fallback identity when the bridge is absent', () => {
    const installationId = getOrCreateInstallationId();

    expect(installationId).toMatch(/^web-[a-f0-9]{32}$/i);
    expect(localStorage.getItem('cms-device-fingerprint')).toBe(installationId);
  });

  it('prefers the native installation id for header parity inside the shell', () => {
    installNativeBridge();

    const installationId = getOrCreateInstallationId();

    expect(installationId).toBe('11111111-2222-4333-8444-555555555555');
    // The web fallback must NOT be created in the shell — one identity, no second id.
    expect(localStorage.getItem('cms-device-fingerprint')).toBeNull();
  });

  it('falls back to the browser identity when the bridge exists but returns no id', () => {
    installNativeBridge({ getInstallationId: () => '' });

    const installationId = getOrCreateInstallationId();

    expect(installationId).toMatch(/^web-[a-f0-9]{32}$/i);
    expect(localStorage.getItem('cms-device-fingerprint')).toBe(installationId);
  });
});

describe('native token seal helpers (D-JS-AUTH)', () => {
  beforeEach(() => {
    localStorage.clear();
    removeNativeBridge();
  });

  afterEach(() => {
    removeNativeBridge();
    localStorage.clear();
  });

  it('reports the seal unavailable in a plain browser and on pre-upgrade shells', () => {
    expect(isTokenSealAvailable()).toBe(false);
    expect(sealForLocalPersistence('blob')).toBeNull();
    expect(unsealForLocalPersistence('v1:blob')).toBeNull();

    // Old shell: four required methods, no seal pair — availability must stay false.
    installNativeBridge();
    expect(isTokenSealAvailable()).toBe(false);
    expect(sealForLocalPersistence('blob')).toBeNull();
    expect(unsealForLocalPersistence('v1:blob')).toBeNull();
  });

  it('seals and unseals page-owned blobs when the shell exposes the pair', () => {
    installSealingBridge();

    expect(isTokenSealAvailable()).toBe(true);
    const sealed = sealForLocalPersistence('{"accessToken":"a","refreshToken":"r"}');
    expect(sealed).toBe('v1:{"accessToken":"a","refreshToken":"r"}');
    expect(unsealForLocalPersistence(sealed!)).toBe('{"accessToken":"a","refreshToken":"r"}');
    expect(isSealedValue(sealed!)).toBe(true);
    expect(isSealedValue('raw-legacy-token')).toBe(false);
  });

  it('treats empty answers, wrong envelopes, and throwing bridges as absent (fail closed)', () => {
    installSealingBridge({ sealForLocalPersistence: () => '' });
    expect(sealForLocalPersistence('blob')).toBeNull();

    installSealingBridge({ sealForLocalPersistence: () => 'not-v1-envelope' });
    expect(sealForLocalPersistence('blob')).toBeNull();

    installSealingBridge({
      sealForLocalPersistence: () => { throw new Error('keystore gone'); },
      unsealForLocalPersistence: () => { throw new Error('keystore gone'); },
    });
    expect(sealForLocalPersistence('blob')).toBeNull();
    expect(unsealForLocalPersistence('v1:blob')).toBeNull();
  });
});

describe('native web-session-end notification (Phase P)', () => {
  beforeEach(() => {
    localStorage.clear();
    removeNativeBridge();
  });

  afterEach(() => {
    removeNativeBridge();
    localStorage.clear();
  });

  it('answers null in a plain browser and on pre-Phase-P shells without the method', () => {
    expect(nativeNotifyWebSessionEnded()).toBeNull();

    // Old shell: the four required methods, no wipe notification — no-op.
    installNativeBridge();
    expect(nativeNotifyWebSessionEnded()).toBeNull();
  });

  it('returns the native wipe outcome code when the shell exposes the method', () => {
    installNativeBridge({ notifyWebSessionEnded: () => 'wiped' });
    expect(nativeNotifyWebSessionEnded()).toBe('wiped');

    installNativeBridge({ notifyWebSessionEnded: () => 'kept_native_session' });
    expect(nativeNotifyWebSessionEnded()).toBe('kept_native_session');
  });

  it('trims the returned code', () => {
    installNativeBridge({ notifyWebSessionEnded: () => '  wiped  ' });
    expect(nativeNotifyWebSessionEnded()).toBe('wiped');
  });

  it('treats blank, non-string, and throwing answers as null (fail closed, never propagate)', () => {
    installNativeBridge({ notifyWebSessionEnded: () => '' });
    expect(nativeNotifyWebSessionEnded()).toBeNull();

    installNativeBridge({ notifyWebSessionEnded: () => '   ' });
    expect(nativeNotifyWebSessionEnded()).toBeNull();

    installNativeBridge({ notifyWebSessionEnded: () => 12345 as unknown as string });
    expect(nativeNotifyWebSessionEnded()).toBeNull();

    installNativeBridge({
      notifyWebSessionEnded: () => { throw new Error('bridge unavailable'); },
    });
    expect(nativeNotifyWebSessionEnded()).toBeNull();
  });
});

describe('native student identity publish (offline completion, Owner decision 10)', () => {
  it('is an honest no-op outside the shell and on older shells', () => {
    removeNativeBridge();
    expect(nativePublishStudentIdentity({ fullName: 'طالب' })).toBe(false);

    installNativeBridge({}); // no publishStudentIdentity method
    expect(nativePublishStudentIdentity({ fullName: 'طالب', studentNumber: '2026' })).toBe(false);
  });

  it('serializes the name and number and surfaces the published verdict', () => {
    const spy = vi.fn<(identityJson: string) => string>(() => 'published');
    installNativeBridge({ publishStudentIdentity: spy });
    expect(nativePublishStudentIdentity({ fullName: ' طالب التجربة ', studentNumber: ' 2026123 ' })).toBe(true);
    expect(spy).toHaveBeenCalledTimes(1);
    expect(JSON.parse(spy.mock.calls[0][0] as string)).toEqual({
      fullName: 'طالب التجربة',
      studentNumber: '2026123',
    });
  });

  it('omits a blank student number and fails closed on a blank name or a rejected publish', () => {
    const spy = vi.fn<(identityJson: string) => string>(() => 'published');
    installNativeBridge({ publishStudentIdentity: spy });
    expect(nativePublishStudentIdentity({ fullName: 'طالب' })).toBe(true);
    expect(JSON.parse(spy.mock.calls[0][0] as string)).toEqual({ fullName: 'طالب' });

    expect(nativePublishStudentIdentity({ fullName: '   ' })).toBe(false);
    expect(nativePublishStudentIdentity({ fullName: '' })).toBe(false);
    expect(spy).toHaveBeenCalledTimes(1); // the blank-name attempts never reached the bridge

    installNativeBridge({ publishStudentIdentity: () => 'invalid_args' });
    expect(nativePublishStudentIdentity({ fullName: 'طالب' })).toBe(false);
  });

  it('caps the published fields and never throws through to React', () => {
    const spy = vi.fn<(identityJson: string) => string>(() => 'published');
    installNativeBridge({ publishStudentIdentity: spy });
    expect(nativePublishStudentIdentity({ fullName: 'x'.repeat(400), studentNumber: 'y'.repeat(400) })).toBe(true);
    const payload = JSON.parse(spy.mock.calls[0][0] as string) as { fullName: string; studentNumber: string };
    expect(payload.fullName.length).toBe(256);
    expect(payload.studentNumber.length).toBe(256);

    installNativeBridge({
      publishStudentIdentity: () => {
        throw new Error('bridge exploded');
      },
    });
    expect(nativePublishStudentIdentity({ fullName: 'طالب' })).toBe(false);
  });
});
