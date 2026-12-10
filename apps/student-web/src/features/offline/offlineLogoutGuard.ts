import {
  isNativePackagesSurfaceActive,
  nativeListOfflinePackages,
} from '@/utils/native-packages';

/**
 * Offline follow-up (Owner decision, req. 15) — logout safety: before an
 * EXPLICIT logout / account switch wipes the native offline stores (Phase P),
 * the student is warned when unsynchronized offline answers exist and must
 * CONFIRM; pending answers are deleted only on confirmation. Cancelling or
 * dismissing the warning retains the content and answers and does not log out.
 *
 * This helper is called ONLY from the explicit logout path — never from session
 * expiry, 401 verdicts, or network loss (those keep offline content and answers
 * per the same owner decision).
 */

/** Total unsynchronized offline answers across all stored packages; 0 outside
 *  the shell. Asynchronous under the new APK's secure channel — the logout
 *  flow awaits it before deciding whether the confirmation dialog opens. */
export async function countPendingOfflineAnswers(): Promise<number> {
  if (!isNativePackagesSurfaceActive()) return 0;
  const rows = await nativeListOfflinePackages();
  if (!rows) return 0;
  return rows.reduce((sum, row) => sum + (row.pendingAnswerCount ?? 0), 0);
}
