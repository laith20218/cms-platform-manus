/**
 * Wave 1 (UX 1D) — feature-detected access to the offline QUESTION PACKAGES
 * surface of `window.CmsNative`. Wave 2 (UX 3C) implements the Kotlin side
 * (apps/android bridge + OfflinePackageBridgeService); the names are the
 * cross-wave CONTRACT and must stay exact:
 *
 *   listOfflinePackages(): string               -> JSON array of safe rows
 *   downloadOfflinePackage(requestJson): string -> async start -> status code
 *   offlinePackageStatus(packageId): string     -> absent|queued|downloading|ready|revoked|denied_auth|error:*
 *   removeOfflinePackage(packageId): string     -> removed|confirm_required|absent|deny codes
 *   removeOfflinePackageConfirmed?(packageId): string -> W2 revocation-confirm: the explicit
 *                                                  post-warning deletion (OPTIONAL — pre-W2 shells
 *                                                  never grew it; the wrapper falls back honestly)
 *   openOfflineExam(packageId): string
 *
 * Everything is feature-detected exactly like native-cache.ts: in a plain
 * browser (or on an older shell whose bridge lacks the five core methods) every
 * helper returns null/false and the UI keeps its honest fail-closed state —
 * nothing fakes an empty package list. The optional confirmed remove is
 * detected PER CALL, so a shell with the five core methods but without the W2
 * addition still activates this surface. The native side re-checks the HTTPS
 * origin allowlist per call; deny/absent codes surface as-is.
 */

import { hasNativeShell } from './native-bridge';
import { OFFLINE_NOT_DOWNLOADED_MESSAGES } from './native-cache';
import { SecureCapabilities, callSecureNative, hasSecureNativeBridge } from './native-secure-bridge';

/** Typed shape of the packages surface — mirrors the Kotlin @JavascriptInterface methods. */
interface CmsNativePackageBridge {
  listOfflinePackages(): string;
  downloadOfflinePackage(requestJson: string): string;
  offlinePackageStatus(packageId: string): string;
  removeOfflinePackage(packageId: string): string;
  /**
   * W2 (revocation-confirm) — OPTIONAL: only the post-W2 shell carries it. The
   * wrapper feature-detects it per call and falls back to the plain remove on
   * older bridges (see nativeRemoveOfflinePackageConfirmed).
   */
  removeOfflinePackageConfirmed?(packageId: string): string;
  /**
   * Offline follow-up (Owner decision, req. 17) — OPTIONAL: server-confirmed
   * ADMIN revocation notices. When the Android revocation refresher receives a
   * 200 verdict with revocationSource="admin", it immediately deletes that
   * package AND its pending answers and records a notice here; the web panel
   * renders them as the clear "removed by an administrator's revocation"
   * message. Older shells simply expose no notices.
   */
  listOfflineAdminRevocations?(): string;
  /**
   * Offline completion follow-up — OPTIONAL: side-effect-free status of the
   * REQUEST scope (subjectId / examId). Same vocabulary as downloadOfflinePackage
   * (queued | downloading | downloading:<pct> | ready | revoked | deny codes |
   * error:<code> | absent) but a READ-ONLY view over the native request-state map
   * + encrypted store — polling it NEVER starts or restarts a download (unlike
   * downloadOfflinePackage, whose post-failure rows are observable exactly once
   * before a retry). Older shells never grew it; the wrapper reports
   * 'unsupported' so callers fall back to the established toast behavior.
   */
  offlinePackageRequestStatus?(requestJson: string): string;
  openOfflineExam(packageId: string): string;
}

const NATIVE_BRIDGE_NAME = 'CmsNative';
/** The five CORE methods — their absence deactivates the whole surface. */
const PACKAGE_METHODS: Array<keyof CmsNativePackageBridge> = [
  'listOfflinePackages',
  'downloadOfflinePackage',
  'offlinePackageStatus',
  'removeOfflinePackage',
  'openOfflineExam',
];

/** Mirror of native-cache.ts's defensive id guard — opaque UUID-ish ids, capped length. */
const MAX_PACKAGE_ID_LENGTH = 256;
/** Title strings come from our own API rows; a generous cap keeps hostile payloads out of the UI. */
const MAX_PACKAGE_TITLE_LENGTH = 256;
/** Hard ceiling on the rows the bridge may report (defensive, display only). */
const MAX_PACKAGE_ROWS = 500;

/** One offline package row exactly as the native side reports it (safe metadata only). */
export interface NativeOfflinePackageRow {
  packageId: string;
  subjectIds: string[];
  title?: string;
  status: 'active' | 'unknown' | 'revoked';
  expiresAt: string;
  questionCount?: number;
  pendingAnswerCount?: number;
  downloadedAt?: string;
  /**
   * W3 (incomplete images) — the package-level aggregate of images the server
   * omitted from the package (unfetchable/oversized/blank). Optional: the native
   * row OMITS the field when the aggregate is unknown (legacy record / not yet
   * parsed) — undefined must never be read as 0 ("complete"). Junk-tolerant:
   * garbage values parse to undefined and the panel shows no chip (fail closed
   * to the PRE-W3 row shape, never a fake count).
   */
  omittedImageCount?: number;
}

/** Request payload for downloadOfflinePackage — serialized by the wrapper itself. */
export interface NativeOfflinePackageDownloadInput {
  /** Subject whose question bank should be baked into the package. */
  subjectId?: string;
  /** Optional single-exam scope; some CTAs only know the exam id. */
  examId?: string;
  /** Web session token — the native side needs it to call the package-build API once. */
  accessToken?: string;
  /** Display hint the native list echoes back. */
  title?: string;
}

const PACKAGE_STATUSES: ReadonlyArray<NativeOfflinePackageRow['status']> = ['active', 'unknown', 'revoked'];

function readPackageBridge(): CmsNativePackageBridge | null {
  const candidate = (globalThis as unknown as Record<string, unknown>)[NATIVE_BRIDGE_NAME];
  if (!candidate || typeof candidate !== 'object') return null;
  const bridge = candidate as unknown as Record<string, unknown>;
  if (PACKAGE_METHODS.some((method) => typeof bridge[method] !== 'function')) return null;
  return candidate as unknown as CmsNativePackageBridge;
}

/**
 * True only inside the shell AND when a usable packages surface exists. The
 * NEW APK's secure channel serves the whole allowlisted capability set
 * (native-secure-bridge.ts), so its presence activates this surface directly;
 * OLD production shells activate through the legacy injected interface below;
 * everything else (plain browser, WebView provider without WebMessageListener)
 * degrades to the honest "update the app" state via this check.
 */
export function isNativePackagesSurfaceActive(): boolean {
  if (hasSecureNativeBridge()) return true;
  if (!hasNativeShell()) return false;
  return readPackageBridge() !== null;
}

/** Validates one opaque id: non-blank, trimmed, length-capped. */
function validId(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  const id = value.trim();
  if (!id || id.length > MAX_PACKAGE_ID_LENGTH) return null;
  return id;
}

/** Validates an optional safe-string field (title): trimmed, capped, undefined when junk. */
function validOptionalText(value: unknown, max: number): string | undefined {
  if (typeof value !== 'string') return undefined;
  const text = value.trim();
  if (!text || text.length > max) return undefined;
  return text;
}

/** Validates an optional count field: finite, non-negative, integer-ish. */
function validCount(value: unknown): number | undefined {
  if (typeof value !== 'number' || !Number.isFinite(value) || value < 0) return undefined;
  return Math.floor(value);
}

// ---------------------------------------------------------------------------
// SECURE BRIDGE MIGRATION (2026-12) — the dual transport.
//
// The NEW APK exposes the packages surface ONLY through the async secure
// channel (no injected interface exists at all); OLD production shells keep
// the legacy synchronous methods. Every round-trip helper below routes through
// this ONE dispatcher: secure channel first, legacy sync second, honest null
// outside the shell. The per-call JSON parsing/validation is shared between
// both transports (the raw string contract is identical).
// ---------------------------------------------------------------------------

/** The legacy sync call, pre-checked against the bridge presence. */
type LegacyCall = () => string | null;

/** Dual transport for one capability: secure (async) → legacy (sync) → null. */
async function transport(cap: string, args: Record<string, unknown>, legacy: LegacyCall): Promise<string | null> {
  if (hasSecureNativeBridge()) {
    try {
      const result = await callSecureNative(cap, args);
      return typeof result === 'string' && result.length > 0 ? result : null;
    } catch {
      return null; // timeout / native rejection / malformed reply — fail closed
    }
  }
  if (!readPackageBridge()) return null;
  try {
    const code = legacy();
    return typeof code === 'string' && code.length > 0 ? code : null;
  } catch {
    return null;
  }
}

/** Parses + validates the safe package rows (shared by BOTH transports). */
function parsePackageRows(raw: string): NativeOfflinePackageRow[] | null {
  if (typeof raw !== 'string' || raw.length === 0) return null;
  const parsed: unknown = JSON.parse(raw);
  if (!Array.isArray(parsed)) return null;
  const rows: NativeOfflinePackageRow[] = [];
  for (const entry of parsed) {
    if (rows.length >= MAX_PACKAGE_ROWS) break;
    if (!entry || typeof entry !== 'object') continue;
    const row = entry as Record<string, unknown>;
    const packageId = validId(row.packageId);
    if (!packageId) continue; // malformed row — dropped, fail closed
    if (typeof row.expiresAt !== 'string' || Number.isNaN(new Date(row.expiresAt).getTime())) continue;
    if (!PACKAGE_STATUSES.includes(row.status as NativeOfflinePackageRow['status'])) continue;
    const subjectIds = Array.isArray(row.subjectIds)
      ? row.subjectIds.map(validId).filter((id): id is string => id !== null)
      : [];
    rows.push({
      packageId,
      subjectIds,
      title: validOptionalText(row.title, MAX_PACKAGE_TITLE_LENGTH),
      status: row.status as NativeOfflinePackageRow['status'],
      expiresAt: row.expiresAt,
      questionCount: validCount(row.questionCount),
      pendingAnswerCount: validCount(row.pendingAnswerCount),
      downloadedAt: typeof row.downloadedAt === 'string' ? row.downloadedAt : undefined,
      // W3: bounded optional count — undefined when the native row omits it or
      // sends junk (never coerced to 0; the panel only warns on a real > 0).
      omittedImageCount: validCount(row.omittedImageCount),
    });
  }
  return rows;
}

/**
 * Lists every downloaded offline package (safe metadata rows). Returns null
 * outside the shell, on bridge errors, or on a malformed payload — callers
 * fall back to the honest unavailable/empty states, never a fake list.
 */
export async function nativeListOfflinePackages(): Promise<NativeOfflinePackageRow[] | null> {
  const raw = await transport(SecureCapabilities.PACKAGES_LIST, {}, () => {
    const bridge = readPackageBridge();
    if (!bridge) return null;
    return bridge.listOfflinePackages();
  });
  if (raw === null) return null;
  try {
    return parsePackageRows(raw);
  } catch {
    return null;
  }
}

/** Serializes the download request scope (shared by BOTH transports):
 *  at least one scope id is required — a scopeless request is our own bug,
 *  fail closed instead of bothering the native side. */
function serializePackageRequest(input: NativeOfflinePackageDownloadInput): Record<string, string> | null {
  const subjectId = input.subjectId?.trim();
  const examId = input.examId?.trim();
  if (!subjectId && !examId) return null;
  const request: Record<string, string> = {};
  if (subjectId) request.subjectId = subjectId;
  if (examId) request.examId = examId;
  const accessToken = input.accessToken?.trim();
  if (accessToken) request.accessToken = accessToken;
  const title = input.title?.trim();
  if (title) request.title = title.slice(0, MAX_PACKAGE_TITLE_LENGTH);
  return request;
}

/**
 * Starts an async package download. Serializes the request JSON itself and
 * returns the native status code ("started" | "queued" | "ready" | deny codes…),
 * or null outside the shell / on a call failure / without any scope id.
 */
export async function nativeDownloadOfflinePackage(input: NativeOfflinePackageDownloadInput): Promise<string | null> {
  const request = serializePackageRequest(input);
  if (!request) return null;
  return transport(SecureCapabilities.PACKAGES_DOWNLOAD, { requestJson: JSON.stringify(request) }, () => {
    const bridge = readPackageBridge();
    if (!bridge) return null;
    return bridge.downloadOfflinePackage(JSON.stringify(request));
  });
}

/** Reads offlinePackageStatus(packageId): "absent | queued | downloading | ready | deny codes…". */
export async function nativeOfflinePackageStatus(packageId: string): Promise<string | null> {
  const id = packageId.trim();
  if (!id || id.length > MAX_PACKAGE_ID_LENGTH) return null;
  return transport(SecureCapabilities.PACKAGES_STATUS, { packageId: id }, () => {
    const bridge = readPackageBridge();
    if (!bridge) return null;
    return bridge.offlinePackageStatus(id);
  });
}

/** Result of the read-only request-status surface. 'unsupported' marks shells
 * that predate the method (callers keep the toast-only contract). */
export type NativePackageRequestStatus =
  | 'unsupported'
  | 'absent'
  | 'queued'
  | 'downloading'
  | 'ready'
  | 'revoked'
  | 'denied_native_session'
  | 'denied_auth'
  | 'denied_disabled'
  | string; // error:<code> | downloading:<pct> pass through verbatim

/** True when the shell carries the read-only request-status surface. */
export function isNativePackageRequestStatusActive(): boolean {
  if (hasSecureNativeBridge()) return true; // packages.requestStatus is allowlisted
  if (!isNativePackagesSurfaceActive()) return false;
  const bridge = readPackageBridge();
  return typeof bridge?.offlinePackageRequestStatus === 'function';
}

/** Extracts the integer percent out of a "downloading:<pct>" status (shared
 * shape with the media cache surface); null when the shell reports no percent. */
export function nativePackagePercent(status: string): number | null {
  const match = /^downloading:(\d{1,3})$/.exec(status);
  return match ? Number(match[1]) : null;
}

/**
 * READ-ONLY status of a package request scope: `offlinePackageRequestStatus`.
 * Mirrors downloadOfflinePackage's request shape ({subjectId?, examId?,
 * accessToken?} — at least one scope id) but never starts a download: the native
 * side answers from its request-state map and the encrypted store. Returns
 * 'unsupported' outside the shell / when the shell predates the method, the
 * verbatim status code otherwise (downloading:<pct> included).
 */
export async function nativeOfflinePackageRequestStatus(input: NativeOfflinePackageDownloadInput): Promise<NativePackageRequestStatus> {
  const request = serializePackageRequest(input);
  if (!request) return 'unsupported';
  const requestJson = JSON.stringify(request);
  if (hasSecureNativeBridge()) {
    try {
      const code = await callSecureNative(SecureCapabilities.PACKAGES_REQUEST_STATUS, { requestJson });
      return typeof code === 'string' && code.length > 0 ? code : 'absent';
    } catch {
      return 'unsupported';
    }
  }
  const bridge = readPackageBridge();
  if (!bridge || typeof bridge.offlinePackageRequestStatus !== 'function') return 'unsupported';
  try {
    const code = bridge.offlinePackageRequestStatus(requestJson);
    return typeof code === 'string' && code.length > 0 ? code : 'absent';
  } catch {
    return 'unsupported';
  }
}

/**
 * Deletes one downloaded package; returns the native code or null outside the shell.
 * W2 (revocation-confirm): a record holding unsynced answers answers
 * 'confirm_required' — the code is surfaced to the caller VERBATIM (never
 * swallowed into a generic error) so the UI can present the destructive
 * warning and only then call [nativeRemoveOfflinePackageConfirmed].
 */
export async function nativeRemoveOfflinePackage(packageId: string): Promise<string | null> {
  const id = packageId.trim();
  if (!id || id.length > MAX_PACKAGE_ID_LENGTH) return null;
  return transport(SecureCapabilities.PACKAGES_REMOVE, { packageId: id }, () => {
    const bridge = readPackageBridge();
    if (!bridge) return null;
    return bridge.removeOfflinePackage(id);
  });
}

/**
 * W2 (revocation-confirm) — the EXPLICIT post-warning deletion: the student saw
 * the destructive dialog («حذف الحزمة والإجابات؟») and pressed the destructive
 * button. Calls the confirmed capability when the shell carries it; an older
 * bridge (pre-W2, plain unconditional remove) gets the plain call instead — the
 * student DID just confirm, and on the old semantics that remove is the only
 * deletion path there is. On a NEW bridge without the capability (should not
 * happen) the fallback plain remove answers 'confirm_required' and nothing is
 * deleted.
 */
export async function nativeRemoveOfflinePackageConfirmed(packageId: string): Promise<string | null> {
  const id = packageId.trim();
  if (!id || id.length > MAX_PACKAGE_ID_LENGTH) return null;
  if (hasSecureNativeBridge()) {
    try {
      const code = await callSecureNative(SecureCapabilities.PACKAGES_REMOVE_CONFIRMED, { packageId: id });
      return typeof code === 'string' && code.length > 0 ? code : null;
    } catch {
      return null;
    }
  }
  const bridge = readPackageBridge();
  if (!bridge) return null;
  try {
    const code = typeof bridge.removeOfflinePackageConfirmed === 'function'
      ? bridge.removeOfflinePackageConfirmed(id)
      : bridge.removeOfflinePackage(id);
    return typeof code === 'string' && code.length > 0 ? code : null;
  } catch {
    return null;
  }
}

/** Opens the offline exam player for a downloaded package; native code or null. */
export async function nativeOpenOfflineExam(packageId: string): Promise<string | null> {
  const id = packageId.trim();
  if (!id || id.length > MAX_PACKAGE_ID_LENGTH) return null;
  return transport(SecureCapabilities.PACKAGES_OPEN, { packageId: id }, () => {
    const bridge = readPackageBridge();
    if (!bridge) return null;
    return bridge.openOfflineExam(id);
  });
}

/** Arabic-first denial/error messages for every deny code the bridge can return. */
// ===== Offline follow-up (Owner decision, req. 17) — admin-revocation notices =====

/** One server-confirmed ADMIN revocation notice as the native side reports it. */
export interface NativeAdminRevocationNotice {
  packageId: string;
  title?: string;
  occurredAt?: string;
  removedPendingAnswers: number;
}

/** True when the shell exposes the admin-revocation notices surface. */
export function isNativeAdminRevocationNoticesActive(): boolean {
  if (hasSecureNativeBridge()) return true; // packages.revocations is allowlisted
  if (!hasNativeShell()) return false;
  const candidate = (globalThis as unknown as Record<string, unknown>)['CmsNative'];
  if (!candidate || typeof candidate !== 'object') return false;
  return typeof (candidate as Record<string, unknown>).listOfflineAdminRevocations === 'function';
}

/**
 * Reads the admin-revocation notices: packages (and their pending answers) the
 * shell ALREADY deleted after a server-confirmed ADMIN revocation. The web
 * panel renders these as the clear removal message. Returns null outside the
 * shell / on errors / when the payload is malformed.
 */
export async function nativeAdminRevocationNotices(): Promise<NativeAdminRevocationNotice[] | null> {
  if (!isNativeAdminRevocationNoticesActive()) return null;
  let raw: string | null = null;
  if (hasSecureNativeBridge()) {
    try {
      const result = await callSecureNative(SecureCapabilities.PACKAGES_REVOCATIONS, {});
      raw = typeof result === 'string' && result.length > 0 ? result : null;
    } catch {
      raw = null;
    }
  } else {
    const candidate = (globalThis as unknown as Record<string, unknown>)['CmsNative'] as CmsNativePackageBridge;
    try {
      const result = candidate.listOfflineAdminRevocations!();
      raw = typeof result === 'string' && result.length > 0 ? result : null;
    } catch {
      raw = null;
    }
  }
  if (raw === null) return null;
  try {
    const parsed: unknown = JSON.parse(raw);
    if (!Array.isArray(parsed)) return null;
    const notices: NativeAdminRevocationNotice[] = [];
    for (const entry of parsed) {
      if (notices.length >= MAX_PACKAGE_ROWS) break;
      if (!entry || typeof entry !== 'object') continue;
      const row = entry as Record<string, unknown>;
      const packageId = validId(row.packageId);
      if (!packageId) continue;
      notices.push({
        packageId,
        title: validOptionalText(row.title, MAX_PACKAGE_TITLE_LENGTH),
        occurredAt: typeof row.occurredAt === 'string' ? row.occurredAt : undefined,
        removedPendingAnswers: validCount(row.removedPendingAnswers) ?? 0,
      });
    }
    return notices;
  } catch {
    return null;
  }
}

export function nativePackageDenyMessage(code: string): string | null {
  switch (code) {
    case 'denied_native_session':
      return 'لتخزين الحزم دون اتصال سجّل الدخول أولاً ثم أعد المحاولة.';
    case 'denied_auth':
      return 'لم تعد هذه الحزمة متاحة لحسابك.';
    case 'denied_offline':
      // Owner-approved wording (offline follow-up), package suffix.
      return OFFLINE_NOT_DOWNLOADED_MESSAGES.package;
    case 'denied_stale':
      return 'انتهت صلاحية الحزمة المحفوظة — اتصل بالإنترنت وأعد تحميلها من صفحة المادة.';
    case 'denied_disabled':
      return 'ميزة الحزم دون اتصال غير مفعّلة في هذا الإصدار من التطبيق.';
    case 'confirm_required':
      // W2 revocation-confirm: the plain remove refused — the record holds
      // unsynced answers and needs the destructive confirmation first.
      return 'هذه الحزمة تحتوي إجابات بانتظار المزامنة — أكّد حذفها مع الإجابات من نافذة التأكيد.';
    case 'revoked':
      // W2 revocation-confirm: offlinePackageStatus for a server-confirmed
      // revoked record — the row's «ملغاة» chip carries the same verdict.
      return 'هذه الحزمة ملغاة ولا يمكن استخدامها دون اتصال.';
    case 'error:exam_ui_pending':
      return 'بدء الامتحان دون اتصال يتوفر في تحديثٍ قادم للتطبيق.';
    case 'quota':
    case 'error:quota':
      return 'مساحة التخزين دون اتصال ممتلئة (10 غيغابايت مشتركة) — احذف بعض المحتوى من «وضع بدون إنترنت» ثم أعد المحاولة.';
    case 'invalid_args':
      return null; // our own request shape is at fault — silent fallback, no user-facing noise
    default:
      if (code.startsWith('error')) return 'حدث خطأ أثناء تجهيز الحزمة دون اتصال.';
      return null;
  }
}

/**
 * Toast copy for a downloadOfflinePackage start result (W1 CTA contract —
 * no polling: the student follows progress via the offline panel refresh).
 */
export function nativePackageDownloadToast(code: string | null): { kind: 'info' | 'error'; message: string } {
  if (code === null) return { kind: 'error', message: 'تعذّر بدء تحميل الحزمة دون اتصال — أعد المحاولة.' };
  if (code === 'started' || code === 'queued' || code.startsWith('downloading')) {
    return { kind: 'info', message: 'بدأ تحميل حزمة الأسئلة… تابع التقدم من لوحة «وضع بدون إنترنت».' };
  }
  if (code === 'ready') return { kind: 'info', message: 'الحزمة محفوظة مسبقاً.' };
  const deny = nativePackageDenyMessage(code);
  return { kind: 'error', message: deny ?? 'تعذّر بدء تحميل الحزمة دون اتصال — أعد المحاولة.' };
}
