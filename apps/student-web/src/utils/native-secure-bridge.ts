/**
 * SECURE MESSAGE BRIDGE client (Owner decision 2026-12 — the Android shell's
 * privileged `addJavascriptInterface` surface was REPLACED by androidx.webkit's
 * WebMessageListener channel injected as `window.cmsNativeSecure`).
 *
 * Wire protocol (JSON over string WebMessages):
 *   request : {"v":1,"id":"<correlation>","cap":"<capability>","args":{…}}
 *   response: {"v":1,"id":"<same>","ok":true,"result":"<status string>"}
 *             {"v":1,"id":"<same>","ok":false,"code":"<machine code>"}
 *
 * The native side validates the exact HTTPS origin + main frame on every
 * message, enforces the capability allowlist and size caps, and replies with
 * machine-readable codes — this client mirrors that contract and NEVER
 * interprets a failure as data.
 *
 * Migration posture (documented, deliberate):
 *  - `window.cmsNativeSecure` present (the new APK) → the async secure channel;
 *  - `window.CmsNative` present (OLD production APK 0.2.0 shells) → the
 *    legacy synchronous surface, wrapped as promises — version compatibility
 *    for live production installs, NOT a security fallback of the new app
 *    (the new APK contains no injected interface at all);
 *  - neither (plain browser, or a shell on an unsupported WebView provider) →
 *    absent: every helper answers null and the offline CTAs show the honest
 *    Arabic unsupported message. NO automatic weaker-interface fallback ever
 *    runs inside the NEW app.
 */

/** The injected object name (the native side owns this name). */
const SECURE_BRIDGE_NAME = 'cmsNativeSecure';

/** One request/reply round-trip bound (a hanging promise must never hang forever). */
const REQUEST_TIMEOUT_MS = 15_000;

/** The correlation-id source: URL-safe, opaque, never interpreted. */
function newCorrelationId(): string {
  const bytes = new Uint8Array(8);
  globalThis.crypto.getRandomValues(bytes);
  return Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('');
}

/** The typed secure object the Android shell injects into the allowlisted main frame. */
interface CmsSecureObject {
  postMessage(message: string): void;
  onmessage: ((event: { data: string }) => void) | null;
}

/** The typed reply envelope (see the native SecureBridgeProtocol). */
interface SecureReplyEnvelope {
  v: number;
  id: string;
  ok: boolean;
  result?: string;
  code?: string;
}

/** Reads the injected secure object (null outside the new shell). */
function readSecureObject(): CmsSecureObject | null {
  const candidate = (globalThis as unknown as Record<string, unknown>)[SECURE_BRIDGE_NAME];
  if (!candidate || typeof candidate !== 'object') return null;
  const bridge = candidate as unknown as Record<string, unknown>;
  if (typeof bridge['postMessage'] !== 'function') return null;
  return candidate as unknown as CmsSecureObject;
}

type ReplyResolver = {
  resolve: (envelope: SecureReplyEnvelope) => void;
  reject: (error: Error) => void;
  timer: ReturnType<typeof setTimeout>;
};

/** The pending-request map: correlation-id → resolver (one reply per id). */
const pendingReplies = new Map<string, ReplyResolver>();

/** Lazily wires the object's onmessage handler (idempotent, once the object exists). */
function ensureReplyListener(): CmsSecureObject | null {
  const secure = readSecureObject();
  if (!secure) return null;
  if ((secure as unknown as Record<string, unknown>)['__cmsWired'] !== true) {
    (secure as unknown as Record<string, unknown>)['__cmsWired'] = true;
    secure.onmessage = (event: { data: string }) => {
      try {
        const envelope = JSON.parse(event.data) as SecureReplyEnvelope;
        if (typeof envelope?.id !== 'string') return;
        const pending = pendingReplies.get(envelope.id);
        if (!pending) return; // a late/foreign reply is never interpreted
        pendingReplies.delete(envelope.id);
        clearTimeout(pending.timer);
        pending.resolve(envelope);
      } catch {
        // malformed reply → the affected request times out honestly
      }
    };
  }
  return secure;
}

/** True when the new shell's secure message channel is present. */
export function hasSecureNativeBridge(): boolean {
  return readSecureObject() !== null;
}

/**
 * ONE call over the secure channel. Resolves the capability's status string,
 * or rejects on timeout/absence — never guesses, never returns partial data.
 */
export function callSecureNative(cap: string, args: Record<string, unknown> = {}): Promise<string> {
  const secure = ensureReplyListener();
  if (!secure) return Promise.reject(new Error('secure bridge absent'));
  const id = newCorrelationId();
  const request = JSON.stringify({ v: 1, id, cap, args });
  return new Promise<string>((resolve, reject) => {
    const timer = setTimeout(() => {
      pendingReplies.delete(id);
      reject(new Error('secure bridge timeout'));
    }, REQUEST_TIMEOUT_MS);
    pendingReplies.set(id, {
      resolve: envelope => {
        if (envelope.ok && typeof envelope.result === 'string') resolve(envelope.result);
        else reject(new Error(envelope.code || 'secure bridge rejected the request'));
      },
      reject,
      timer,
    });
    try {
      secure.postMessage(request);
    } catch (error) {
      pendingReplies.delete(id);
      clearTimeout(timer);
      reject(error instanceof Error ? error : new Error('secure bridge failed'));
    }
  });
}

/**
 * The capability names (the native allowlist, mirrored for type-checking
 * call sites; unknown names fail closed on the native side anyway).
 */
export const SecureCapabilities = {
  SHELL_INFO: 'shell.info',
  CACHE_LIST: 'cache.list',
  CACHE_ENSURE: 'cache.ensure',
  CACHE_OPEN: 'cache.open',
  CACHE_STATUS: 'cache.status',
  CACHE_CANCEL: 'cache.cancel',
  CACHE_REMOVE: 'cache.remove',
  CACHE_CLEAR: 'cache.clear',
  PERSISTENCE_SEAL: 'persistence.seal',
  PERSISTENCE_UNSEAL: 'persistence.unseal',
  PACKAGES_LIST: 'packages.list',
  PACKAGES_DOWNLOAD: 'packages.download',
  PACKAGES_STATUS: 'packages.status',
  PACKAGES_REQUEST_STATUS: 'packages.requestStatus',
  PACKAGES_REMOVE: 'packages.remove',
  PACKAGES_REMOVE_CONFIRMED: 'packages.removeConfirmed',
  PACKAGES_OPEN: 'packages.open',
  PACKAGES_REVOCATIONS: 'packages.revocations',
  PACKAGES_STORAGE_SUMMARY: 'packages.storageSummary',
  COURSES_LIST: 'courses.list',
  COURSES_ENSURE: 'courses.ensure',
  COURSES_STATUS: 'courses.status',
  COURSES_REMOVE: 'courses.remove',
  COURSES_OPEN: 'courses.open',
  SESSION_WEB_ENDED: 'session.webEnded',
  IDENTITY_PUBLISH: 'identity.publish',
} as const;

/** One shell.info aggregate answer (the identity surface). */
export interface NativeShellInfo {
  hasNativeShell: boolean;
  platform: string;
  appVersion: string;
  installationId: string;
}

// ---------------------------------------------------------------------------
// Shell-info warm-up (the identity cache).
//
// The rest of the web app reads the installation identity SYNCHRONOUSLY
// (X-Installation-Id headers built inside the axios interceptor, login bodies).
// The secure channel is asynchronous, so the identity crosses ONCE at boot:
// `warmNativeBridge()` (main.tsx, before first render) performs the one
// `shell.info` round-trip and memoizes the answer; the sync getter then serves
// every later read from the cache. A wedged bridge never blocks first paint —
// the warm-up is bounded by [REQUEST_TIMEOUT_MS] and a failure caches null
// (the browser installation id keeps the app working, honestly degraded).
// ---------------------------------------------------------------------------

/** The cached shell info — set once by [warmNativeBridge]. */
let cachedShellInfo: NativeShellInfo | null = null;

/** True once the warm-up round-trip settled (success OR failure). */
let shellInfoSettled = false;

/** The memoized warm-up promise: exactly ONE round-trip per page load. */
let warmUpPromise: Promise<NativeShellInfo | null> | null = null;

/** Sync snapshot of the warmed shell info (null before/without the new shell). */
export function secureShellInfoSnapshot(): NativeShellInfo | null {
  return cachedShellInfo;
}

/** True when the shell.info answer already arrived (tests + diagnostics). */
export function isSecureShellInfoWarm(): boolean {
  return shellInfoSettled;
}

/** Parses + validates the native shell.info answer (junk-tolerant, fail-closed). */
function parseShellInfo(result: string): NativeShellInfo | null {
  try {
    const parsed = JSON.parse(result) as Partial<NativeShellInfo> | null;
    if (!parsed || typeof parsed !== 'object') return null;
    const platform = typeof parsed.platform === 'string' ? parsed.platform : '';
    const appVersion = typeof parsed.appVersion === 'string' ? parsed.appVersion : '';
    const installationId =
      typeof parsed.installationId === 'string' && parsed.installationId.length > 0 && parsed.installationId.length <= 64
        ? parsed.installationId
        : '';
    return {
      hasNativeShell: parsed.hasNativeShell === true,
      platform,
      appVersion,
      installationId,
    };
  } catch {
    return null;
  }
}

/**
 * The one-shot boot warm-up. Resolves as soon as the shell.info round-trip
 * settles: the parsed info, or null when the bridge is absent / failed /
 * answered junk. Never rejects — a failed warm-up is an honest null, and the
 * callers (main.tsx gate) proceed regardless.
 */
export function warmNativeBridge(): Promise<NativeShellInfo | null> {
  if (warmUpPromise) return warmUpPromise;
  warmUpPromise = (async () => {
    if (!hasSecureNativeBridge()) {
      // Plain browser, old production APK (legacy CmsNative only), or a
      // WebView provider without WebMessageListener: nothing to warm — the
      // legacy sync surface below answers identity calls directly.
      shellInfoSettled = true;
      return null;
    }
    try {
      const result = await callSecureNative(SecureCapabilities.SHELL_INFO, {});
      cachedShellInfo = parseShellInfo(result);
    } catch {
      cachedShellInfo = null; // timeout / native rejection / malformed reply
    }
    shellInfoSettled = true;
    return cachedShellInfo;
  })();
  return warmUpPromise;
}

/** Test hook: resets the warm-up memo so each test case warms its own shell. */
export function resetSecureShellInfoForTests(): void {
  cachedShellInfo = null;
  shellInfoSettled = false;
  warmUpPromise = null;
}
