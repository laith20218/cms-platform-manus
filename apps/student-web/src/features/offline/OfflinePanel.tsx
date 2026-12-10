import { useCallback, useEffect, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from 'react';
import { createPortal } from 'react-dom';
import { toast } from 'sonner';
import {
  AlertTriangle, CloudOff, FileQuestion, FileText, Film, GraduationCap, Image as ImageIcon, ImageOff,
  Loader2, MonitorPlay, Music, PackageOpen, RefreshCw, Trash2, Wifi, WifiOff, X,
} from 'lucide-react';
import {
  isNativeCatalogActive,
  nativeListCached,
  nativeOpenLocal,
  nativeRemoveCached,
  nativeStorageSummary,
  NATIVE_MEDIA_CACHE_MAX_BYTES,
  UNCACHEABLE_OFFLINE_NOTE,
  type NativeCachedItem,
  type NativeStorageSummary,
} from '@/utils/native-cache';
import {
  isNativePackagesSurfaceActive,
  nativeAdminRevocationNotices,
  nativeListOfflinePackages,
  nativeOpenOfflineExam,
  nativePackageDenyMessage,
  nativeDownloadOfflinePackage,
  nativeRemoveOfflinePackage,
  nativeRemoveOfflinePackageConfirmed,
  type NativeAdminRevocationNotice,
  type NativeOfflinePackageRow,
} from '@/utils/native-packages';
import { CenteredDialog } from '@/components/ui/Overlays';
import {
  isNativeCoursesSurfaceActive,
  nativeCourseDenyMessage,
  nativeListOfflineCourseEpisodes,
  nativeOpenOfflineCourseEpisode,
  nativeRemoveOfflineCourseEpisode,
  YOUTUBE_EPISODE_OFFLINE_NOTE,
  type NativeOfflineCourseEpisodeRow,
} from '@/utils/native-courses';
import { hasNativeShell } from '@/utils/native-bridge';
import { useOfflineStatus } from './useOfflineStatus';
import { formatDate } from '@/utils';
import { useMySubjects, hasScope, type MySubjectEntry } from '@/features/my-studies/hooks/useMySubjects';
import { readSession } from '@/services/session-store';

/**
 * Wave 1 (UX 1D) — «وضع بدون إنترنت» becomes a THREE-TAB offline hub:
 * «الملفات» (encrypted library media — the original Night Task 3 list),
 * «حزم الأسئلة» (offline question packages, Wave 2 contract) and
 * «الكورسات» (hosted course episodes, Wave 5 contract).
 *
 * Honesty contract (student-web 18.x rules):
 *  - Each new surface is feature-detected exactly like native-cache.ts: an
 *    older shell (bridge methods absent) gets an honest "update the app"
 *    state; a plain browser gets its own honest line — nothing fakes an
 *    empty list.
 *  - The media tab keeps EXACTLY the Night Task 3 behavior (rows, open /
 *    remove, honest browser + empty states) and stays the DEFAULT tab so
 *    the existing suite passes unchanged.
 *  - While `navigator.onLine === false`: a connectivity banner heads the
 *    panel and the refresh action stays available (onLine is only a hint).
 */

const TYPE_LABELS: Record<string, string> = {
  pdf: 'PDF',
  txt: 'نص',
  html: 'HTML',
  image: 'صورة',
  video: 'فيديو',
  audio: 'صوت',
};

const TYPE_ICONS: Record<string, typeof FileText> = {
  pdf: FileText,
  txt: FileText,
  html: FileText,
  image: ImageIcon,
  video: Film,
  audio: Music,
};

/** Package row status badges (safe metadata only). */
const PACKAGE_STATUS_LABELS: Record<NativeOfflinePackageRow['status'], string> = {
  active: 'صالحة',
  revoked: 'ملغاة',
  unknown: 'غير مؤكدة',
};

const PACKAGE_STATUS_CLASSES: Record<NativeOfflinePackageRow['status'], string> = {
  active: 'bg-[var(--c-success-50)] text-[var(--cms-success-700)]',
  revoked: 'bg-[var(--c-danger-50)] text-[var(--c-danger-700)]',
  unknown: 'bg-[var(--c-bg-hover)] text-[var(--c-text-muted)]',
};

/**
 * W3 (incomplete images, Owner decision 3C) — the honest incompleteness chip a
 * package row carries when the server OMITTED images from its payload. WARNING
 * severity, never danger: the package stays openable (the rest of the content
 * downloaded), but the row must never read as content-complete. Mirrors the
 * exam player's ImageOff banner styling so the two surfaces speak one language.
 */
const PACKAGE_OMITTED_IMAGES_CHIP_CLASS =
  'bg-[var(--c-warning-50)] text-[var(--cms-warning-700)] border border-[var(--c-warning-200)]';

type OfflineTab = 'media' | 'packages' | 'courses';

const TABS: Array<{ id: OfflineTab; label: string; testId: string; icon: typeof FileText }> = [
  { id: 'media', label: 'الملفات', testId: 'offline-panel-tab-media', icon: FileText },
  { id: 'packages', label: 'حزم الأسئلة', testId: 'offline-panel-tab-packages', icon: FileQuestion },
  { id: 'courses', label: 'الكورسات', testId: 'offline-panel-tab-courses', icon: GraduationCap },
];

function formatBytes(bytes?: number): string | null {
  if (typeof bytes !== 'number' || !Number.isFinite(bytes) || bytes < 0) return null;
  if (bytes < 1024) return `${bytes} بايت`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(0)} ك.ب`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} م.ب`;
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} ج.ب`;
}

/** Sums the safe byte counts the bridge reports — display only, never a promise. */
function totalCachedBytes(items: NativeCachedItem[]): number {
  return items.reduce(
    (sum, item) => sum + (typeof item.bytes === 'number' && Number.isFinite(item.bytes) && item.bytes > 0 ? item.bytes : 0),
    0,
  );
}

export function OfflinePanel({ open, onClose, onNavigateTo }: { open: boolean; onClose: () => void; onNavigateTo?: (path: string) => void }) {
  const offline = useOfflineStatus();
  const [tab, setTab] = useState<OfflineTab>('media');
  const [items, setItems] = useState<NativeCachedItem[] | null>(null);
  const [packages, setPackages] = useState<NativeOfflinePackageRow[] | null>(null);
  const [courses, setCourses] = useState<NativeOfflineCourseEpisodeRow[] | null>(null);
  const [loading, setLoading] = useState(false);
  // W2 (revocation-confirm, Owner decision B): the row awaiting the student's
  // EXPLICIT destructive confirmation. Null = no dialog. This is plain React
  // state BY DESIGN: there is no auto-timeout, no auto-confirm on unmount,
  // backgrounding, or app closure — dismissal (Escape / backdrop / cancel)
  // simply clears the candidate and deletes NOTHING. Only the explicit
  // «حذف نهائي» press ever calls the confirmed bridge removal.
  const [removalCandidate, setRemovalCandidate] = useState<NativeOfflinePackageRow | null>(null);
  // Offline follow-up (req. 17): server-confirmed ADMIN revocation notices — the
  // shell already deleted those packages (+ their pending answers); the banner
  // tells the student exactly why, in the owner's wording.
  const [adminRevocations, setAdminRevocations] = useState<NativeAdminRevocationNotice[] | null>(null);
  const catalogActive = isNativeCatalogActive();
  const packagesActive = isNativePackagesSurfaceActive();
  const coursesActive = isNativeCoursesSurfaceActive();
  const anySurfaceActive = catalogActive || packagesActive || coursesActive;
  const shellPresent = hasNativeShell();
  const tabRefs = useRef<Array<HTMLButtonElement | null>>([]);

  // One refresh sweep covers every active surface (the panel refresh button
  // is the manual progress check — no polling loops in W1). The transports
  // are dual-mode: legacy shells answer synchronously, the new APK's secure
  // channel crosses asynchronously — the sweep awaits all four together.
  const refresh = useCallback(() => {
    if (!anySurfaceActive) {
      setItems(null);
      setPackages(null);
      setCourses(null);
      setAdminRevocations(null);
      return;
    }
    setLoading(true);
    void (async () => {
      const [items, packages, courses, revocations] = await Promise.all([
        catalogActive ? nativeListCached() : Promise.resolve(null),
        packagesActive ? nativeListOfflinePackages() : Promise.resolve(null),
        coursesActive ? nativeListOfflineCourseEpisodes() : Promise.resolve(null),
        // Offline follow-up (req. 17): admin-revocation notices ride the same
        // refresh — the shell reports what it already deleted (package + answers).
        packagesActive ? nativeAdminRevocationNotices() : Promise.resolve(null),
      ]);
      setItems(items);
      setPackages(packages);
      setCourses(courses);
      setAdminRevocations(revocations);
      setLoading(false);
    })();
  }, [anySurfaceActive, catalogActive, packagesActive, coursesActive]);

  useEffect(() => {
    if (open) refresh();
  }, [open, refresh]);

  useEffect(() => {
    if (!open) return;
    const onKey = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return;
      // W2 (revocation-confirm): Escape while the destructive confirm is open
      // dismisses ONLY the dialog (a dismissal is never a confirmation — the
      // panel itself stays put). Radix's own Escape handling clears the dialog
      // too; both paths are non-destructive by construction.
      if (removalCandidate != null) {
        setRemovalCandidate(null);
        return;
      }
      onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [open, onClose, removalCandidate]);

  if (!open) return null;

  const handleRemoveMedia = (contentId: string) => {
    void nativeRemoveCached(contentId).then(() => refresh());
  };

  // W2 (revocation-confirm, Owner decision B): removing a package whose record
  // holds UNSYNCED answers is destructive — the answers die with the record.
  // The trash button opens the explicit warning dialog first; only the plain
  // (answer-free) removal stays direct, so we never show a misleading
  // destructive warning when there is nothing unsynced to lose.
  const handleRemovePackage = (row: NativeOfflinePackageRow) => {
    if (row.pendingAnswerCount != null && row.pendingAnswerCount > 0) {
      setRemovalCandidate(row);
      return;
    }
    void nativeRemoveOfflinePackage(row.packageId).then((code) => {
      // Honest failure surfacing (e.g. confirm_required on a stale row whose
      // answers appeared after the last refresh): the refresh re-reads the
      // truthful state, the retry then opens the dialog.
      if (code && code !== 'removed') {
        const message = nativePackageDenyMessage(code);
        if (message) toast.error(message);
      }
      refresh();
    });
  };

  // The destructive confirm: ONLY this path deletes a record with unsynced
  // answers. A non-'removed' answer is surfaced honestly — never a success
  // claim — and the refresh re-reads the list either way.
  const handleConfirmRemovePackage = () => {
    const row = removalCandidate;
    if (!row) return;
    setRemovalCandidate(null);
    void nativeRemoveOfflinePackageConfirmed(row.packageId).then((code) => {
      // A non-'removed' answer is surfaced honestly — never a success claim —
      // and the refresh re-reads the list either way.
      if (code !== 'removed') {
        const message = code ? nativePackageDenyMessage(code) : null;
        toast.error(message ?? 'تعذّر حذف الحزمة — أعد المحاولة.');
      }
      refresh();
    });
  };

  const handleRemoveCourseEpisode = (episodeId: string) => {
    void nativeRemoveOfflineCourseEpisode(episodeId).then(() => refresh());
  };

  // W5b-ii: 'opening' means the native player launched (its own Arabic denial
  // screens cover what happens inside). Anything else the bridge answered is
  // surfaced honestly instead of dying as a silent click.
  const handleOpenCourseEpisode = (episodeId: string) => {
    void nativeOpenOfflineCourseEpisode(episodeId).then((code) => {
      if (code && code !== 'opening') {
        const message = nativeCourseDenyMessage(code);
        if (message) toast.error(message);
      }
    });
  };

  // W2 (review finding H4): the packages surface mirrors the course-episode
  // pattern — 'opening' means the native player launched (its own denial screens
  // cover the rest); anything else the bridge answered (a server-confirmed
  // revoked record answers 'revoked' and never launches) is surfaced honestly
  // instead of dying as a silent click.
  const handleOpenPackage = (packageId: string) => {
    void nativeOpenOfflineExam(packageId).then((code) => {
      if (code && code !== 'opening') {
        const message = nativePackageDenyMessage(code);
        if (message) toast.error(message);
      }
    });
  };

  // Arrow keys move between the three tabs (click + aria-selected carry the
  // primary contract; this keeps the tablist fully keyboard-operable).
  const handleTabKeyDown = (event: ReactKeyboardEvent<HTMLDivElement>) => {
    if (event.key !== 'ArrowRight' && event.key !== 'ArrowLeft') return;
    event.preventDefault();
    const delta = event.key === 'ArrowRight' ? 1 : -1;
    const currentIndex = TABS.findIndex((entry) => entry.id === tab);
    const nextIndex = (currentIndex + delta + TABS.length) % TABS.length;
    setTab(TABS[nextIndex].id);
    tabRefs.current[nextIndex]?.focus();
  };

  return createPortal((
    <div dir="rtl" className="fixed inset-0 z-[var(--z-modal)] min-h-[100dvh] overflow-hidden bg-[var(--cms-bg)]" role="dialog" aria-modal="true" aria-label="إدارة المحتوى دون اتصال" data-testid="offline-panel-root">
      <section
        data-testid="offline-panel"
        className="absolute inset-0 h-full w-full flex flex-col bg-[var(--cms-surface)]"
        style={{ backgroundColor: 'var(--cms-surface)', isolation: 'isolate', backdropFilter: 'none', WebkitBackdropFilter: 'none' }}
      >
        {/* Header */}
        <header className="flex items-center gap-3 px-5 py-4 border-b border-[var(--c-border)]">
          <div className="w-10 h-10 rounded-xl flex items-center justify-center shrink-0" style={{ background: 'var(--grad-primary)' }}>
            <CloudOff className="w-5 h-5 text-white" />
          </div>
          <div className="flex-1 min-w-0">
            <h2 className="text-[15px] font-extrabold text-[var(--c-text)]">وضع بدون إنترنت</h2>
            <p className="text-xs text-[var(--c-text-muted)]">كل ما حُفِظ لعرضه دون اتصال</p>
          </div>
          <button
            type="button"
            onClick={refresh}
            disabled={loading || !anySurfaceActive}
            aria-label="تحديث قائمة المحتوى المحفوظ"
            data-testid="offline-panel-refresh"
            className="w-10 h-10 rounded-[10px] flex items-center justify-center text-[var(--c-text-soft)] hover:bg-[var(--c-primary-50)] hover:text-[var(--c-primary-700)] transition-colors disabled:opacity-40"
          >
            {loading ? <Loader2 className="w-5 h-5 animate-spin" /> : <RefreshCw className="w-5 h-5" />}
          </button>
          <button
            type="button"
            onClick={onClose}
            aria-label="إغلاق"
            data-testid="offline-panel-close"
            className="w-10 h-10 rounded-[10px] flex items-center justify-center text-[var(--c-text-soft)] hover:bg-[var(--c-primary-50)] hover:text-[var(--c-primary-700)] transition-colors"
          >
            <X className="w-5 h-5" />
          </button>
        </header>

        {/* Connectivity banner (honest hint, not a promise) */}
        <div
          data-testid="offline-panel-connectivity"
          className={`flex items-center gap-2 px-5 py-2.5 text-[13px] font-semibold border-b border-[var(--c-border)] ${offline ? 'text-[var(--c-danger-500)] bg-[rgba(255,82,82,0.06)]' : 'text-[var(--c-text-muted)]'}`}
        >
          {offline ? <WifiOff className="w-4 h-4 shrink-0" /> : <Wifi className="w-4 h-4 shrink-0" />}
          {offline ? 'يبدو أنك دون اتصال الآن — يمكنك فتح المحتوى المحفوظ فقط' : 'أنت متصل — يمكن فتح المحتوى المحفوظ وتحديثه'}
        </div>

        {/* Offline follow-up (req. 17) — server-confirmed ADMIN revocation notices:
            the shell has already deleted these packages AND their pending answers
            (an administrator revoked them through the admin panel). The banner is
            the clear, required message; ordinary revocations never appear here. */}
        {adminRevocations != null && adminRevocations.length > 0 && (
          <div
            role="alert"
            data-testid="offline-admin-revocations"
            className="px-5 py-2.5 border-b border-[var(--c-border)] bg-[rgba(255,82,82,0.06)]"
          >
            <div className="flex items-start gap-2">
              <AlertTriangle className="w-4 h-4 shrink-0 mt-0.5 text-[var(--c-danger-500)]" aria-hidden="true" />
              <div className="min-w-0">
                <p className="text-[12.5px] font-bold text-[var(--c-danger-500)]">حزم أُلغيت بإدارة المنصة</p>
                <ul className="mt-0.5 space-y-0.5">
                  {adminRevocations.slice(0, 5).map((notice) => (
                    <li key={notice.packageId} className="text-[11.5px] text-[var(--c-text-muted)]" data-testid="offline-admin-revocation-notice">
                      حُذفت «{notice.title || 'حزمة أسئلة'}»
                      {notice.removedPendingAnswers > 0 ? (
                        <> مع <strong className="text-[var(--c-danger-500)]">{notice.removedPendingAnswers}</strong> إجابة بانتظار المزامنة</>
                      ) : null}
                      نهائياً من هذا الجهاز بسبب إلغاء المشرف لها.
                    </li>
                  ))}
                </ul>
                <p className="mt-1 text-[11px] text-[var(--c-text-muted)]">
                  الإلغاء صادر عن إدارة المنصة — المحتوى والإجابات المرتبطة به أُزيلت دون انتظار تأكيدك.
                </p>
              </div>
            </div>
          </div>
        )}

        {/* Offline follow-up (Owner decision, req. 25): the TRUTHFUL shared storage
            summary — per-type breakdown (media + course episodes + question
            packages) against the SHARED 10 GiB cap, read from the native summary
            surface. Older shells (no summary surface) keep the honest
            media-only fallback: never a fake total. */}
        {(() => {
          // The summary crosses the dual transport (async in the new APK):
          // the meter renders from state, resolved once per panel open.
          return <OfflineStorageMeter tab={tab} catalogActive={catalogActive} items={items} />;
        })()}

        {/* Segmented tab control — media is the DEFAULT tab (existing suite parity) */}
        <div
          className="flex gap-1 px-5 py-2.5 border-b border-[var(--c-border)]"
          role="tablist"
          aria-label="أقسام وضع بدون إنترنت"
          data-testid="offline-panel-tabs"
          onKeyDown={handleTabKeyDown}
        >
          {TABS.map(({ id, label, icon: Icon, testId }, index) => {
            const selected = tab === id;
            return (
              <button
                key={id}
                ref={(node) => { tabRefs.current[index] = node; }}
                type="button"
                role="tab"
                id={`offline-panel-tab-control-${id}`}
                aria-selected={selected}
                aria-controls={`offline-panel-panel-${id}`}
                data-testid={testId}
                onClick={() => setTab(id)}
                className={`flex-1 min-h-9 inline-flex items-center justify-center gap-1.5 rounded-lg text-[12.5px] font-bold transition-colors ${selected ? 'bg-[var(--c-primary-50)] text-[var(--c-primary-700)]' : 'text-[var(--c-text-muted)] hover:bg-[var(--c-bg-hover)]'}`}
              >
                <Icon className="w-4 h-4 shrink-0" aria-hidden="true" />
                <span>{label}</span>
              </button>
            );
          })}
        </div>

        {/* Body — the active tab's panel; the whole area scrolls (long lists) */}
        <div className="flex-1 overflow-y-auto min-h-0" data-testid="offline-panel-body">
          {tab === 'media' ? (
            <div role="tabpanel" id="offline-panel-panel-media" aria-labelledby="offline-panel-tab-control-media">
              {onNavigateTo && <BrowseContentAction label="تصفح الملفات وإضافتها" description="انتقل إلى المكتبة لاختيار ملف واحد أو تنزيل مجموعة ملفات." onClick={() => onNavigateTo('/study?tab=library')} testId="offline-browse-library" />}
              <OfflineMediaList items={items} loading={loading} catalogActive={catalogActive} onOpen={nativeOpenLocal} onRemove={handleRemoveMedia} />
            </div>
          ) : tab === 'packages' ? (
            <div role="tabpanel" id="offline-panel-panel-packages" aria-labelledby="offline-panel-tab-control-packages">
              {packagesActive && <SubjectPackageManager packages={packages} onRefresh={refresh} />}
              <OfflinePackagesList
                packages={packages}
                loading={loading}
                surfaceActive={packagesActive}
                shellPresent={shellPresent}
                onOpen={handleOpenPackage}
                onRemove={handleRemovePackage}
              />
            </div>
          ) : (
            <div role="tabpanel" id="offline-panel-panel-courses" aria-labelledby="offline-panel-tab-control-courses">
              {onNavigateTo && <BrowseContentAction label="تصفح الكورسات وتنزيل الحلقات" description="اختر كورسًا ثم نزّل الحلقات المدعومة من صفحة الكورس." onClick={() => onNavigateTo('/study?tab=courses')} testId="offline-browse-courses" />}
              <OfflineCourseEpisodesList
                episodes={courses}
                loading={loading}
                surfaceActive={coursesActive}
                shellPresent={shellPresent}
                onOpen={handleOpenCourseEpisode}
                onRemove={handleRemoveCourseEpisode}
              />
            </div>
          )}
        </div>

        {/* Arabic honesty (Owner decision 5): what can NEVER be cached offline.
            The media tab keeps the original note; the courses tab carries the
            tailored YouTube note so it never contradicts the hosted episodes
            the tab itself lists. */}
        {(tab === 'media' || tab === 'courses') && (
          <div
            className="px-5 pb-1 text-[11.5px] leading-relaxed text-[var(--c-text-faint)]"
            data-testid="offline-panel-uncacheable-note"
          >
            {tab === 'media' ? UNCACHEABLE_OFFLINE_NOTE : YOUTUBE_EPISODE_OFFLINE_NOTE}
          </div>
        )}

        <footer className="px-5 py-3 border-t border-[var(--c-border)] text-[11.5px] text-[var(--c-text-faint)]">
          الملفات المحفوظة مشفّرة ومرتبطة بحسابك — تُفتح دون اتصال من داخل التطبيق فقط.
        </footer>
      </section>

      {/* W2 (revocation-confirm) — the destructive warning that guards unsynced
          answers. Plain React state: no timers, no unmount/background listeners,
          nothing counts as confirmation except the «حذف نهائي» button itself. */}
      <CenteredDialog
        open={removalCandidate != null}
        onOpenChange={(nextOpen) => {
          if (!nextOpen) setRemovalCandidate(null);
        }}
        title="حذف الحزمة والإجابات؟"
        testId="offline-package-remove-confirm"
      >
        {removalCandidate != null && (
          <>
            <div className="w-12 h-12 rounded-xl flex items-center justify-center mb-4 mx-auto" style={{ background: 'rgba(255,82,82,0.10)' }}>
              <AlertTriangle className="w-6 h-6 text-[var(--c-danger-500)]" aria-hidden="true" />
            </div>
            {removalCandidate.status === 'revoked' && (
              <p className="text-sm font-bold text-[var(--c-danger-500)] text-center mb-2" data-testid="offline-package-remove-confirm-revoked">
                هذه الحزمة مُلغاة من الجهة التعليمية.
              </p>
            )}
            <p className="text-sm text-[var(--c-text-muted)] text-center leading-relaxed">
              سيتم حذف الحزمة «{removalCandidate.title || 'حزمة أسئلة'}» نهائياً مع
              <strong className="text-[var(--c-danger-500)]"> {removalCandidate.pendingAnswerCount} </strong>
              إجابة لديك بانتظار المزامنة (إجابات غير مُزامَنة) — لا يمكن التراجع عن هذا الإجراء.
            </p>
            <div className="mt-6 flex flex-col-reverse sm:flex-row gap-2.5">
              <button
                type="button"
                onClick={() => setRemovalCandidate(null)}
                data-testid="offline-package-remove-confirm-cancel"
                className="press min-h-11 flex-1 rounded-xl px-4 text-[13px] font-bold text-[var(--c-text)] bg-[var(--c-bg-hover)] hover:bg-[var(--c-border)] transition-colors"
              >
                إلغاء
              </button>
              <button
                type="button"
                onClick={handleConfirmRemovePackage}
                data-testid="offline-package-remove-confirm-delete"
                className="press min-h-11 flex-1 rounded-xl px-4 text-[13px] font-bold text-white transition-colors"
                style={{ background: 'var(--c-danger-500)' }}
              >
                حذف نهائي
              </button>
            </div>
          </>
        )}
      </CenteredDialog>
    </div>
  ), document.body);
}

function BrowseContentAction({ label, description, onClick, testId }: { label: string; description: string; onClick: () => void; testId: string }) {
  return (
    <div className="mx-4 mt-4 mb-2 flex items-center gap-3 rounded-2xl border border-[var(--c-border)] bg-[var(--c-bg-hover)] p-4" data-testid={`${testId}-card`}>
      <div className="min-w-0 flex-1">
        <p className="text-sm font-bold text-[var(--c-text)]">{label}</p>
        <p className="mt-1 text-xs leading-relaxed text-[var(--c-text-muted)]">{description}</p>
      </div>
      <button type="button" onClick={onClick} data-testid={testId} className="press min-h-10 shrink-0 rounded-xl px-4 text-xs font-bold text-white" style={{ background: 'var(--grad-primary)' }}>
        فتح
      </button>
    </div>
  );
}

type SubjectDownloadState = { phase: 'downloading' | 'error'; message?: string };

/** Direct package management from the Offline destination. Re-checking a request
 * reuses Android's subject-keyed state; it never starts a parallel download. */
function SubjectPackageManager({ packages, onRefresh }: { packages: NativeOfflinePackageRow[] | null; onRefresh: () => void }) {
  const { data: subjects, isLoading, isError, refetch } = useMySubjects();
  const [states, setStates] = useState<Record<string, SubjectDownloadState>>({});
  const eligible = (subjects ?? []).filter((subject) => hasScope(subject, 'QuestionsExams'));

  const requestPackage = (subject: MySubjectEntry) => {
    const token = readSession()?.accessToken;
    void nativeDownloadOfflinePackage({ subjectId: subject.id, accessToken: token, title: subject.nameAr }).then((code) => {
      if (code === 'queued' || code === 'started' || code === 'downloading') {
        setStates((current) => ({ ...current, [subject.id]: { phase: 'downloading' } }));
        toast.message(code === 'downloading' ? 'الحزمة قيد التنزيل بالفعل؛ لم يبدأ تنزيل مكرر.' : `بدأ تنزيل حزمة «${subject.nameAr}».`);
        return;
      }
      if (code === 'ready') {
        setStates((current) => {
          const next = { ...current };
          delete next[subject.id];
          return next;
        });
        toast.success(`حزمة «${subject.nameAr}» محفوظة بالفعل.`);
        onRefresh();
        return;
      }
      const message = code ? nativePackageDenyMessage(code) : null;
      const errorMessage = message ?? 'تعذّر تنزيل الحزمة. تحقّق من الاتصال ثم أعد المحاولة.';
      setStates((current) => ({ ...current, [subject.id]: { phase: 'error', message: errorMessage } }));
      toast.error(errorMessage);
    });
  };

  return (
    <section className="mx-4 mt-4 mb-3 rounded-2xl border border-[var(--c-border)] bg-[var(--cms-surface)] p-4" aria-label="تنزيل حزم المواد" data-testid="offline-subject-package-manager">
      <div className="mb-3 flex items-start gap-3">
        <div className="mt-0.5 rounded-xl bg-[var(--c-primary-50)] p-2 text-[var(--c-primary-700)]"><PackageOpen className="h-5 w-5" aria-hidden="true" /></div>
        <div className="min-w-0 flex-1">
          <h3 className="text-sm font-extrabold text-[var(--c-text)]">تنزيل حزمة مادة</h3>
          <p className="mt-1 text-xs leading-relaxed text-[var(--c-text-muted)]">اختر مادة مخوّلًا بها. الحزمة تشمل أسئلة المادة وامتحاناتها، ولا يُعاد تنزيل الحزمة السارية المحفوظة.</p>
        </div>
        <button type="button" onClick={() => void refetch()} aria-label="تحديث المواد المصرح بها" data-testid="offline-subjects-refresh" className="rounded-lg p-2 text-[var(--c-text-muted)] hover:bg-[var(--c-bg-hover)]"><RefreshCw className="h-4 w-4" /></button>
      </div>
      {isLoading ? (
        <div className="flex items-center gap-2 py-3 text-xs text-[var(--c-text-muted)]" data-testid="offline-subjects-loading"><Loader2 className="h-4 w-4 animate-spin" /> جارٍ تحميل المواد المصرح بها…</div>
      ) : isError ? (
        <div className="flex items-center justify-between gap-3 rounded-xl bg-[var(--c-bg-hover)] p-3" role="alert" data-testid="offline-subjects-error">
          <span className="text-xs text-[var(--c-text-muted)]">تعذّر جلب المواد. اتصل بالإنترنت ثم حدّث القائمة.</span>
          <button type="button" onClick={() => void refetch()} className="shrink-0 text-xs font-bold text-[var(--c-primary-700)]">إعادة المحاولة</button>
        </div>
      ) : eligible.length === 0 ? (
        <p className="rounded-xl bg-[var(--c-bg-hover)] p-3 text-xs leading-relaxed text-[var(--c-text-muted)]" data-testid="offline-subjects-empty">لا توجد مادة متاحة لتنزيل حزمة أسئلتها في الحساب الحالي.</p>
      ) : (
        <ul className="divide-y divide-[var(--c-border)]" data-testid="offline-subjects-list">
          {eligible.map((subject) => {
            const saved = packages?.some((item) => item.status === 'active' && Date.parse(item.expiresAt) > Date.now() && item.subjectIds.includes(subject.id));
            const state = states[subject.id];
            return (
              <li key={subject.id} className="flex flex-wrap items-center gap-3 py-3" data-testid={`offline-subject-${subject.id}`}>
                <div className="min-w-0 flex-1">
                  <p className="truncate text-sm font-bold text-[var(--c-text)]">{subject.nameAr}</p>
                  {saved ? <p className="mt-1 text-[11px] font-semibold text-[var(--cms-success-700)]">الحزمة محفوظة وصالحة</p> : state?.phase === 'downloading' ? <p className="mt-1 text-[11px] text-[var(--c-text-muted)]">جارٍ التنزيل — اضغط للتحقق من الحالة</p> : state?.phase === 'error' ? <p className="mt-1 text-[11px] text-[var(--c-danger-500)]">{state.message}</p> : <p className="mt-1 text-[11px] text-[var(--c-text-muted)]">لم تُحفظ الحزمة بعد</p>}
                </div>
                <button type="button" disabled={Boolean(saved)} onClick={() => requestPackage(subject)} data-testid={`offline-subject-download-${subject.id}`} className="press inline-flex min-h-10 items-center gap-2 rounded-xl px-4 text-xs font-bold text-white disabled:cursor-not-allowed disabled:opacity-55" style={{ background: 'var(--grad-primary)' }}>
                  {state?.phase === 'downloading' ? <RefreshCw className="h-4 w-4" /> : saved ? <PackageOpen className="h-4 w-4" /> : <FileQuestion className="h-4 w-4" />}
                  {state?.phase === 'downloading' ? 'تحقق من الحالة' : state?.phase === 'error' ? 'إعادة المحاولة' : saved ? 'محفوظة' : 'تنزيل الحزمة'}
                </button>
              </li>
            );
          })}
        </ul>
      )}
    </section>
  );
}

// ===== Tab 1 — media (Night Task 3 behavior, extracted verbatim) =====

function OfflineMediaList({ items, loading, catalogActive, onOpen, onRemove }: {
  items: NativeCachedItem[] | null;
  loading: boolean;
  catalogActive: boolean;
  onOpen: (contentId: string) => void;
  onRemove: (contentId: string) => void;
}) {
  if (!catalogActive) {
    return (
      <div className="h-full flex flex-col items-center justify-center gap-3 p-8 text-center" data-testid="offline-panel-browser-empty">
        <CloudOff className="w-10 h-10 text-[var(--c-text-faint)]" />
        <p className="text-sm font-bold text-[var(--c-text)]">لا يوجد محتوى محفوظ في المتصفّح</p>
        <p className="max-w-[280px] text-[13px] leading-relaxed text-[var(--c-text-muted)]">
          التخزين المشفّر للعرض دون اتصال يعمل داخل تطبيق أندرويد — كل ملف تفتحه هناك يُحفَظ تلقائياً ويظهر في هذه اللوحة داخل التطبيق.
        </p>
      </div>
    );
  }
  if (loading) {
    return (
      <div className="h-full flex items-center justify-center p-8">
        <Loader2 className="w-7 h-7 animate-spin text-[var(--c-primary-700)]" />
      </div>
    );
  }
  if (!items || items.length === 0) {
    return (
      <div className="h-full flex flex-col items-center justify-center gap-3 p-8 text-center" data-testid="offline-panel-empty">
        <CloudOff className="w-10 h-10 text-[var(--c-text-faint)]" />
        <p className="text-sm font-bold text-[var(--c-text)]">لم يُحفَظ أي ملف بعد</p>
        <p className="max-w-[280px] text-[13px] leading-relaxed text-[var(--c-text-muted)]">
          افتح أي ملف من المكتبة أو المحاضرات وسيُحفَظ تلقائياً لعرضه دون اتصال.
        </p>
      </div>
    );
  }
  return (
    <ul className="divide-y divide-[var(--c-border)]" data-testid="offline-panel-list">
      {items.map((item) => {
        const Icon = TYPE_ICONS[item.type] ?? FileText;
        const size = formatBytes(item.bytes);
        return (
          <li key={item.contentId} className="flex items-center gap-3 px-5 py-3.5" data-testid={`offline-item-${item.contentId}`}>
            <div className="w-9 h-9 rounded-[10px] bg-[var(--c-primary-50)] text-[var(--c-primary-700)] flex items-center justify-center shrink-0">
              <Icon className="w-[18px] h-[18px]" />
            </div>
            <div className="flex-1 min-w-0">
              <p className="text-[13.5px] font-bold text-[var(--c-text)] truncate">{item.title || 'ملف بدون عنوان'}</p>
              <p className="text-[11.5px] text-[var(--c-text-muted)]" dir="rtl">
                {TYPE_LABELS[item.type] ?? item.type}
                {size ? ` · ${size}` : ''}
              </p>
            </div>
            <button
              type="button"
              onClick={() => onOpen(item.contentId)}
              aria-label={`فتح ${item.title || 'الملف'} دون اتصال`}
              className="press min-h-9 px-3.5 py-1.5 rounded-xl text-[12.5px] font-bold text-white"
              style={{ background: 'var(--grad-primary)' }}
            >
              فتح
            </button>
            <button
              type="button"
              onClick={() => onRemove(item.contentId)}
              aria-label={`حذف ${item.title || 'الملف'} من المحفوظات`}
              className="w-9 h-9 rounded-[10px] flex items-center justify-center text-[var(--c-text-faint)] hover:text-[var(--c-danger-500)] hover:bg-[rgba(255,82,82,0.08)] transition-colors"
            >
              <Trash2 className="w-[17px] h-[17px]" />
            </button>
          </li>
        );
      })}
    </ul>
  );
}

// ===== Tab 2 — offline question packages (Wave 2 bridge contract) =====

function OfflinePackagesList({ packages, loading, surfaceActive, shellPresent, onOpen, onRemove }: {
  packages: NativeOfflinePackageRow[] | null;
  loading: boolean;
  surfaceActive: boolean;
  shellPresent: boolean;
  onOpen: (packageId: string) => void;
  /** W2 revocation-confirm: receives the whole ROW — the answer-gated dialog needs the pending count + revoked flag. */
  onRemove: (row: NativeOfflinePackageRow) => void;
}) {
  if (!surfaceActive) {
    // Honesty contract: older shells explain the upgrade path; a plain
    // browser explains that package storage is Android-shell-only.
    return (
      <div className="h-full flex flex-col items-center justify-center gap-3 p-8 text-center" data-testid="offline-packages-unavailable">
        <PackageOpen className="w-10 h-10 text-[var(--c-text-faint)]" />
        <p className="text-sm font-bold text-[var(--c-text)]">
          {shellPresent ? 'حزم الأسئلة دون اتصال تتوفر بعد تحديث التطبيق إلى الإصدار الأحدث.' : 'حزم الأسئلة دون اتصال تعمل داخل تطبيق أندرويد فقط.'}
        </p>
        {!shellPresent && (
          <p className="max-w-[280px] text-[13px] leading-relaxed text-[var(--c-text-muted)]">
            تخزين الحزم دون اتصال مشفّر ومرتبط بحسابك — لا يوفّره المتصفّح.
          </p>
        )}
      </div>
    );
  }
  if (loading) {
    return (
      <div className="h-full flex items-center justify-center p-8">
        <Loader2 className="w-7 h-7 animate-spin text-[var(--c-primary-700)]" />
      </div>
    );
  }
  if (!packages || packages.length === 0) {
    return (
      <div className="h-full flex flex-col items-center justify-center gap-3 p-8 text-center" data-testid="offline-packages-empty">
        <FileQuestion className="w-10 h-10 text-[var(--c-text-faint)]" />
        <p className="text-sm font-bold text-[var(--c-text)]">لم تُحمَّل أي حزمة بعد</p>
        <p className="max-w-[280px] text-[13px] leading-relaxed text-[var(--c-text-muted)]">
          افتح صفحة اختبار أو صفحة مادة واضغط «تحميل دون اتصال».
        </p>
      </div>
    );
  }
  return (
    <ul className="divide-y divide-[var(--c-border)]" data-testid="offline-packages-list">
      {packages.map((row) => {
        const title = row.title || 'حزمة أسئلة';
        const meta: string[] = [];
        if (row.questionCount != null) meta.push(`${row.questionCount} سؤال`);
        if (row.pendingAnswerCount != null && row.pendingAnswerCount > 0) meta.push(`إجابات بانتظار المزامنة: ${row.pendingAnswerCount}`);
        meta.push(`تنتهي: ${formatDate(row.expiresAt)}`);
        // W3: only a REAL, counted omission warns — undefined (unknown/legacy
        // row) and 0 (parsed, fully successful) render nothing. The chip never
        // blocks opening the package; it only refuses the "complete" reading.
        const omittedImages = row.omittedImageCount != null && row.omittedImageCount > 0 ? row.omittedImageCount : null;
        return (
          <li key={row.packageId} className="flex items-center gap-3 px-5 py-3.5" data-testid={`offline-package-${row.packageId}`}>
            <div className="w-9 h-9 rounded-[10px] bg-[var(--c-primary-50)] text-[var(--c-primary-700)] flex items-center justify-center shrink-0">
              <FileQuestion className="w-[18px] h-[18px]" />
            </div>
            <div className="flex-1 min-w-0">
              <p className="flex items-center gap-2 min-w-0">
                <span className="text-[13.5px] font-bold text-[var(--c-text)] truncate">{title}</span>
                <span
                  className={`shrink-0 rounded-full px-2 py-0.5 text-[10.5px] font-bold ${PACKAGE_STATUS_CLASSES[row.status]}`}
                  data-testid={`offline-package-status-${row.packageId}`}
                >
                  {PACKAGE_STATUS_LABELS[row.status]}
                </span>
                {row.status === 'active' && Date.parse(row.expiresAt) <= Date.now() && (
                  <span
                    className="shrink-0 rounded-full px-2 py-0.5 text-[10.5px] font-bold bg-[rgba(255,152,0,0.12)] text-[var(--c-warning-600,rgb(180,120,10))]"
                    data-testid={`offline-package-expired-${row.packageId}`}
                  >
                    منتهية الصلاحية
                  </span>
                )}
                {omittedImages != null && (
                  <span
                    role="note"
                    className={`shrink-0 inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[10.5px] font-bold ${PACKAGE_OMITTED_IMAGES_CHIP_CLASS}`}
                    data-testid={`offline-package-omitted-images-${row.packageId}`}
                  >
                    <ImageOff className="w-3 h-3 shrink-0" aria-hidden="true" />
                    صور ناقصة: {omittedImages}
                  </span>
                )}
              </p>
              <p className="text-[11.5px] text-[var(--c-text-muted)] mt-0.5" dir="rtl">
                {meta.join(' · ')}
              </p>
            </div>
            <button
              type="button"
              onClick={() => onOpen(row.packageId)}
              aria-label={`بدء امتحان ${title} دون اتصال`}
              data-testid={`offline-package-open-${row.packageId}`}
              className="press min-h-9 px-3.5 py-1.5 rounded-xl text-[12.5px] font-bold text-white"
              style={{ background: 'var(--grad-primary)' }}
            >
              بدء الامتحان
            </button>
            <button
              type="button"
              onClick={() => onRemove(row)}
              aria-label={`حذف ${title} من الحزم المحفوظة`}
              data-testid={`offline-package-remove-${row.packageId}`}
              className="w-9 h-9 rounded-[10px] flex items-center justify-center text-[var(--c-text-faint)] hover:text-[var(--c-danger-500)] hover:bg-[rgba(255,82,82,0.08)] transition-colors"
            >
              <Trash2 className="w-[17px] h-[17px]" />
            </button>
          </li>
        );
      })}
    </ul>
  );
}

// ===== Tab 3 — hosted course episodes (Wave 5 bridge contract) =====

function OfflineCourseEpisodesList({ episodes, loading, surfaceActive, shellPresent, onOpen, onRemove }: {
  episodes: NativeOfflineCourseEpisodeRow[] | null;
  loading: boolean;
  surfaceActive: boolean;
  shellPresent: boolean;
  onOpen: (episodeId: string) => void;
  onRemove: (episodeId: string) => void;
}) {
  if (!surfaceActive) {
    return (
      <div className="h-full flex flex-col items-center justify-center gap-3 p-8 text-center" data-testid="offline-courses-unavailable">
        <MonitorPlay className="w-10 h-10 text-[var(--c-text-faint)]" />
        <p className="text-sm font-bold text-[var(--c-text)]">
          {shellPresent ? 'تحميل حلقات الكورس دون اتصال يتوفر بعد تحديث التطبيق.' : 'تحميل حلقات الكورس دون اتصال يعمل داخل تطبيق أندرويد فقط.'}
        </p>
        {!shellPresent && (
          <p className="max-w-[280px] text-[13px] leading-relaxed text-[var(--c-text-muted)]">
            تخزين الحلقات دون اتصال مشفّر ومرتبط بحسابك — لا يوفّره المتصفّح.
          </p>
        )}
      </div>
    );
  }
  if (loading) {
    return (
      <div className="h-full flex items-center justify-center p-8">
        <Loader2 className="w-7 h-7 animate-spin text-[var(--c-primary-700)]" />
      </div>
    );
  }
  if (!episodes || episodes.length === 0) {
    return (
      <div className="h-full flex flex-col items-center justify-center gap-3 p-8 text-center" data-testid="offline-courses-empty">
        <MonitorPlay className="w-10 h-10 text-[var(--c-text-faint)]" />
        <p className="text-sm font-bold text-[var(--c-text)]">لم تُحمَّل أي حلقة بعد</p>
        <p className="max-w-[280px] text-[13px] leading-relaxed text-[var(--c-text-muted)]">
          افتح صفحة الكورس واضغط «تحميل دون اتصال» بجانب الحلقة.
        </p>
      </div>
    );
  }
  return (
    <ul className="divide-y divide-[var(--c-border)]" data-testid="offline-courses-list">
      {episodes.map((row) => {
        const title = row.title || 'حلقة كورس';
        const Icon = row.type === 'audio' ? Music : MonitorPlay;
        const size = formatBytes(row.bytes);
        return (
          <li key={row.episodeId} className="flex items-center gap-3 px-5 py-3.5" data-testid={`offline-course-episode-${row.episodeId}`}>
            <div className="w-9 h-9 rounded-[10px] bg-[var(--c-primary-50)] text-[var(--c-primary-700)] flex items-center justify-center shrink-0">
              <Icon className="w-[18px] h-[18px]" />
            </div>
            <div className="flex-1 min-w-0">
              <p className="text-[13.5px] font-bold text-[var(--c-text)] truncate">{title}</p>
              <p className="text-[11.5px] text-[var(--c-text-muted)]" dir="rtl">
                {row.type === 'audio' ? 'صوت' : 'فيديو'}
                {size ? ` · ${size}` : ''}
              </p>
            </div>
            <button
              type="button"
              onClick={() => onOpen(row.episodeId)}
              aria-label={`فتح ${title} دون اتصال`}
              data-testid={`offline-course-open-${row.episodeId}`}
              className="press min-h-9 px-3.5 py-1.5 rounded-xl text-[12.5px] font-bold text-white"
              style={{ background: 'var(--grad-primary)' }}
            >
              فتح
            </button>
            <button
              type="button"
              onClick={() => onRemove(row.episodeId)}
              aria-label={`حذف ${title} من الحلقات المحفوظة`}
              data-testid={`offline-course-remove-${row.episodeId}`}
              className="w-9 h-9 rounded-[10px] flex items-center justify-center text-[var(--c-text-faint)] hover:text-[var(--c-danger-500)] hover:bg-[rgba(255,82,82,0.08)] transition-colors"
            >
              <Trash2 className="w-[17px] h-[17px]" />
            </button>
          </li>
        );
      })}
    </ul>
  );
}

/**
 * Offline follow-up (Owner decision, req. 25) — the TRUTHFUL shared storage
 * meter. The summary crosses the dual transport (asynchronous in the new APK),
 * so it renders from state: null until the round-trip answers, then the
 * per-type breakdown (media + episodes + packages) against the SHARED 10 GiB
 * cap. Older shells (no summary surface) keep the honest media-only fallback —
 * never a fake total.
 */
function OfflineStorageMeter({ tab, catalogActive, items }: { tab: OfflineTab; catalogActive: boolean; items: NativeCachedItem[] | null }) {
  const [summary, setSummary] = useState<NativeStorageSummary | null>(null);

  useEffect(() => {
    let cancelled = false;
    void nativeStorageSummary().then((value) => {
      if (!cancelled) setSummary(value);
    });
    return () => { cancelled = true; };
  }, []);

  if (!summary || summary.capBytes <= 0) {
    // Older shell (no summary surface): keep the previous honest
    // media-only meter so the panel never shows a fake total.
    if (!(tab === 'media' && catalogActive && items && items.length > 0)) return null;
    return (
      <div className="px-5 py-3 border-b border-[var(--c-border)]" data-testid="offline-panel-meter">
        <div className="flex items-center justify-between text-[11.5px] font-semibold text-[var(--c-text-muted)]">
          <span>مساحة التخزين دون اتصال (ملفات المكتبة)</span>
          <span dir="rtl" data-testid="offline-panel-meter-value">
            {formatBytes(totalCachedBytes(items))} من {formatBytes(NATIVE_MEDIA_CACHE_MAX_BYTES)}
          </span>
        </div>
        <div className="mt-1.5 h-1.5 w-full rounded-full bg-[var(--c-border)] overflow-hidden">
          <div
            className="h-full rounded-full"
            style={{
              width: `${Math.min(100, Math.max(1, (totalCachedBytes(items) / NATIVE_MEDIA_CACHE_MAX_BYTES) * 100))}%`,
              background: 'var(--grad-primary)',
            }}
          />
        </div>
      </div>
    );
  }
  const used = summary.mediaBytes + summary.episodeBytes + summary.packageBytes;
  const ratio = Math.min(100, (used / summary.capBytes) * 100);
  return (
    <div className="px-5 py-3 border-b border-[var(--c-border)]" data-testid="offline-panel-meter">
      <div className="flex items-center justify-between text-[11.5px] font-semibold text-[var(--c-text-muted)]">
        <span>مساحة التخزين دون اتصال (مشتركة لكل المحتوى)</span>
        <span dir="rtl" data-testid="offline-panel-meter-value">
          {formatBytes(used)} من {formatBytes(summary.capBytes)}
        </span>
      </div>
      <div className="mt-1.5 h-1.5 w-full rounded-full bg-[var(--c-border)] overflow-hidden" role="progressbar" aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(ratio)}>
        <div
          className="h-full rounded-full"
          style={{ width: `${Math.max(1, ratio)}%`, background: ratio >= 95 ? 'var(--c-danger-500)' : 'var(--grad-primary)' }}
        />
      </div>
      {/* Per-type breakdown — truthful bytes by content type. */}
      <div className="mt-2 grid grid-cols-3 gap-1.5 text-center">
        <div className="rounded-lg bg-[var(--c-bg-hover)] px-1 py-1.5">
          <p className="text-[10px] text-[var(--c-text-faint)]">ملفات</p>
          <p className="text-[11px] font-bold text-[var(--c-text-soft)]" data-testid="offline-panel-meter-media">{formatBytes(summary.mediaBytes)}</p>
        </div>
        <div className="rounded-lg bg-[var(--c-bg-hover)] px-1 py-1.5">
          <p className="text-[10px] text-[var(--c-text-faint)]">حزم الأسئلة</p>
          <p className="text-[11px] font-bold text-[var(--c-text-soft)]" data-testid="offline-panel-meter-packages">{formatBytes(summary.packageBytes)}</p>
        </div>
        <div className="rounded-lg bg-[var(--c-bg-hover)] px-1 py-1.5">
          <p className="text-[10px] text-[var(--c-text-faint)]">حلقات الكورسات</p>
          <p className="text-[11px] font-bold text-[var(--c-text-soft)]" data-testid="offline-panel-meter-episodes">{formatBytes(summary.episodeBytes)}</p>
        </div>
      </div>
    </div>
  );
}
