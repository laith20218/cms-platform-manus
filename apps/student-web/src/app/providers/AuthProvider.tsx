import { useEffect, useState, type ReactNode } from 'react';
import { authApi } from '@/features/auth/services/auth-api';
import { clearEntitlementToken } from '@/features/entitlements/services/entitlement-api';
import { notifySessionExpired } from '@/services/session-expiry';
import {
  readSession,
  writeSession,
  writeRotatedTokens,
  clearSession,
  writeRememberedUser,
  readRememberedUser,
} from '@/services/session-store';
import { isSessionEndingFailure } from '@/utils/api-error';
// Offline follow-up (Owner decision, req. 15): EXPLICIT logout warns about
// unsynchronized offline answers BEFORE the Phase-P wipe; deletion happens only
// after the student confirms. Cancelling/dismissing retains everything and does
// not log out. The auto-package markers are cleared on the confirmed logout so a
// fresh login re-attempts first-visit downloads.
import { countPendingOfflineAnswers } from '@/features/offline/offlineLogoutGuard';
import { clearAutoPackageMarkers } from '@/features/offline/useAutoSubjectPackage';
// Offline completion follow-up (Owner decision 10): publish the logged-in
// student's name + number to the shell for the NATIVE watermark overlay.
import { nativePublishStudentIdentityAsync } from '@/utils/native-bridge';
import { CenteredDialog } from '@/components/ui/Overlays';
import { AuthContext, type User } from './auth-context';

/** Wave A (remember-me hardening): max attempts for the background /me verify
 *  on app start. Each attempt runs against the live API; when all fail with a
 *  transport fault (offline / Render cold start), the shell keeps showing the
 *  cached session UI instead of a login form. */
const RESTORE_VERIFY_MAX_ATTEMPTS = 3;
/** Delay between background verify attempts (first retry after ~2 s). */
const RETRY_BASE_DELAY_MS = 2000;

export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<User | null>(null);
  const [isLoading, setIsLoading] = useState(true);

  // Offline completion follow-up (Owner decision 10): whenever an
  // authenticated user is present (instant hydration, login, or /me verify),
  // publish the watermark identity to the shell. Dual transport: the async
  // twin routes the new APK's secure channel and falls back to the legacy sync
  // surface for old shells — fail-closed everywhere, never blocks the UI.
  useEffect(() => {
    if (user) void nativePublishStudentIdentityAsync(user);
  }, [user]);

  useEffect(() => {
    // Task 2 (Night) + Wave A hardening — «تذكّرني» restore:
    //
    // 1. A remembered session hydrates the shell INSTANTLY from the cached
    //    profile (see session-store readRememberedUser), so a valid reopen
    //    never flashes the login form while /me is in flight.
    // 2. The session is wiped ONLY on a definitive server verdict (401/403
    //    via isSessionEndingFailure). The API hosts on Render; a cold-start
    //    timeout on /me used to clearSession() + toast "session expired" —
    //    logging the student out of a perfectly valid remembered session.
    //    Transport faults now keep the session and retry (bounded), because
    //    the server never ruled it dead.
    // 3. Explicit logout / refresh rejection still requires login — the
    //    verdict paths and logout() are unchanged.
    const tokens = readSession();

    if (!tokens) {
      setIsLoading(false);
      return;
    }

    // Instant hydration for remembered sessions (fresh cache only).
    const cachedUser = readRememberedUser() as User | null;
    if (cachedUser) {
      setUser(cachedUser);
      setIsLoading(false);
    }

    let cancelled = false;

    const verify = (attempt: number): void => {
      authApi.me()
        .then((freshUser) => {
          if (cancelled) return;
          setUser(freshUser);
          setIsLoading(false);
          writeRememberedUser(freshUser);
        })
        .catch((error: unknown) => {
          if (cancelled) return;

          // Only the server may end a remembered session: a 401/403 verdict
          // from /me (access token dead AND refresh rejected). Offline,
          // timeouts, 429, and 5xx keep the session — retry instead.
          if (isSessionEndingFailure(error)) {
            clearSession();
            clearEntitlementToken();
            setUser(null);
            setIsLoading(false);
            // Wave 12.5.A (Group 3) — the fail-closed logout keeps its single
            // honest toast: this really is "session ended, log in again".
            notifySessionExpired();
            return;
          }

          // Transport/server fault: keep the (possibly cached) session UI.
          if (attempt < RESTORE_VERIFY_MAX_ATTEMPTS - 1) {
            setTimeout(() => { if (!cancelled) verify(attempt + 1); }, RETRY_BASE_DELAY_MS * (attempt + 1));
            return;
          }

          // Exhausted retries while offline: leave the cached session in
          // place. The next authenticated API call walks the normal
          // 401 → refresh → retry path and resolves the question honestly.
          setIsLoading(false);
        });
    };

    verify(0);

    return () => { cancelled = true; };
  }, []);

  const completeAuthentication = (response: { accessToken: string; refreshToken: string; user: User }, options?: { remember?: boolean }) => {
    writeSession(
      { accessToken: response.accessToken, refreshToken: response.refreshToken },
      // Default OFF (privacy-safe): only an explicit «تذكّرني» opt-in persists.
      options?.remember === true,
    );
    // Wave A — refresh the profile cache on every successful auth so the
    // next reopen hydrates from current data (remembered sessions only).
    writeRememberedUser(response.user);
    setUser(response.user);
  };

  const login = async (phone: string, password: string, options?: { remember?: boolean }) => {
    completeAuthentication(await authApi.login(phone, password), options);
  };

  /** The REAL logout (unguarded): server logout best-effort, then local wipe. */
  const performLogout = async () => {
    try {
      await authApi.logout();
    } catch {
      // Local fail-closed cleanup is still required when the network is unavailable.
    } finally {
      clearSession();
      clearEntitlementToken();
      clearAutoPackageMarkers();
      setUser(null);
      window.location.assign('/login');
    }
  };

  /**
   * Offline follow-up (req. 15): STUDENT-INITIATED logout only. When unsent
   * offline answers exist, the confirmation dialog opens INSTEAD of logging
   * out; the student's choice to cancel or dismiss retains the content and
   * answers. Only the explicit «تسجيل الخروج» confirmation performs the
   * deletion. (Session-expiry verdicts never reach this prompt.)
   */
  const [logoutGuardPending, setLogoutGuardPending] = useState<number | null>(null);
  const logout = async () => {
    // Secure-bridge migration: the pending-answer count crosses the dual
    // transport (async in the new APK) — await it before deciding whether
    // the destructive confirmation dialog must open.
    const pending = await countPendingOfflineAnswers();
    if (pending > 0) {
      setLogoutGuardPending(pending);
      return;
    }
    await performLogout();
  };

  const refreshToken = async () => {
    const refresh = readSession()?.refreshToken;
    if (!refresh) return;

    try {
      const { accessToken, refreshToken: newRefresh } = await authApi.refresh(refresh);
      // Rotations write back to whichever store holds the session, preserving
      // the student's «تذكّرني» choice (the flag survives reloads).
      writeRotatedTokens({ accessToken, refreshToken: newRefresh });
    } catch (error: unknown) {
      // Wave A — a transport fault on the refresh call is NOT a session
      // verdict (Render cold start, offline reopen): the single-use refresh
      // token was never consumed, so keep the session and let the next
      // request retry. Only a 401/403 verdict ends the session.
      if (isSessionEndingFailure(error)) {
        notifySessionExpired();
        // A session-ending SERVER verdict is not a student-initiated logout —
        // the offline-answers guard (req. 15) never prompts on this path.
        await performLogout();
      }
    }
  };

  return (
    <AuthContext.Provider value={{
      user,
      isAuthenticated: !!user,
      isLoading,
      login,
      logout,
      refreshToken,
      completeAuthentication,
    }}>
      {children}
      {/*
        Offline follow-up (req. 15): the logout warning. Plain React state — no
        timers, no unmount/background listeners: ONLY the explicit
        «تسجيل الخروج» button confirms; dismissing or cancelling retains the
        offline answers and keeps the student logged in.
      */}
      <CenteredDialog
        open={logoutGuardPending != null}
        onOpenChange={(nextOpen) => { if (!nextOpen) setLogoutGuardPending(null); }}
        title="تسجيل الخروج وحذف الإجابات المحفوظة؟"
        testId="offline-logout-guard"
      >
        {logoutGuardPending != null && (
          <div className="px-5 py-4 space-y-4 text-center">
            <p className="text-sm text-[var(--c-text-muted)] leading-relaxed">
              لديك <strong className="text-[var(--c-danger-500)]" data-testid="offline-logout-guard-count">{logoutGuardPending}</strong>
              {' '}إجابة محفوظة دون اتصال لم تُزامَن بعد. تسجيل الخروج سيحذف المحتوى المحفوظ
              والإجابات نهائياً من هذا الجهاز.
            </p>
            <div className="flex items-center justify-center gap-2 pt-1">
              <button
                type="button"
                onClick={() => setLogoutGuardPending(null)}
                data-testid="offline-logout-guard-cancel"
                className="px-4 py-2 rounded-xl border border-[var(--c-border)] text-sm font-semibold text-[var(--c-text-soft)]"
              >
                إلغاء
              </button>
              <button
                type="button"
                onClick={() => { setLogoutGuardPending(null); void performLogout(); }}
                data-testid="offline-logout-guard-confirm"
                className="px-4 py-2 rounded-xl bg-[var(--c-danger-500)] text-white text-sm font-bold"
              >
                تسجيل الخروج وحذفها
              </button>
            </div>
          </div>
        )}
      </CenteredDialog>
    </AuthContext.Provider>
  );
}
