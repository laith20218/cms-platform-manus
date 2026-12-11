import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  callSecureNative,
  hasSecureNativeBridge,
  resetSecureShellInfoForTests,
  SecureCapabilities,
  warmNativeBridge,
} from './native-secure-bridge';
import { hasNativeShell, getNativeInstallationId, nativePublishStudentIdentityAsync } from './native-bridge';
import { nativeListOfflinePackages } from './native-packages';

/**
 * SECURE BRIDGE MIGRATION (2026-12) — the WebMessageListener client's own
 * contract tests: envelope round-trip, correlation-id matching, bounded wait,
 * junk tolerance, the shell.info warm-up cache, and THE security property of
 * the dual transport: when the secure object is present, the legacy injected
 * interface is NEVER touched (no automatic weaker-interface fallback).
 */

type MutableGlobal = Record<string, unknown>;

/**
 * Installs a fake `cmsNativeSecure` object shaped exactly like the Android
 * WebMessageListener JS surface: postMessage(request) → echoes one typed reply
 * envelope via onmessage, under the caller's control.
 */
function installSecureBridge(reply: (cap: string, args: Record<string, unknown>) => string | Error) {
  let handler: ((event: { data: string }) => void) | null = null;
  const secure = {
    postMessage(message: string) {
      const parsed = JSON.parse(message) as { v: number; id: string; cap: string; args: Record<string, unknown> };
      const answered = reply(parsed.cap, parsed.args ?? {});
      const envelope =
        answered instanceof Error
          ? { v: 1, id: parsed.id, ok: false, code: answered.message }
          : { v: 1, id: parsed.id, ok: true, result: answered };
      // async, like the real JavaScriptReplyProxy
      setTimeout(() => handler?.({ data: JSON.stringify(envelope) }), 0);
    },
    get onmessage() { return handler; },
    set onmessage(next: ((event: { data: string }) => void) | null) { handler = next; },
  };
  (globalThis as unknown as MutableGlobal).cmsNativeSecure = secure;
  return secure;
}

function removeBridges() {
  delete (globalThis as unknown as MutableGlobal).cmsNativeSecure;
  delete (globalThis as unknown as MutableGlobal).CmsNative;
}

describe('secure message bridge client', () => {
  beforeEach(() => {
    removeBridges();
    resetSecureShellInfoForTests();
  });
  afterEach(() => {
    removeBridges();
    resetSecureShellInfoForTests();
    vi.restoreAllMocks();
  });

  it('reports absence honestly in a plain browser', () => {
    expect(hasSecureNativeBridge()).toBe(false);
  });

  it('completes one typed round-trip and resolves the capability status', async () => {
    const seen: Array<{ cap: string; args: Record<string, unknown> }> = [];
    installSecureBridge((cap, args) => {
      seen.push({ cap, args });
      return 'started';
    });
    await expect(callSecureNative('packages.download', { requestJson: '{}' })).resolves.toBe('started');
    expect(seen).toEqual([{ cap: 'packages.download', args: { requestJson: '{}' } }]);
  });

  it('never interprets a late or foreign reply as data (correlation ids)', async () => {
    let handler: ((event: { data: string }) => void) | null = null;
    const secure = {
      postMessage(message: string) {
        const parsed = JSON.parse(message) as { id: string };
        // A foreign/late reply for an UNKNOWN id arrives FIRST…
        handler?.({ data: JSON.stringify({ v: 1, id: 'deadbeef', ok: true, result: 'hijacked' }) });
        // …then the genuine reply.
        setTimeout(() => handler?.({ data: JSON.stringify({ v: 1, id: parsed.id, ok: true, result: 'ready' }) }), 0);
      },
      get onmessage() { return handler; },
      set onmessage(next: ((event: { data: string }) => void) | null) { handler = next; },
    };
    (globalThis as unknown as MutableGlobal).cmsNativeSecure = secure;
    await expect(callSecureNative(SecureCapabilities.PACKAGES_STATUS, { packageId: 'p1' })).resolves.toBe('ready');
  });

  it('surfaces a native rejection code as a failed promise (never fake data)', async () => {
    installSecureBridge(() => new Error('denied_auth'));
    await expect(callSecureNative(SecureCapabilities.PACKAGES_LIST, {})).rejects.toThrow('denied_auth');
  });

  it('drops malformed replies without crashing (the affected request times out honestly)', async () => {
    let handler: ((event: { data: string }) => void) | null = null;
    const secure = {
      postMessage(message: string) {
        const parsed = JSON.parse(message) as { id: string };
        setTimeout(() => handler?.({ data: 'not json' }), 0);
        void parsed;
      },
      get onmessage() { return handler; },
      set onmessage(next: ((event: { data: string }) => void) | null) { handler = next; },
    };
    (globalThis as unknown as MutableGlobal).cmsNativeSecure = secure;
    await expect(callSecureNative(SecureCapabilities.CACHE_LIST, {})).rejects.toThrow();
  }, 20_000);

  it('warmNativeBridge caches shell.info and serves the installation identity synchronously', async () => {
    installSecureBridge((cap) => {
      if (cap === SecureCapabilities.SHELL_INFO) {
        return JSON.stringify({
          hasNativeShell: true,
          platform: 'android',
          appVersion: '1.2.0',
          installationId: '22222222-3333-4444-8555-666666666666',
        });
      }
      return new Error('unknown_capability');
    });
    expect(hasNativeShell()).toBe(true); // the object's presence IS the shell proof
    await warmNativeBridge();
    expect(getNativeInstallationId()).toBe('22222222-3333-4444-8555-666666666666');
  });

  it('a failed warm-up caches null — the browser fallback identity stays honest', async () => {
    installSecureBridge(() => new Error('timeout'));
    await warmNativeBridge();
    expect(getNativeInstallationId()).toBeNull();
  });

  it('publishes the student identity through the secure channel only', async () => {
    const seen: string[] = [];
    installSecureBridge((cap, args) => {
      seen.push(cap);
      void args;
      return 'published';
    });
    const ok = await nativePublishStudentIdentityAsync({ fullName: 'طالب القلب', studentNumber: '12345' });
    expect(ok).toBe(true);
    expect(seen).toEqual([SecureCapabilities.IDENTITY_PUBLISH]);
  });

  it('rejects an empty name honestly (no payload leaves the page)', async () => {
    installSecureBridge(() => 'published');
    await expect(nativePublishStudentIdentityAsync({ fullName: '   ' })).resolves.toBe(false);
  });
});

describe('dual transport routing (the no-fallback security property)', () => {
  beforeEach(() => {
    removeBridges();
    resetSecureShellInfoForTests();
  });
  afterEach(() => {
    removeBridges();
    resetSecureShellInfoForTests();
    vi.restoreAllMocks();
  });

  it('routes through the SECURE channel when present — the legacy interface is never touched', async () => {
    const legacyProbe = vi.fn(() => JSON.stringify([]));
    // The legacy surface exists too (old-APK shape) but MUST stay inert inside
    // the new shell: any call to it here would prove an automatic fallback.
    (globalThis as unknown as MutableGlobal).CmsNative = {
      hasNativeShell: () => true,
      getPlatform: () => 'android',
      getAppVersion: () => '0.2.0',
      getInstallationId: () => 'legacy-identity',
      listOfflinePackages: legacyProbe,
      downloadOfflinePackage: () => 'started',
      offlinePackageStatus: () => 'absent',
      removeOfflinePackage: () => 'removed',
      openOfflineExam: () => 'opening',
    };
    installSecureBridge((cap) => {
      if (cap === SecureCapabilities.PACKAGES_LIST) {
        return JSON.stringify([
          { packageId: 'pkg-secure', subjectIds: ['sub-1'], status: 'active', expiresAt: '2999-01-01T00:00:00Z' },
        ]);
      }
      return new Error('unexpected capability');
    });

    const rows = await nativeListOfflinePackages();
    expect(rows).not.toBeNull();
    expect(rows!).toHaveLength(1);
    expect(rows![0].packageId).toBe('pkg-secure');
    expect(legacyProbe).not.toHaveBeenCalled();
  });

  it('falls back to the legacy surface ONLY when the secure object is absent (old APK)', async () => {
    const legacyProbe = vi.fn(() =>
      JSON.stringify([{ packageId: 'pkg-legacy', subjectIds: ['sub-1'], status: 'active', expiresAt: '2999-01-01T00:00:00Z' }]),
    );
    (globalThis as unknown as MutableGlobal).CmsNative = {
      hasNativeShell: () => true,
      getPlatform: () => 'android',
      getAppVersion: () => '0.2.0',
      getInstallationId: () => 'legacy-identity',
      listOfflinePackages: legacyProbe,
      downloadOfflinePackage: () => 'started',
      offlinePackageStatus: () => 'absent',
      removeOfflinePackage: () => 'removed',
      openOfflineExam: () => 'opening',
    };
    const rows = await nativeListOfflinePackages();
    expect(rows![0].packageId).toBe('pkg-legacy');
    expect(legacyProbe).toHaveBeenCalledTimes(1);
  });

  it('answers null honestly when neither transport exists (plain browser)', async () => {
    await expect(nativeListOfflinePackages()).resolves.toBeNull();
  });
});
