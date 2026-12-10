/**
 * Wave 1 (UX 1D) — feature-detected access to the HOSTED COURSE EPISODE
 * offline surface of `window.CmsNative`. The Kotlin methods do NOT exist yet
 * (Wave 5 adds them in apps/android); the names are the cross-wave CONTRACT
 * and must stay exact:
 *
 *   listOfflineCourseEpisodes(): string            -> JSON array of safe rows
 *   ensureCourseEpisodeLocal(episodeJson): string  -> async start -> status code
 *   courseEpisodeStatus(episodeId): string
 *   removeOfflineCourseEpisode(episodeId): string
 *   openOfflineCourseEpisode(episodeId): string
 *
 * Same honesty contract as native-cache.ts / native-packages.ts: in a plain
 * browser (or an older shell without the five methods) every helper returns
 * null/false and the UI explains itself instead of faking an empty list.
 */

import { hasNativeShell } from './native-bridge';
import { OFFLINE_NOT_DOWNLOADED_MESSAGES } from './native-cache';
import { SecureCapabilities, callSecureNative, hasSecureNativeBridge } from './native-secure-bridge';

/** Typed shape of the course-episode surface — mirrors the future Kotlin @JavascriptInterface methods. */
interface CmsNativeCourseBridge {
  listOfflineCourseEpisodes(): string;
  ensureCourseEpisodeLocal(episodeJson: string): string;
  courseEpisodeStatus(episodeId: string): string;
  removeOfflineCourseEpisode(episodeId: string): string;
  openOfflineCourseEpisode(episodeId: string): string;
}

const NATIVE_BRIDGE_NAME = 'CmsNative';
const COURSE_METHODS: Array<keyof CmsNativeCourseBridge> = [
  'listOfflineCourseEpisodes',
  'ensureCourseEpisodeLocal',
  'courseEpisodeStatus',
  'removeOfflineCourseEpisode',
  'openOfflineCourseEpisode',
];

/** Mirror of native-cache.ts's defensive id guard. */
const MAX_EPISODE_ID_LENGTH = 256;
/** Title strings come from our own API rows; a generous cap keeps hostile payloads out of the UI. */
const MAX_EPISODE_TITLE_LENGTH = 256;
/** Hard ceiling on the rows the bridge may report (defensive, display only). */
const MAX_EPISODE_ROWS = 500;

/** One downloaded course-episode row exactly as the native side reports it (safe metadata only). */
export interface NativeOfflineCourseEpisodeRow {
  episodeId: string;
  courseId?: string;
  title?: string;
  type?: 'video' | 'audio';
  bytes?: number;
  status?: string;
  downloadedAt?: string;
  lastAccessAt?: string;
}

/** Request payload for ensureCourseEpisodeLocal — serialized by the wrapper itself. */
export interface NativeCourseEpisodeDownloadInput {
  episodeId: string;
  courseId?: string;
  /** Subject scope of the course (CourseDetail.subjectId) — required by the
   *  native entitlement issuance for course episodes; when absent the native
   *  side answers the honest `error:subject_required` code. */
  subjectId?: string;
  title?: string;
  assetType?: string;
}

const EPISODE_TYPES: ReadonlyArray<NativeOfflineCourseEpisodeRow['type']> = ['video', 'audio'];

/**
 * Arabic honesty (Owner decision 5, tailored for the courses tab): YouTube
 * episodes never enter the offline cache — the web embed stays the only
 * viewer and needs connectivity.
 */
export const YOUTUBE_EPISODE_OFFLINE_NOTE =
  'حلقات يوتيوب تُشاهَد من الويب فقط عند توفر الاتصال — لا تُحمَّل للعرض دون اتصال.';

function readCourseBridge(): CmsNativeCourseBridge | null {
  const candidate = (globalThis as unknown as Record<string, unknown>)[NATIVE_BRIDGE_NAME];
  if (!candidate || typeof candidate !== 'object') return null;
  const bridge = candidate as unknown as Record<string, unknown>;
  if (COURSE_METHODS.some((method) => typeof bridge[method] !== 'function')) return null;
  return candidate as unknown as CmsNativeCourseBridge;
}

/** True only inside the shell AND when a usable course-episode surface
 *  exists — the NEW APK's secure channel (courses.* allowlisted) or the OLD
 *  production shells' legacy injected interface. */
export function isNativeCoursesSurfaceActive(): boolean {
  if (hasSecureNativeBridge()) return true;
  if (!hasNativeShell()) return false;
  return readCourseBridge() !== null;
}

// ---------------------------------------------------------------------------
// SECURE BRIDGE MIGRATION (2026-12) — the dual transport (same routing as
// native-packages.ts / native-cache.ts): secure channel first, legacy sync
// surface second for OLD production shells, honest null outside the shell.
// ---------------------------------------------------------------------------

/** Dual transport for one courses capability round-trip. */
async function courseTransport(
  cap: string,
  args: Record<string, unknown>,
  legacy: () => string | null
): Promise<string | null> {
  if (hasSecureNativeBridge()) {
    try {
      const result = await callSecureNative(cap, args);
      return typeof result === 'string' && result.length > 0 ? result : null;
    } catch {
      return null; // timeout / native rejection — fail closed
    }
  }
  const bridge = readCourseBridge();
  if (!bridge) return null;
  try {
    const code = legacy();
    return typeof code === 'string' && code.length > 0 ? code : null;
  } catch {
    return null;
  }
}

/** Validates one opaque id: non-blank, trimmed, length-capped. */
function validId(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  const id = value.trim();
  if (!id || id.length > MAX_EPISODE_ID_LENGTH) return null;
  return id;
}

/** Validates an optional safe-string field: trimmed, capped, undefined when junk. */
function validOptionalText(value: unknown, max: number): string | undefined {
  if (typeof value !== 'string') return undefined;
  const text = value.trim();
  if (!text || text.length > max) return undefined;
  return text;
}

/** Parses + validates the episode rows (shared by BOTH transports). */
function parseEpisodeRows(raw: string): NativeOfflineCourseEpisodeRow[] | null {
  if (typeof raw !== 'string' || raw.length === 0) return null;
  const parsed: unknown = JSON.parse(raw);
  if (!Array.isArray(parsed)) return null;
  const rows: NativeOfflineCourseEpisodeRow[] = [];
  for (const entry of parsed) {
    if (rows.length >= MAX_EPISODE_ROWS) break;
    if (!entry || typeof entry !== 'object') continue;
    const row = entry as Record<string, unknown>;
    const episodeId = validId(row.episodeId);
    if (!episodeId) continue; // malformed row — dropped, fail closed
    rows.push({
      episodeId,
      courseId: validId(row.courseId) ?? undefined,
      title: validOptionalText(row.title, MAX_EPISODE_TITLE_LENGTH),
      type: EPISODE_TYPES.includes(row.type as NativeOfflineCourseEpisodeRow['type'])
        ? (row.type as NativeOfflineCourseEpisodeRow['type'])
        : undefined,
      bytes: typeof row.bytes === 'number' && Number.isFinite(row.bytes) && row.bytes > 0 ? row.bytes : undefined,
      status: validOptionalText(row.status, 64),
      downloadedAt: typeof row.downloadedAt === 'string' ? row.downloadedAt : undefined,
      lastAccessAt: typeof row.lastAccessAt === 'string' ? row.lastAccessAt : undefined,
    });
  }
  return rows;
}

/**
 * Lists every downloaded course episode (safe metadata rows). Returns null
 * outside the shell, on bridge errors, or on a malformed payload — callers
 * fall back to the honest unavailable/empty states.
 */
export async function nativeListOfflineCourseEpisodes(): Promise<NativeOfflineCourseEpisodeRow[] | null> {
  if (hasSecureNativeBridge()) {
    try {
      const result = await callSecureNative(SecureCapabilities.COURSES_LIST, {});
      if (typeof result !== 'string' || result.length === 0) return null;
      return parseEpisodeRows(result);
    } catch {
      return null;
    }
  }
  const bridge = readCourseBridge();
  if (!bridge) return null;
  try {
    return parseEpisodeRows(bridge.listOfflineCourseEpisodes());
  } catch {
    return null;
  }
}

/** Serializes the episode download request (shared by BOTH transports). */
function serializeEpisodeRequest(input: NativeCourseEpisodeDownloadInput): Record<string, string> | null {
  const episodeId = input.episodeId?.trim();
  if (!episodeId || episodeId.length > MAX_EPISODE_ID_LENGTH) return null;
  const request: Record<string, string> = { episodeId };
  const courseId = input.courseId?.trim();
  if (courseId) request.courseId = courseId;
  const subjectId = input.subjectId?.trim();
  if (subjectId) request.subjectId = subjectId;
  const title = input.title?.trim();
  if (title) request.title = title.slice(0, MAX_EPISODE_TITLE_LENGTH);
  const assetType = input.assetType?.trim();
  if (assetType) request.assetType = assetType;
  return request;
}

/**
 * Starts an async hosted-episode download. Serializes the episode JSON itself
 * ({episodeId, courseId?, subjectId?, title?, assetType?}) and returns the
 * native status code, or null outside the shell / on a call failure / on an
 * invalid episode id.
 */
export async function nativeEnsureCourseEpisodeLocal(input: NativeCourseEpisodeDownloadInput): Promise<string | null> {
  const request = serializeEpisodeRequest(input);
  if (!request) return null;
  const episodeJson = JSON.stringify(request);
  return courseTransport(SecureCapabilities.COURSES_ENSURE, { episodeJson }, () => {
    const bridge = readCourseBridge();
    if (!bridge) return null;
    return bridge.ensureCourseEpisodeLocal(episodeJson);
  });
}

/** Reads courseEpisodeStatus(episodeId); null outside the shell / on failure. */
export async function nativeCourseEpisodeStatus(episodeId: string): Promise<string | null> {
  const id = episodeId.trim();
  if (!id || id.length > MAX_EPISODE_ID_LENGTH) return null;
  return courseTransport(SecureCapabilities.COURSES_STATUS, { episodeId: id }, () => {
    const bridge = readCourseBridge();
    if (!bridge) return null;
    return bridge.courseEpisodeStatus(id);
  });
}

/** Deletes one downloaded episode; returns the native code or null outside the shell. */
export async function nativeRemoveOfflineCourseEpisode(episodeId: string): Promise<string | null> {
  const id = episodeId.trim();
  if (!id || id.length > MAX_EPISODE_ID_LENGTH) return null;
  return courseTransport(SecureCapabilities.COURSES_REMOVE, { episodeId: id }, () => {
    const bridge = readCourseBridge();
    if (!bridge) return null;
    return bridge.removeOfflineCourseEpisode(id);
  });
}

/** Opens one downloaded episode in the native player; native code or null. */
export async function nativeOpenOfflineCourseEpisode(episodeId: string): Promise<string | null> {
  const id = episodeId.trim();
  if (!id || id.length > MAX_EPISODE_ID_LENGTH) return null;
  return courseTransport(SecureCapabilities.COURSES_OPEN, { episodeId: id }, () => {
    const bridge = readCourseBridge();
    if (!bridge) return null;
    return bridge.openOfflineCourseEpisode(id);
  });
}

/** Arabic denial/error messages — same code map as packages, texts tailored to course episodes. */
export function nativeCourseDenyMessage(code: string): string | null {
  switch (code) {
    case 'denied_native_session':
      return 'لتخزين حلقات الكورس دون اتصال سجّل الدخول أولاً ثم أعد المحاولة.';
    case 'denied_auth':
      return 'لم تعد هذه الحلقة متاحة لحسابك.';
    case 'denied_offline':
      // Owner-approved wording (offline follow-up), episode suffix.
      return OFFLINE_NOT_DOWNLOADED_MESSAGES.episode;
    case 'denied_stale':
      return 'انتهت صلاحية النسخة المحفوظة من هذه الحلقة — اتصل بالإنترنت وأعد تحميلها من صفحة الكورس.';
    case 'denied_disabled':
      return 'تحميل حلقات الكورس دون اتصال غير مفعّل في هذا الإصدار من التطبيق.';
    case 'quota':
    case 'error:quota':
      return 'مساحة التخزين دون اتصال ممتلئة (10 غيغابايت مشتركة) — احذف بعض المحتوى من «وضع بدون إنترنت» ثم أعد المحاولة.';
    case 'invalid_args':
      return null; // our own request shape is at fault — silent fallback, no user-facing noise
    case 'error:playback_pending':
      // Wave 5b-i interim: chunked offline PLAYBACK lands in Wave 5b-ii — the
      // download itself is real, the player is not shipped yet (honest, dated).
      return 'تشغيل حلقات الكورس دون اتصال يتوفر في تحديثٍ قادم للتطبيق.';
    default:
      if (code.startsWith('error')) return 'حدث خطأ أثناء تجهيز الحلقة دون اتصال.';
      return null;
  }
}

/** Toast copy for an ensureCourseEpisodeLocal start result (W1 CTA contract — no polling). */
export function nativeCourseDownloadToast(code: string | null): { kind: 'info' | 'error'; message: string } {
  if (code === null) return { kind: 'error', message: 'تعذّر بدء تحميل الحلقة دون اتصال — أعد المحاولة.' };
  if (code === 'started' || code === 'queued' || code.startsWith('downloading')) {
    return { kind: 'info', message: 'بدأ تحميل الحلقة… تابع التقدم من لوحة «وضع بدون إنترنت».' };
  }
  if (code === 'ready') return { kind: 'info', message: 'الحلقة محفوظة مسبقاً.' };
  const deny = nativeCourseDenyMessage(code);
  return { kind: 'error', message: deny ?? 'تعذّر بدء تحميل الحلقة دون اتصال — أعد المحاولة.' };
}
