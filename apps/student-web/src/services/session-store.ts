/**
 * Task 2 (Night Mission) — «تذكّرني» session storage abstraction.
 *
 * Wave 18.2 (D-06) removed the old «تذكّرني» checkbox because it was a SILENT
 * FAKE: the app always wrote tokens to sessionStorage, so the control promised
 * persistence that never existed. This module makes the promise REAL:
 *
 *  - Default (remember = false): tokens live in sessionStorage — wiped when the
 *    tab/browser closes (privacy-safe, identical to the pre-existing behavior).
 *  - Opt-in (remember = true): browsers keep the existing localStorage
 *    behavior; a supported Android shell persists only securely sealed tokens.
 *    An unsupported old native shell stays tab-scoped and asks the student to
 *    sign in again after the tab closes.
 *
 * Native sealing and unsealing use only the asynchronous origin-validated
 * `cmsNativeSecure` channel (AndroidKeyStore AES-256-GCM). Never fall back to
 * the legacy `CmsNative` bridge, and never write raw tokens durably from a
 * native shell, including when sealing fails or old raw records are found.
 * The tab-scoped sessionStorage mirror remains raw for the live tab; plain
 * browser storage behavior is unchanged. Sealing protects tokens AT REST only
 * — page code always holds the live session (see docs/security/PROTECTION-LIMITS.md).
 *
 * Server contract (unchanged, see SessionService.RotateAsync): refresh tokens
 * are single-use and every rotation opens a fresh 7-day sliding window, so a
 * remembered client that visits at least once a week keeps its session alive;
 * the refresh flow itself needs no changes beyond writing rotations back to
 * the store the session actually lives in.
 *
 * Security notes:
 *  - ONLY the tokens the app already uses are stored. The password is never
 *    persisted or logged.
 *  - clearSession() wipes both stores and invalidates pending async writes.
 *  - Phase P (containment): clearSession() additionally notifies the Android
 *    shell (best-effort) so its offline stores wipe with the web session.
 */

import {
  isSealedValue,
  nativeNotifyWebSessionEndedAsync,
  sealForLocalPersistenceAsync,
  unsealForLocalPersistenceAsync,
  hasUnsupportedLegacyNativeShell,
} from '@/utils/native-bridge';
import { hasSecureNativeBridge } from '@/utils/native-secure-bridge';

export const ACCESS_TOKEN_KEY = 'cms-access-token';
export const REFRESH_TOKEN_KEY = 'cms-refresh-token';
/** localStorage flag recording the student's «تذكّرني» choice. Survives page
 *  reloads so mid-session token rotations keep writing to the right store. */
export const REMEMBER_ME_FLAG = 'cms-remember-me';
/** localStorage cache of the last /me profile — durable ONLY for remembered
 *  sessions. Reopen hydrates the shell from it instantly while /me verifies
 *  in the background, so the login form never flashes on a valid session. */
export const REMEMBERED_USER_KEY = 'cms-remembered-user';

export interface SessionTokens {
  accessToken: string;
  refreshToken: string;
}

/** Shape stored under [REMEMBERED_USER_KEY]: the /me profile plus the moment
 *  it was cached, so consumers can reject a fossilized copy. */
export interface RememberedUser {
  user: unknown;
  cachedAt: number;
}

export function isRememberMeEnabled(): boolean {
  try {
    return localStorage.getItem(REMEMBER_ME_FLAG) === '1';
  } catch {
    return false;
  }
}

export function setRememberMe(enabled: boolean): void {
  try {
    if (enabled) localStorage.setItem(REMEMBER_ME_FLAG, '1');
    else localStorage.removeItem(REMEMBER_ME_FLAG);
  } catch {
    /* storage unavailable (private mode / disabled DOM storage): the flag is
       best-effort; tokens fall back to sessionStorage below. */
  }
}

/** Reads a raw tab-scoped token or a browser token. Native durable storage is
 *  read only by the secure async boot gate; old-shell storage is never opened. */
function readTokenFrom(storage: Storage, key: string): string | null {
  if (storage === localStorage && (hasSecureNativeBridge() || hasUnsupportedLegacyNativeShell())) return null;
  let raw: string | null;
  try {
    raw = storage.getItem(key);
  } catch {
    return null;
  }
  if (raw === null) return null;
  if (!isSealedValue(raw)) return raw;
  return null;
}

/** Browser-only raw persistence; native shells use the secure async writer or
 *  remain tab-scoped. */
function writeTokenTo(storage: Storage, key: string, token: string): void {
  storage.setItem(key, token);
}

// ---------------------------------------------------------------------------
// SECURE BRIDGE (2026-12) — the durable-session in-memory mirror.
//
// Inside the NEW APK the secure channel is asynchronous, so a sealed
// localStorage value cannot be unsealed synchronously mid-request. The boot
// gate (main.tsx → restoreDurableSessionAsync) unseals the durable pair ONCE
// into this mirror; readSession then serves it synchronously. The mirror is
// consulted ONLY when the secure bridge is present. Plain browsers keep their
// existing localStorage behavior; legacy native shells never read durable data.
// ---------------------------------------------------------------------------

/** The unsealed durable pair — populated once at boot, maintained on writes. */
let durableMirror: SessionTokens | null = null;
let durableWriteGeneration = 0;

/** The durable value for one key, ONLY inside the new shell (else null). */
function durableMirrorValue(key: keyof SessionTokens): string | null {
  if (!hasSecureNativeBridge()) return null;
  return durableMirror ? durableMirror[key] : null;
}

/** Writes the durable pair through the secure async seal path. If either seal
 *  fails, do not persist either token in plaintext or leave a partial pair. */
function persistDurablePairAsync(tokens: SessionTokens): void {
  const generation = ++durableWriteGeneration;
  void (async () => {
    try {
      const sealedAccess = await sealForLocalPersistenceAsync(tokens.accessToken);
      const sealedRefresh = await sealForLocalPersistenceAsync(tokens.refreshToken);
      if (generation !== durableWriteGeneration) return;
      if (!sealedAccess || !sealedRefresh) {
        localStorage.removeItem(ACCESS_TOKEN_KEY);
        localStorage.removeItem(REFRESH_TOKEN_KEY);
        localStorage.removeItem(REMEMBERED_USER_KEY);
        setRememberMe(false);
        return;
      }
      localStorage.setItem(ACCESS_TOKEN_KEY, sealedAccess);
      localStorage.setItem(REFRESH_TOKEN_KEY, sealedRefresh);
    } catch {
      if (generation === durableWriteGeneration) {
        try {
          localStorage.removeItem(ACCESS_TOKEN_KEY);
          localStorage.removeItem(REFRESH_TOKEN_KEY);
          localStorage.removeItem(REMEMBERED_USER_KEY);
          setRememberMe(false);
        } catch {
          /* storage unavailable; the active session remains tab-scoped */
        }
      }
      /* best-effort: a failed durable write never breaks the running tab */
    }
  })();
}

/** Read the active session. sessionStorage wins when both exist (the active
 *  tab's copy is always the freshest — it is where a non-persistent login
 *  lives and where rotations are mirrored for the current tab). Inside the
 *  new shell the durable pair arrives through the boot-hydrated mirror. */
export function readSession(): SessionTokens | null {
  let accessToken: string | null = null;
  let refreshToken: string | null = null;
  try {
    accessToken =
      readTokenFrom(sessionStorage, ACCESS_TOKEN_KEY) ??
      durableMirrorValue('accessToken') ??
      readTokenFrom(localStorage, ACCESS_TOKEN_KEY);
    refreshToken =
      readTokenFrom(sessionStorage, REFRESH_TOKEN_KEY) ??
      durableMirrorValue('refreshToken') ??
      readTokenFrom(localStorage, REFRESH_TOKEN_KEY);
  } catch {
    return null;
  }
  if (!accessToken || !refreshToken) return null;
  return { accessToken, refreshToken };
}

/** Persist a fresh login. `persistent` mirrors the student's «تذكّرني» choice. */
export function writeSession(tokens: SessionTokens, persistent: boolean): void {
  durableWriteGeneration += 1;
  setRememberMe(persistent);
  try {
    if (persistent) {
      if (hasSecureNativeBridge()) {
        // New shell: the tab-scoped mirror lands synchronously; the durable
        // sealed pair is written by the async path (best-effort, bounded).
        sessionStorage.setItem(ACCESS_TOKEN_KEY, tokens.accessToken);
        sessionStorage.setItem(REFRESH_TOKEN_KEY, tokens.refreshToken);
        durableMirror = { accessToken: tokens.accessToken, refreshToken: tokens.refreshToken };
        persistDurablePairAsync(tokens);
      } else if (hasUnsupportedLegacyNativeShell()) {
        // Without the secure channel, keep this login in the tab only.
        setRememberMe(false);
        sessionStorage.setItem(ACCESS_TOKEN_KEY, tokens.accessToken);
        sessionStorage.setItem(REFRESH_TOKEN_KEY, tokens.refreshToken);
        durableMirror = null;
        localStorage.removeItem(ACCESS_TOKEN_KEY);
        localStorage.removeItem(REFRESH_TOKEN_KEY);
        localStorage.removeItem(REMEMBERED_USER_KEY);
      } else {
        // Plain browser: retain the existing web Remember me behavior.
        writeTokenTo(localStorage, ACCESS_TOKEN_KEY, tokens.accessToken);
        writeTokenTo(localStorage, REFRESH_TOKEN_KEY, tokens.refreshToken);
        // Also mirror into sessionStorage: the active tab keeps a fast copy and
        // a mid-session flag flip can never strand the running tab.
        sessionStorage.setItem(ACCESS_TOKEN_KEY, tokens.accessToken);
        sessionStorage.setItem(REFRESH_TOKEN_KEY, tokens.refreshToken);
      }
    } else {
      sessionStorage.setItem(ACCESS_TOKEN_KEY, tokens.accessToken);
      sessionStorage.setItem(REFRESH_TOKEN_KEY, tokens.refreshToken);
      durableMirror = null;
      // A login WITHOUT «تذكّرني» must not resurrect an older remembered copy
      // after this tab closes — drop any stale persistent tokens AND profile
      // cache now (privacy: nothing durable may outlive the tab-scoped login).
      localStorage.removeItem(ACCESS_TOKEN_KEY);
      localStorage.removeItem(REFRESH_TOKEN_KEY);
      localStorage.removeItem(REMEMBERED_USER_KEY);
    }
  } catch {
    /* best-effort: unreadable storage leaves the caller unauthenticated */
  }
}

/** Write rotated tokens back into whichever store(s) currently hold a session,
 *  so the 401 → refresh → retry loop keeps the surviving copy fresh. */
export function writeRotatedTokens(tokens: SessionTokens): void {
  durableWriteGeneration += 1;
  try {
    const inSession = !!sessionStorage.getItem(REFRESH_TOKEN_KEY);
    const persistent = isRememberMeEnabled();
    if (inSession || !persistent) {
      sessionStorage.setItem(ACCESS_TOKEN_KEY, tokens.accessToken);
      sessionStorage.setItem(REFRESH_TOKEN_KEY, tokens.refreshToken);
    }
    if (persistent) {
      if (hasSecureNativeBridge()) {
        // New shell: rotations re-seal the durable pair through the async path.
        durableMirror = { accessToken: tokens.accessToken, refreshToken: tokens.refreshToken };
        persistDurablePairAsync(tokens);
      } else if (hasUnsupportedLegacyNativeShell()) {
        // Legacy native shell: never persist a raw durable JWT.
        setRememberMe(false);
        localStorage.removeItem(ACCESS_TOKEN_KEY);
        localStorage.removeItem(REFRESH_TOKEN_KEY);
        localStorage.removeItem(REMEMBERED_USER_KEY);
      } else {
        // Plain browser: retain the existing web Remember me behavior.
        writeTokenTo(localStorage, ACCESS_TOKEN_KEY, tokens.accessToken);
        writeTokenTo(localStorage, REFRESH_TOKEN_KEY, tokens.refreshToken);
      }
    }
  } catch {
    /* best-effort */
  }
}

/** Wipe every trace of the session (both stores + the flag). Idempotent. */
export function clearSession(): void {
  durableWriteGeneration += 1;
  setRememberMe(false);
  durableMirror = null;
  try {
    sessionStorage.removeItem(ACCESS_TOKEN_KEY);
    sessionStorage.removeItem(REFRESH_TOKEN_KEY);
    localStorage.removeItem(ACCESS_TOKEN_KEY);
    localStorage.removeItem(REFRESH_TOKEN_KEY);
    localStorage.removeItem(REMEMBERED_USER_KEY);
  } catch {
    /* best-effort */
  }
  // Phase P (containment) wipe hook — logout AND the 401 verdict both end up
  // here, so this is the single place the native offline stores learn the web
  // session died (question packages + bridge runtime state; media cache when
  // no native session survives). Best-effort, fires exactly ONCE per
  // clearSession call, and NEVER throws: unsupported old shells are not called
  // and a plain browser has no bridge at
  // all. No data crosses web→native — the only direction is native data
  // destruction. Static import: native-bridge is a leaf util (imports nothing
  // from services), so there is no import cycle.
  notifyNativeSideOfSessionEnd();
}

/** Phase P: the wrapped, once-per-clearSession native wipe notification. */
function notifyNativeSideOfSessionEnd(): void {
  try {
    if (hasSecureNativeBridge()) {
      // New shell: the notification crosses the async channel — fire-and-forget
      // with the same never-throw guarantee.
      void nativeNotifyWebSessionEndedAsync();
      return;
    }
  } catch {
    /* never let the wipe hook break logout */
  }
}

// ---------------------------------------------------------------------------
// Wave A (remember-me hardening) — durable /me profile cache.
//
// Reopen previously blocked on a single /me call before anything rendered: on
// a slow/cold API the student waited, then the catch-all wiped the session
// and the login form appeared even though the refresh token was valid. The
// cache below lets AuthProvider paint the authenticated shell immediately and
// reconcile with /me in the background. Only tokens and the public profile
// object are stored — never a password.
// ---------------------------------------------------------------------------

/** Cache the last known /me profile for remembered sessions. No-op when the
 *  student did not opt in (the strict tab-scoped session stays minimal). */
export function writeRememberedUser(user: unknown): void {
  if (!isRememberMeEnabled()) return;
  try {
    const payload: RememberedUser = { user, cachedAt: Date.now() };
    localStorage.setItem(REMEMBERED_USER_KEY, JSON.stringify(payload));
  } catch {
    /* best-effort */
  }
}

/** Read the cached profile of a remembered session, or null. A stored copy
 *  older than [maxAgeMs] is treated as absent (the background /me will
 *  replace it) so a fossilized profile can never masquerade as a login. */
export function readRememberedUser(maxAgeMs = REMEMBERED_USER_MAX_AGE_MS): unknown | null {
  try {
    if (!isRememberMeEnabled()) return null;
    const raw = localStorage.getItem(REMEMBERED_USER_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as RememberedUser;
    if (!parsed || typeof parsed !== 'object' || typeof parsed.cachedAt !== 'number') return null;
    if (Date.now() - parsed.cachedAt > maxAgeMs) return null;
    return parsed.user ?? null;
  } catch {
    return null;
  }
}

/** Freshness window for the cached profile — one refresh lifetime (7 days,
 *  see SessionService.RotateAsync). Within it the cached profile is rendered
 *  immediately; beyond it only the live /me verdict counts. */
export const REMEMBERED_USER_MAX_AGE_MS = 7 * 24 * 60 * 60 * 1000;

// ---------------------------------------------------------------------------
// SECURE BRIDGE (2026-12) — the boot gate hydration.
//
// main.tsx awaits this ONCE before first render (bounded — a wedged bridge
// can never hold the login form hostage). Inside the new shell it unseals the
// durable pair into the in-memory mirror so the very first request already
// carries the right Authorization header; browsers and unsupported shells
// are deliberately left to their own web/tab-scoped paths.
// ---------------------------------------------------------------------------

/**
 * Hydrates the durable-session mirror. No-op outside the new shell. Never
 * throws; a failed/absent unseal leaves the mirror empty (the honest
 * "no session" state the existing flow already handles).
 */
export async function restoreDurableSessionAsync(): Promise<void> {
  if (!hasSecureNativeBridge()) return;
  try {
    const rawAccess = localStorage.getItem(ACCESS_TOKEN_KEY);
    const rawRefresh = localStorage.getItem(REFRESH_TOKEN_KEY);
    if (!rawAccess || !rawRefresh) {
      durableMirror = null;
      return;
    }
    if (!isSealedValue(rawAccess) || !isSealedValue(rawRefresh)) {
      localStorage.removeItem(ACCESS_TOKEN_KEY);
      localStorage.removeItem(REFRESH_TOKEN_KEY);
      durableMirror = null;
      return;
    }
    const accessToken = await unsealForLocalPersistenceAsync(rawAccess);
    const refreshToken = await unsealForLocalPersistenceAsync(rawRefresh);
    // Fail closed: a torn/tampered durable pair reads as NO session — never
    // a half-restored one.
    if (!accessToken || !refreshToken) {
      localStorage.removeItem(ACCESS_TOKEN_KEY);
      localStorage.removeItem(REFRESH_TOKEN_KEY);
      localStorage.removeItem(REMEMBERED_USER_KEY);
      setRememberMe(false);
      durableMirror = null;
      return;
    }
    durableMirror = { accessToken, refreshToken };
  } catch {
    durableMirror = null;
  }
}
