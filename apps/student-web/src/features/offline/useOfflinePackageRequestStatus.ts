import { useCallback, useEffect, useRef, useState } from 'react';
import { readSession } from '@/services/session-store';
import {
  isNativePackageRequestStatusActive,
  nativeListOfflinePackages,
  nativeOfflinePackageRequestStatus,
  nativePackagePercent,
  type NativeOfflinePackageRow,
} from '@/utils/native-packages';

/**
 * Offline completion follow-up (Owner decision 3) — the honest, live state of ONE
 * subject's question package for inline CTAs (subject page + offline panel).
 *
 * Sources (both read-only):
 *  - offlinePackageRequestStatus({subjectId}) — the native request-state map +
 *    encrypted store fast path: queued | downloading(:<pct>) | ready | revoked |
 *    denied_* | error:<code> | absent. Polling it never starts a download.
 *  - listOfflinePackages() — the saved rows: expiry, question count, pending
 *    answers and the omitted-image aggregate drive the saved / expired /
 *    incomplete states.
 *
 * 'unsupported' marks shells that predate the read-only surface — callers keep
 * the established toast-only CTA behavior for them. Outside the shell the hook
 * is inert ('browser').
 */
export type OfflineSubjectPackageState =
  | { kind: 'browser' }
  | { kind: 'unsupported' }
  | { kind: 'absent' }
  | { kind: 'downloading'; percent: number | null }
  | { kind: 'saved'; row: NativeOfflinePackageRow; incomplete: boolean }
  | { kind: 'expired'; row: NativeOfflinePackageRow }
  | { kind: 'revoked'; row: NativeOfflinePackageRow }
  | { kind: 'error'; code: string };

/** Poll cadence while a download is in flight (matches the panel's live feel). */
const POLL_INTERVAL_MS = 1500;

export function useOfflineSubjectPackageStatus(subjectId: string | undefined) {
  const [state, setState] = useState<OfflineSubjectPackageState>({ kind: 'browser' });
  const aliveRef = useRef(true);
  const timerRef = useRef<number | null>(null);

  const refresh = useCallback(async (): Promise<OfflineSubjectPackageState> => {
    if (!subjectId) return { kind: 'browser' };
    // Dual transport: legacy shells resolve instantly; the new APK's secure
    // channel answers asynchronously (bounded by the bridge client's timeout).
    const [rows, status] = await Promise.all([
      nativeListOfflinePackages(),
      nativeOfflinePackageRequestStatus({
        subjectId,
        practice: true,
        accessToken: readSession()?.accessToken,
      }),
    ]);
    if (status === 'unsupported') return { kind: 'unsupported' };
    const row = rows?.find((item) => item.subjectIds.includes(subjectId));
    // An in-flight download wins the display: the store may still hold the OLD
    // (possibly expired) package while the replacement downloads — showing
    // "saved" here would be a lie about the active replacement.
    if (status === 'queued' || status === 'downloading' || status.startsWith('downloading:')) {
      return { kind: 'downloading', percent: nativePackagePercent(status) };
    }
    if (status.startsWith('error:')) return { kind: 'error', code: status.slice('error:'.length) };
    if (status === 'revoked' || row?.status === 'revoked') {
      return row ? { kind: 'revoked', row } : { kind: 'absent' };
    }
    if (status === 'ready') {
      const savedRow = row && row.status === 'active' && Date.parse(row.expiresAt) > Date.now() ? row : null;
      if (savedRow) {
        return { kind: 'saved', row: savedRow, incomplete: (savedRow.omittedImageCount ?? 0) > 0 };
      }
    }
    // Stored but no longer usable: honest outdated/expired state, never a fake
    // "saved" badge (the row's expiry is the source of truth).
    if (row && row.status === 'active' && Date.parse(row.expiresAt) <= Date.now()) return { kind: 'expired', row };
    if (status === 'denied_native_session' || status === 'denied_auth' || status === 'denied_disabled') {
      // Nothing usable stored and the native side cannot answer for a session —
      // the CTA still offers the download action; the deny toast guides.
      return { kind: 'absent' };
    }
    return { kind: 'absent' };
  }, [subjectId]);

  useEffect(() => {
    aliveRef.current = true;
    const tick = () => {
      void refresh().then((next) => {
        if (!aliveRef.current) return;
        setState(next);
        if (next.kind === 'downloading') {
          timerRef.current = window.setTimeout(tick, POLL_INTERVAL_MS);
        }
      });
    };
    tick();
    return () => {
      aliveRef.current = false;
      if (timerRef.current !== null) {
        window.clearTimeout(timerRef.current);
        timerRef.current = null;
      }
    };
  }, [refresh]);

  /** Forces an immediate refresh (after a start/open/retry action). */
  const poke = useCallback(() => {
    void refresh().then((next) => {
      setState(next);
      if (next.kind === 'downloading' && timerRef.current === null) {
        const tick = () => {
          void refresh().then((again) => {
            setState(again);
            timerRef.current = again.kind === 'downloading' ? window.setTimeout(tick, POLL_INTERVAL_MS) : null;
          });
        };
        timerRef.current = window.setTimeout(tick, POLL_INTERVAL_MS);
      }
    });
  }, [refresh]);

  return { state, poke, supported: isNativePackageRequestStatusActive() };
}
