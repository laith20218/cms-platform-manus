/**
 * Batch 3 — feature-detecting access to native capabilities exposed through
 * the Android WebView secure message channel.
 *
 * The historic `window.CmsNative` shape is retained as a type-only reference
 * for migration and tests. Its methods are never invoked. The current Android
 * shell is accessed only through `window.cmsNativeSecure`.
 *
 * SECURE-ONLY BRIDGE (2026-12): privileged calls use `window.cmsNativeSecure`
 * exclusively. A legacy `window.CmsNative` object may be detected only to
 * identify an unsupported old shell; none of its methods are invoked. Such a
 * shell keeps online browsing but native/offline capabilities fail closed.
 *
 * Everything is feature-detected: in a plain browser (no `window.CmsNative`) every
 * helper returns a falsy value and callers keep their existing web behavior, so the
 * browser builds are untouched. The native side re-checks the HTTPS origin
 * allowlist per call; outside the allowlisted origin it returns empty values, which
 * the helpers below also treat as "absent".
 */

import { SecureCapabilities, callSecureNative, hasSecureNativeBridge, secureShellInfoSnapshot } from './native-secure-bridge';

/** Historical surface shape. It is intentionally never invoked by this module. */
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
/** Bound for the published watermark identity payload (name + student number). */
const MAX_STUDENT_IDENTITY_JSON_LENGTH = 2 * 1024;
/**
 * Envelope prefix required on every sealed durable token. Unsealed values in
 * native storage are rejected rather than passed through.
 */
export const SEALED_ENVELOPE_PREFIX = 'v1:';

/** Presence-only check used to explain that a legacy shell lacks secure transport. */
function hasLegacyBridgeObject(): boolean {
  const candidate = (globalThis as unknown as Record<string, unknown>)[NATIVE_BRIDGE_NAME];
  return candidate !== null && typeof candidate === 'object';
}

/** True when an old native shell is present but does not expose secure messaging. */
export function hasUnsupportedLegacyNativeShell(): boolean {
  return !hasSecureNativeBridge() && hasLegacyBridgeObject();
}

/** True only when the native shell bridge is present and answers affirmatively. */
export function hasNativeShell(): boolean {
  // The secure object is the positive capability signal. Presence of the
  // legacy object only lets UI explain that this old shell is unsupported.
  return hasSecureNativeBridge() || hasLegacyBridgeObject();
}

/** Native platform name ("android") or null outside the shell / when unavailable. */
export function getNativePlatform(): string | null {
  const secure = secureShellInfoSnapshot();
  if (secure && secure.platform.length > 0) return secure.platform;
  return null;
}

/** Native app versionName or null outside the shell / when unavailable. */
export function getNativeAppVersion(): string | null {
  const secure = secureShellInfoSnapshot();
  if (secure && secure.appVersion.length > 0) return secure.appVersion;
  return null;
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
  return null;
}

// ---------------------------------------------------------------------------
// D-JS-AUTH (debt closure) — remember-me token sealing.
//
// Inside the Android shell, durable «تذكّرني» tokens are sealed with an
// AndroidKeyStore-bound AES-256-GCM key before they reach localStorage. Calls
// use only the secure message channel; unsupported old shells fail closed and
// browser storage behavior is handled in session-store.ts. The native side
// re-checks the origin allowlist on every call; denied calls fail closed.
// ---------------------------------------------------------------------------

/** Historical synchronous seal probe; secure-channel callers use isTokenSealAvailable. */
export function isTokenSealAvailableLegacy(): boolean {
  return false;
}

/** Seals a page-owned blob for durable storage; null outside the shell / on any failure. */
export function sealForLocalPersistence(plaintext: string): string | null {
  void plaintext;
  return null;
}

/** Unseals a sealed blob; null when not sealed here / on any failure. */
export function unsealForLocalPersistence(sealed: string): string | null {
  void sealed;
  return null;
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
// cache too when no native session survives). Unsupported old shells receive
// no notification. No data crosses web→native — only native data destruction.
// ---------------------------------------------------------------------------

/**
 * Tells the native side the web session ended. Returns the native status
 * code ("wiped" | "kept_native_session") or null outside a supported shell
 * or on any failure (fail closed, never throw).
 */
export function nativeNotifyWebSessionEnded(): string | null {
  return null;
}

/**
 * Offline completion follow-up (Owner decision 10) — publishes the student's
 * name + institutional number for the NATIVE watermark overlay (the native twin
 * of this app's useWatermark). Feature-detected per call: older shells expose no
 * method and the publish is an honest no-op. Display-only data — never a token,
 * never returned to JavaScript.
 */
export function nativePublishStudentIdentity(user: { fullName: string; studentNumber?: string | null }): boolean {
  void user;
  return false;
}

// ---------------------------------------------------------------------------
// SECURE-ONLY BRIDGE — asynchronous operations.
//
// The new APK's secure channel is asynchronous (WebMessageListener). These
// twins are THE canonical helpers; the legacy synchronous exports below are
// intentionally fail-closed because they cannot use the secure channel.
// ---------------------------------------------------------------------------

/** True when BOTH seal paths exist for this environment (availability probe). */
export function isTokenSealAvailable(): boolean {
  return hasSecureNativeBridge();
}

/**
 * Seals a page-owned blob for durable storage (async twin of
 * [sealForLocalPersistence]). Secure channel → one round-trip; unsupported
 * shells or browsers → null.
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
  return null;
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
  return null;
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
  return null;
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
  return false;
}
