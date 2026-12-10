/**
 * Batch 3 — minimal, feature-detecting access to the native shell bridge
 * `window.CmsNative` injected by the hardened Android WebView shell
 * (apps/android `com.cms.student.bridge.CmsJsBridge`).
 *
 * The bridge surface is fixed to exactly four read-only methods plus the
 * optional D-JS-AUTH seal pair and the optional Phase P web-session-end
 * notification; this module is the ONLY place that touches it, so the
 * contract stays auditable in one file:
 *
 *   window.CmsNative.hasNativeShell()    -> true
 *   window.CmsNative.getPlatform()       -> "android"
 *   window.CmsNative.getAppVersion()     -> versionName
 *   window.CmsNative.getInstallationId()  -> per-install device identity (UUID)
 *   window.CmsNative.sealForLocalPersistence?(blob)      -> "v1:<base64>"  (D-JS-AUTH, optional)
 *   window.CmsNative.unsealForLocalPersistence?(sealed)  -> blob           (D-JS-AUTH, optional)
 *   window.CmsNative.notifyWebSessionEnded?()            -> "wiped"|"kept_native_session" (Phase P, optional)
 *
 * SECURE BRIDGE MIGRATION (2026-12): the new APK injects NO JavaScript
 * interface at all — `window.CmsNative` exists only in the OLD production
 * shells (v0.2.0). Inside the new shell this module's identity getters serve
 * the warmed `shell.info` cache (see native-secure-bridge.ts — one boot-time
 * round-trip, snapshot reads thereafter), and the round-trip helpers gain
 * async twins that route over the secure channel first and fall back to the
 * legacy sync surface ONLY for old shells. Version compatibility, never a
 * security fallback: a device with the secure channel present NEVER touches
 * the legacy interface, and a plain browser touches neither.
 *
 * Everything is feature-detected: in a plain browser (no `window.CmsNative`) every
 * helper returns a falsy value and callers keep their existing web behavior, so the
 * browser builds are untouched. The native side re-checks the HTTPS origin
 * allowlist per call; outside the allowlisted origin it returns empty values, which
 * the helpers below also treat as "absent".
 */

import { SecureCapabilities, callSecureNative, hasSecureNativeBridge, secureShellInfoSnapshot } from './native-secure-bridge';

/** Typed shape of the native bridge — mirrors the Kotlin @JavascriptInterface surface. */
export interface CmsNativeBridge {
  hasNativeShell(): boolean;
  getPlatform(): string;
  getAppVersion(): string;
  getInstallationId(): string;
  /** D-JS-AUTH (2026-11-24): present only in shells that ship the token seal. */
  sealForLocalPersistence?(plaintext: string): string;
  /** D-JS-AUTH (2026-11-24): inverse of sealForLocalPersistence. */
  unsealForLocalPersistence?(sealed: string): string;
  /** Phase P (containment): present only in shells that ship the wipe notification. */
  notifyWebSessionEnded?(): string;
  /**
   * Offline completion follow-up (Owner decision 10): present only in shells that
   * ship the native watermark. The page publishes its student name + number for
   * the NATIVE overlay (display-only, fail-closed, never returned to JS).
   */
  publishStudentIdentity?(identityJson: string): string;
}

const NATIVE_BRIDGE_NAME = 'CmsNative';
const REQUIRED_METHODS: Array<keyof CmsNativeBridge> = [
  'hasNativeShell',
  'getPlatform',
  'getAppVersion',
  'getInstallationId',
];
/** Sanity cap so a broken/hostile injection can never smuggle a huge value into headers. */
const MAX_INSTALLATION_ID_LENGTH = 64;
/** Bound for the published watermark identity payload (name + student number). */
const MAX_STUDENT_IDENTITY_JSON_LENGTH = 2 * 1024;
/**
 * Envelope prefix the native seal puts on every sealed blob. Values without it
 * are legacy raw tokens (written before the seal shipped) and must pass through.
 */
export const SEALED_ENVELOPE_PREFIX = 'v1:';

function readNativeBridge(): CmsNativeBridge | null {
  const candidate = (globalThis as unknown as Record<string, unknown>)[NATIVE_BRIDGE_NAME];
  if (!candidate || typeof candidate !== 'object') return null;
  const bridge = candidate as unknown as Record<string, unknown>;
  if (REQUIRED_METHODS.some((method) => typeof bridge[method] !== 'function')) return null;
  return candidate as CmsNativeBridge;
}

/** True only when the native shell bridge is present and answers affirmatively. */
export function hasNativeShell(): boolean {
  // New APK: the secure object exists ONLY inside the allowlisted main frame
  // of the new shell — its presence is itself the affirmative answer.
  if (hasSecureNativeBridge()) return true;
  const bridge = readNativeBridge();
  if (!bridge) return false;
  try {
    return bridge.hasNativeShell() === true;
  } catch {
    return false;
  }
}

/** Native platform name ("android") or null outside the shell / when unavailable. */
export function getNativePlatform(): string | null {
  const secure = secureShellInfoSnapshot();
  if (secure && secure.platform.length > 0) return secure.platform;
  const bridge = readNativeBridge();
  if (!bridge) return null;
  try {
    const value = bridge.getPlatform();
    return typeof value === 'string' && value.length > 0 ? value : null;
  } catch {
    return null;
  }
}

/** Native app versionName or null outside the shell / when unavailable. */
export function getNativeAppVersion(): string | null {
  const secure = secureShellInfoSnapshot();
  if (secure && secure.appVersion.length > 0) return secure.appVersion;
  const bridge = readNativeBridge();
  if (!bridge) return null;
  try {
    const value = bridge.getAppVersion();
    return typeof value === 'string' && value.length > 0 ? value : null;
  } catch {
    return null;
  }
}

/**
 * Native installation id (UUID, same value the native offline path sends as
 * X-Installation-Id) or null outside the shell / when unavailable or malformed.
 * Used for header parity: inside the shell, web and native requests then share one
 * device identity. Never a credential — tokens stay out of the bridge by design.
 */
export function getNativeInstallationId(): string | null {
  // New APK: the warmed shell.info snapshot (main.tsx awaits it before first
  // render, so requests built afterwards carry the INSTALLATION identity —
  // never the browser `web-...` fallback inside the shell).
  const secure = secureShellInfoSnapshot();
  if (secure && secure.installationId.length > 0) return secure.installationId;
  const bridge = readNativeBridge();
  if (!bridge) return null;
  try {
    const value = bridge.getInstallationId();
    if (typeof value !== 'string') return null;
    const installationId = value.trim();
    if (installationId.length === 0 || installationId.length > MAX_INSTALLATION_ID_LENGTH) return null;
    return installationId;
  } catch {
    return null;
  }
}

// ---------------------------------------------------------------------------
// D-JS-AUTH (debt closure, 2026-11-24) — the optional remember-me token seal.
//
// Inside the Android shell, durable «تذكّرني» tokens are sealed with an
// AndroidKeyStore-bound AES-256-GCM key before they reach localStorage, so a
// disk dump / backup extraction of the WebView storage sees ciphertext only.
// The seal methods are OPTIONAL on the bridge (older shells lack them); every
// helper returns null when they are absent, so browser builds and pre-upgrade
// shells keep the previous raw-storage behavior. The native side re-checks the
// origin allowlist on every call; a denied origin answers "" → treated as null.
// ---------------------------------------------------------------------------

/** True when the shell exposes BOTH seal methods (availability probe, no data
 *  flows) — the dual-transport version lives with the async twins below. */
export function isTokenSealAvailableLegacy(): boolean {
  const bridge = readNativeBridge();
  if (!bridge) return false;
  return (
    typeof bridge.sealForLocalPersistence === 'function' &&
    typeof bridge.unsealForLocalPersistence === 'function'
  );
}

/** Seals a page-owned blob for durable storage; null outside the shell / on any failure. */
export function sealForLocalPersistence(plaintext: string): string | null {
  const bridge = readNativeBridge();
  if (!bridge || typeof bridge.sealForLocalPersistence !== 'function') return null;
  try {
    const sealed = bridge.sealForLocalPersistence(plaintext);
    if (typeof sealed !== 'string' || sealed.length === 0) return null;
    return sealed.startsWith(SEALED_ENVELOPE_PREFIX) ? sealed : null;
  } catch {
    return null;
  }
}

/** Unseals a sealed blob; null when not sealed here / on any failure. */
export function unsealForLocalPersistence(sealed: string): string | null {
  const bridge = readNativeBridge();
  if (!bridge || typeof bridge.unsealForLocalPersistence !== 'function') return null;
  try {
    const plaintext = bridge.unsealForLocalPersistence(sealed);
    return typeof plaintext === 'string' && plaintext.length > 0 ? plaintext : null;
  } catch {
    return null;
  }
}

/** True for values carrying the native seal envelope prefix (v1:). */
export function isSealedValue(value: string): boolean {
  return value.startsWith(SEALED_ENVELOPE_PREFIX);
}

// ---------------------------------------------------------------------------
// Phase P (containment) — the web-session-end wipe notification.
//
// clearSession() (the single choke point behind logout AND the 401 verdict)
// notifies the shell when the WEB session ends so the native side can wipe its
// offline stores (question-package envelopes + bridge runtime state; media
// cache too when no native session survives). The method is OPTIONAL on the
// bridge: older shells simply lack it, in which case this is an honest no-op
// (version-skew gap — nothing is faked). No data crosses web→native — the
// only direction of effect is native data DESTRUCTION.
// ---------------------------------------------------------------------------

/**
 * Tells the native side the web session ended. Returns the native status
 * code ("wiped" | "kept_native_session") or null outside the shell / on an
 * older shell without the method / on any failure (fail closed, never throw).
 */
export function nativeNotifyWebSessionEnded(): string | null {
  const bridge = readNativeBridge();
  if (!bridge || typeof bridge.notifyWebSessionEnded !== 'function') return null;
  try {
    const code = bridge.notifyWebSessionEnded();
    if (typeof code !== 'string') return null;
    const trimmed = code.trim();
    return trimmed.length > 0 ? trimmed : null;
  } catch {
    return null;
  }
}

/**
 * Offline completion follow-up (Owner decision 10) — publishes the student's
 * name + institutional number for the NATIVE watermark overlay (the native twin
 * of this app's useWatermark). Feature-detected per call: older shells expose no
 * method and the publish is an honest no-op. Display-only data — never a token,
 * never returned to JavaScript.
 */
export function nativePublishStudentIdentity(user: { fullName: string; studentNumber?: string | null }): boolean {
  const bridge = readNativeBridge();
  if (!bridge || typeof bridge.publishStudentIdentity !== 'function') return false;
  const fullName = user.fullName?.trim();
  if (!fullName) return false;
  const payload: Record<string, string> = { fullName: fullName.slice(0, 256) };
  const studentNumber = user.studentNumber?.trim();
  if (studentNumber) payload.studentNumber = studentNumber.slice(0, 256);
  try {
    const json = JSON.stringify(payload);
    if (json.length > MAX_STUDENT_IDENTITY_JSON_LENGTH) return false;
    return bridge.publishStudentIdentity(json) === 'published';
  } catch {
    return false;
  }
}

// ---------------------------------------------------------------------------
// SECURE BRIDGE MIGRATION (2026-12) — the async twins.
//
// The new APK's secure channel is asynchronous (WebMessageListener). These
// twins are THE canonical helpers for the new shell: secure channel first;
// the legacy synchronous surface below serves ONLY old production shells
// (documented version compatibility — the new app injects no interface at
// all, so no call inside the new shell can reach it). Plain browsers keep
// the falsy answers of the sync helpers.
// ---------------------------------------------------------------------------

/** True when BOTH seal paths exist for this environment (availability probe). */
export function isTokenSealAvailable(): boolean {
  if (hasSecureNativeBridge()) return true; // persistence.seal is allowlisted
  const bridge = readNativeBridge();
  if (!bridge) return false;
  return (
    typeof bridge.sealForLocalPersistence === 'function' &&
    typeof bridge.unsealForLocalPersistence === 'function'
  );
}

/**
 * Seals a page-owned blob for durable storage (async twin of
 * [sealForLocalPersistence]). Secure channel → one round-trip; legacy shell
 * → the synchronous call wrapped as a resolved promise; elsewhere → null.
 */
export async function sealForLocalPersistenceAsync(plaintext: string): Promise<string | null> {
  if (hasSecureNativeBridge()) {
    try {
      const sealed = await callSecureNative(SecureCapabilities.PERSISTENCE_SEAL, { plaintext });
      return typeof sealed === 'string' && sealed.startsWith(SEALED_ENVELOPE_PREFIX) ? sealed : null;
    } catch {
      return null;
    }
  }
  return sealForLocalPersistence(plaintext);
}

/**
 * Unseals a sealed blob (async twin of [unsealForLocalPersistence]).
 * Null when not sealed here / on any failure — same contract as the sync path.
 */
export async function unsealForLocalPersistenceAsync(sealed: string): Promise<string | null> {
  if (hasSecureNativeBridge()) {
    try {
      const plaintext = await callSecureNative(SecureCapabilities.PERSISTENCE_UNSEAL, { sealed });
      return typeof plaintext === 'string' && plaintext.length > 0 ? plaintext : null;
    } catch {
      return null;
    }
  }
  return unsealForLocalPersistence(sealed);
}

/**
 * Tells the native side the web session ended (async twin of
 * [nativeNotifyWebSessionEnded]) — the status code or null, fail-closed.
 */
export async function nativeNotifyWebSessionEndedAsync(): Promise<string | null> {
  if (hasSecureNativeBridge()) {
    try {
      const code = await callSecureNative(SecureCapabilities.SESSION_WEB_ENDED, {});
      if (typeof code !== 'string') return null;
      const trimmed = code.trim();
      return trimmed.length > 0 ? trimmed : null;
    } catch {
      return null;
    }
  }
  return nativeNotifyWebSessionEnded();
}

/**
 * Publishes the student's name + institutional number for the NATIVE
 * watermark overlay (async twin of [nativePublishStudentIdentity]).
 */
export async function nativePublishStudentIdentityAsync(
  user: { fullName: string; studentNumber?: string | null }
): Promise<boolean> {
  const fullName = user.fullName?.trim();
  if (!fullName) return false;
  const payload: Record<string, string> = { fullName: fullName.slice(0, 256) };
  const studentNumber = user.studentNumber?.trim();
  if (studentNumber) payload.studentNumber = studentNumber.slice(0, 256);
  const json = JSON.stringify(payload);
  if (json.length > MAX_STUDENT_IDENTITY_JSON_LENGTH) return false;
  if (hasSecureNativeBridge()) {
    try {
      const code = await callSecureNative(SecureCapabilities.IDENTITY_PUBLISH, { identityJson: json });
      return code === 'published';
    } catch {
      return false;
    }
  }
  return nativePublishStudentIdentity(user);
}
