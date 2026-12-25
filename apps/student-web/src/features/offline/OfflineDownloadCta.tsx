import { Download, ImageOff, Loader2, PackageCheck, RefreshCw, WifiOff } from 'lucide-react';
import { toast } from 'sonner';
import { hasNativeShell } from '@/utils/native-bridge';
import {
  isNativePackagesSurfaceActive,
  nativeDownloadOfflinePracticePackage,
  nativeOpenOfflineExam,
  nativePackageDenyMessage,
  nativePackageDownloadToast,
} from '@/utils/native-packages';
import {
  isNativeCoursesSurfaceActive,
  nativeEnsureCourseEpisodeLocal,
  nativeCourseDownloadToast,
} from '@/utils/native-courses';
import { readSession } from '@/services/session-store';
import { formatDate } from '@/utils';
import { useOfflineSubjectPackageStatus } from './useOfflinePackageRequestStatus';
import { useOfflineStatus } from './useOfflineStatus';

/**
 * Wave 1 (UX 1D) — the shared contextual «تحميل دون اتصال» CTA used by the
 * exam page, the subject page and the course player.
 *
 * Offline completion follow-up (Owner decision 3): when the shell carries the
 * read-only request-status surface, the SUBJECT-scoped package CTA becomes a
 * stateful inline widget — the student sees the truthful state at the point of
 * intent instead of a one-shot toast:
 *   not downloaded → download button (with an honest «needs connection» note
 *   while offline); downloading → live progress (percent when the shell reports
 *   one); saved → «بدء الامتحان دون اتصال» (never a duplicate download) plus the
 *   expiry, question count and the incomplete-images warning; expired → re-download;
 *   revoked → warning + retry; failed → retry with the honest deny message.
 *
 * Honesty contract (unchanged):
 *  - INVISIBLE in a plain browser (no native shell → render nothing).
 *  - Inside an OLDER shell (no request-status surface): the established
 *    toast-only behavior — a toast per action, progress via the offline panel.
 *  - Exam-scoped CTAs (no subjectId) keep the toast contract — the exam scope
 *    cannot be matched against stored manifests from the web side.
 */

export type OfflineDownloadCtaProps =
  | {
      /** Question-package download (Wave 2 surface). */
      kind: 'package';
      testId: string;
      /** Subject scope — present on the subject-page CTA. */
      subjectId?: string;
      /** Exam scope — the exam-page CTA only knows the exam id (the ExamSession
       *  DTO carries no subject identifier), so it passes examId alone. */
      examId?: string;
      title?: string;
      /** Visible label ('button' variant) / accessible name ('icon' variant). */
      label?: string;
      variant?: 'button' | 'icon';
    }
  | {
      /** Hosted course-episode download (Wave 5 surface). */
      kind: 'episode';
      testId: string;
      episodeId: string;
      courseId?: string;
      /** Subject scope of the course — REQUIRED by the native entitlement
       *  issuance for course episodes (CourseDetail.subjectId); the page
       *  threads it from the course it already loads. */
      subjectId?: string;
      title?: string;
      assetType?: string;
      label?: string;
      variant?: 'button' | 'icon';
    };

const DEFAULT_LABEL = 'تحميل دون اتصال';
const OFFLINE_NOTE = 'تنزيل الحزمة يتطلب اتصالاً بالإنترنت — المحتوى المحفوظ يظل متاحاً دون اتصال.';

export function OfflineDownloadCta(props: OfflineDownloadCtaProps) {
  // Zero chrome outside the Android shell (W1 honesty contract).
  if (!hasNativeShell()) return null;

  // Official exam sessions are always online-only; offline packages are for
  // subject training banks, never for a formal exam attempt.
  if (props.kind === 'package' && props.examId) {
    return <span data-testid={props.testId} role="note" className="text-xs font-semibold text-[var(--c-text-muted)]">الامتحانات الرسمية تتطلب اتصالًا بالإنترنت.</span>;
  }

  // The stateful inline widget applies to the SUBJECT-scoped package CTA
  // (button variant): the exam-page CTA carries no subjectId and keeps the
  // toast contract — its scope cannot be matched against stored manifests.
  if (props.kind === 'package' && props.subjectId && props.variant !== 'icon') {
    return <SubjectPackageCta {...props} subjectId={props.subjectId} />;
  }

  const label = props.label ?? DEFAULT_LABEL;
  const variant = props.variant ?? 'button';

  const handleClick = () => {
    if (props.kind === 'package') {
      if (!isNativePackagesSurfaceActive()) {
        toast.message('تحميل الحزم دون اتصال يتوفر بعد تحديث التطبيق.');
        return;
      }
      if (!props.subjectId) {
        toast.message('الامتحانات الرسمية تتطلب اتصالًا بالإنترنت.');
        return;
      }
      const session = readSession();
      void nativeDownloadOfflinePracticePackage({
        subjectId: props.subjectId,
        title: props.title,
        accessToken: session?.accessToken,
      }).then((code) => {
        const copy = nativePackageDownloadToast(code);
        if (copy.kind === 'error') toast.error(copy.message);
        else toast.message(copy.message);
      });
      return;
    }
    if (!isNativeCoursesSurfaceActive()) {
      toast.message('تحميل حلقات الكورس دون اتصال يتوفر بعد تحديث التطبيق.');
      return;
    }
    void nativeEnsureCourseEpisodeLocal({
      episodeId: props.episodeId,
      courseId: props.courseId,
      subjectId: props.subjectId,
      title: props.title,
      assetType: props.assetType,
    }).then((code) => {
      const copy = nativeCourseDownloadToast(code);
      if (copy.kind === 'error') toast.error(copy.message);
      else toast.message(copy.message);
    });
  };

  if (variant === 'icon') {
    return (
      <button
        type="button"
        onClick={handleClick}
        aria-label={label}
        title={label}
        data-testid={props.testId}
        className="press self-center w-9 h-9 shrink-0 me-2 rounded-[10px] flex items-center justify-center text-[var(--c-text-faint)] hover:text-[var(--c-primary-700)] hover:bg-[var(--c-primary-50)] transition-colors"
      >
        <Download className="w-[18px] h-[18px]" aria-hidden="true" />
      </button>
    );
  }

  return (
    <button
      type="button"
      onClick={handleClick}
      data-testid={props.testId}
      className="press inline-flex min-h-11 items-center gap-1.5 rounded-xl border border-[var(--c-primary-200)] bg-[var(--c-primary-50)] px-3.5 text-xs font-bold text-[var(--c-primary-700)] transition-colors hover:bg-[var(--c-primary-100)]"
    >
      <Download className="w-4 h-4 shrink-0" aria-hidden="true" />
      {label}
    </button>
  );
}

/** The stateful subject-page package CTA (read-only status surface required). */
function SubjectPackageCta(props: { testId: string; subjectId: string; examId?: string; title?: string; label?: string }) {
  const { state, poke, supported } = useOfflineSubjectPackageStatus(props.subjectId);
  const offline = useOfflineStatus();

  const startDownload = () => {
    if (!isNativePackagesSurfaceActive()) {
      toast.message('تحميل الحزم دون اتصال يتوفر بعد تحديث التطبيق.');
      return;
    }
    const session = readSession();
    void nativeDownloadOfflinePracticePackage({
      subjectId: props.subjectId,
      title: props.title,
      accessToken: session?.accessToken,
    }).then((code) => {
      const copy = nativePackageDownloadToast(code);
      if (copy.kind === 'error') toast.error(copy.message);
      else toast.message(copy.message);
    });
    poke();
  };

  const openSaved = (packageId: string) => {
    void nativeOpenOfflineExam(packageId).then((code) => {
      if (code === null) {
        toast.error('تعذّر بدء الامتحان دون اتصال — أعد المحاولة.');
        return;
      }
      if (code === 'opening') return;
      const message = nativePackageDenyMessage(code);
      if (message) toast.error(message);
    });
  };

  // Older shell: keep the established toast-only contract.
  if (!supported) {
    return (
      <button
        type="button"
        onClick={startDownload}
        data-testid={props.testId}
        className="press inline-flex min-h-11 items-center gap-1.5 rounded-xl border border-[var(--c-primary-200)] bg-[var(--c-primary-50)] px-3.5 text-xs font-bold text-[var(--c-primary-700)] transition-colors hover:bg-[var(--c-primary-100)]"
      >
        <Download className="w-4 h-4 shrink-0" aria-hidden="true" />
        {props.label ?? 'تحميل أسئلة المادة دون اتصال'}
      </button>
    );
  }

  if (state.kind === 'downloading') {
    return (
      <div
        role="status"
        aria-live="polite"
        data-testid="subject-offline-package-progress"
        className="inline-flex min-h-11 flex-wrap items-center gap-2 rounded-xl border border-[var(--c-primary-200)] bg-[var(--c-primary-50)] px-3.5 py-2 text-xs font-bold text-[var(--c-primary-700)]"
      >
        <Loader2 className="w-4 h-4 shrink-0 animate-spin" aria-hidden="true" />
        <span>
          جارٍ تنزيل حزمة الأسئلة…
          {state.percent !== null && (
            <>
              {' '}
              <span lang="en">{state.percent}%</span>
            </>
          )}
        </span>
        <progress className="ms-1 h-1.5 w-28 overflow-hidden rounded-full" max={100} value={state.percent ?? undefined} aria-label="تقدم تنزيل حزمة الأسئلة" />
      </div>
    );
  }

  if (state.kind === 'saved') {
    return (
      <div className="flex flex-col items-start gap-1.5" data-testid="subject-offline-package-saved">
        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            onClick={() => openSaved(state.row.packageId)}
            data-testid="subject-offline-open-cta"
            className="press inline-flex min-h-11 items-center gap-1.5 rounded-xl px-3.5 text-xs font-bold text-white"
            style={{ background: 'var(--grad-primary)' }}
          >
            <PackageCheck className="w-4 h-4 shrink-0" aria-hidden="true" />
            بدء الامتحان دون اتصال
          </button>
          {state.incomplete && (
            <span
              role="note"
              className="inline-flex shrink-0 items-center gap-1 rounded-full bg-[rgba(255,152,0,0.12)] px-2 py-0.5 text-[10.5px] font-bold text-[var(--c-warning-600,rgb(180,120,10))]"
              data-testid="subject-offline-package-incomplete"
            >
              <ImageOff className="w-3 h-3 shrink-0" aria-hidden="true" />
              حزمة ناقصة الصور: <span lang="en">{state.row.omittedImageCount ?? 0}</span>
            </span>
          )}
        </div>
        <p className="text-[11px] leading-relaxed text-[var(--c-text-muted)]">
          الحزمة محفوظة وصالحة
          {state.row.questionCount != null && (
            <>
              {' '}— <span lang="en">{state.row.questionCount}</span> سؤال
            </>
          )}
          {' '}— تنتهي: {formatDate(state.row.expiresAt)}
        </p>
      </div>
    );
  }

  if (state.kind === 'expired') {
    return (
      <div className="flex flex-col items-start gap-1.5" data-testid="subject-offline-package-expired">
        <button
          type="button"
          onClick={startDownload}
          data-testid={props.testId}
          className="press inline-flex min-h-11 items-center gap-1.5 rounded-xl border border-[var(--c-primary-200)] bg-[var(--c-primary-50)] px-3.5 text-xs font-bold text-[var(--c-primary-700)] transition-colors hover:bg-[var(--c-primary-100)]"
        >
          <RefreshCw className="w-4 h-4 shrink-0" aria-hidden="true" />
          إعادة تنزيل الحزمة
        </button>
        <p className="text-[11px] leading-relaxed text-[var(--c-text-muted)]">
          انتهت صلاحية الحزمة المحفوظة — أعد تنزيلها لتعمل دون اتصال مرة أخرى.
        </p>
      </div>
    );
  }

  if (state.kind === 'revoked') {
    return (
      <div className="flex flex-col items-start gap-1.5" data-testid="subject-offline-package-revoked">
        <button
          type="button"
          onClick={startDownload}
          data-testid={props.testId}
          className="press inline-flex min-h-11 items-center gap-1.5 rounded-xl border border-[var(--c-primary-200)] bg-[var(--c-primary-50)] px-3.5 text-xs font-bold text-[var(--c-primary-700)] transition-colors hover:bg-[var(--c-primary-100)]"
        >
          <RefreshCw className="w-4 h-4 shrink-0" aria-hidden="true" />
          تنزيل حزمة جديدة
        </button>
        <p className="text-[11px] leading-relaxed text-[var(--c-text-muted)]">
          أُلغيت هذه الحزمة — يمكنك تنزيل حزمة جديدة إن كانت المادة متاحة لحسابك.
        </p>
      </div>
    );
  }

  if (state.kind === 'error') {
    const isNetwork = state.code === 'network' || state.code === 'rate_limited';
    const message = isNetwork
      ? 'فشل التنزيل — تعذّر الاتصال بالخادم. تحقّق من اتصالك بالإنترنت ثم أعد المحاولة.'
      : nativePackageDenyMessage(state.code === 'quota' ? 'quota' : `error:${state.code}`) ?? 'فشل تنزيل الحزمة — أعد المحاولة.';
    return (
      <div className="flex flex-col items-start gap-1.5" data-testid="subject-offline-package-error">
        <button
          type="button"
          onClick={startDownload}
          data-testid={props.testId}
          className="press inline-flex min-h-11 items-center gap-1.5 rounded-xl border border-[var(--c-primary-200)] bg-[var(--c-primary-50)] px-3.5 text-xs font-bold text-[var(--c-primary-700)] transition-colors hover:bg-[var(--c-primary-100)]"
        >
          <RefreshCw className="w-4 h-4 shrink-0" aria-hidden="true" />
          إعادة المحاولة
        </button>
        <p className="text-[11px] leading-relaxed text-[var(--c-danger-500)]">{message}</p>
      </div>
    );
  }

  // absent (or a deny status with nothing usable stored): the download action.
  return (
    <div className="flex flex-col items-start gap-1.5" data-testid="subject-offline-package-absent">
      <button
        type="button"
        onClick={startDownload}
        data-testid={props.testId}
        className="press inline-flex min-h-11 items-center gap-1.5 rounded-xl border border-[var(--c-primary-200)] bg-[var(--c-primary-50)] px-3.5 text-xs font-bold text-[var(--c-primary-700)] transition-colors hover:bg-[var(--c-primary-100)]"
      >
        <Download className="w-4 h-4 shrink-0" aria-hidden="true" />
        {props.label ?? 'تحميل أسئلة المادة دون اتصال'}
      </button>
      {offline && (
        <p className="flex items-center gap-1.5 text-[11px] leading-relaxed text-[var(--c-text-muted)]" data-testid="subject-offline-package-needs-connection">
          <WifiOff className="w-3.5 h-3.5 shrink-0" aria-hidden="true" />
          {OFFLINE_NOTE}
        </p>
      )}
    </div>
  );
}
