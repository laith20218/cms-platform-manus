import { Fragment, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useParams } from 'react-router-dom';
import { motion } from 'framer-motion';
import { toast } from 'sonner';
import { AlertTriangle, BookOpen, Clock, CloudOff, Flag, ImageOff, Loader2, XCircle } from 'lucide-react';
import { QuestionRow, type QuestionRowData } from '@/components/QuestionRow';
import { isMatchingType } from '@/features/questions/services/matching';
// D-24 parity — the submit confirm rides the shared Radix CenteredDialog
// (focus-trapped + ESC), exactly like the online ExamPage.
import { CenteredDialog } from '@/components/ui/Overlays';
import {
  captureOfflineAnswer,
  getOfflineExamPayload,
  getOfflineExamSyncStatus,
  isOfflineExamBridgeActive,
  OFFLINE_EXAM_MAX_DURATION_SECONDS,
  OFFLINE_EXAM_SYNC_MESSAGES,
  submitOfflineExam,
  type OfflineExamPayload,
  type OfflineExamQuestionPayload,
} from '@/utils/native-offline-exam';
import { formatDate } from '@/utils';

/**
 * W3 (UX 2A) — the offline exam player page. It renders the SAME shared
 * [QuestionRow] the online ExamPage renders, inside a mirrored exam-phase
 * chrome, but its ONLY data source is the dedicated `window.CmsOfflineExam`
 * bridge of OfflineExamWebActivity (never the web session, never storage):
 *
 *  - 'loading'  → polls the bridge every 600ms (up to 20s) for the decrypted
 *                 payload; the native runner resolves openOnline/continueOffline.
 *  - 'denied'   → the honest Arabic message per deny code (denied_session /
 *                 denied_package / absent / default).
 *  - 'ready'    → the exam: pendingAnswers restore the selection map, selections
 *                 capture through the encrypted store (deny → revert + toast),
 *                 submit enqueues the package sync and polls its status.
 *  - 'browser'  → no bridge: this page works only inside the Android exam
 *                 webview after downloading a question package.
 *
 * Memory only: NOTHING is written to localStorage/sessionStorage — answers
 * live in the encrypted native store, restored via pendingAnswers.
 */

type Phase = 'loading' | 'timeout' | 'denied' | 'ready' | 'browser';
type SyncPhase = 'idle' | 'submitting' | 'done';

/** Bridge poll cadence + the honest 20s ceiling for the native payload resolution. */
const PAYLOAD_POLL_MS = 600;
const PAYLOAD_TIMEOUT_MS = 20_000;
/** Sync status poll cadence + ceiling (network syncs may be slow). */
const SYNC_POLL_MS = 700;
const SYNC_TIMEOUT_MS = 60_000;

const DENY_MESSAGES: Record<string, string> = {
  denied_session: 'الجلسة غير متاحة؛ لا يمكن فتح محتوى Offline محمي.',
  denied_package: 'تم رفض الحزمة أو انتهت نافذة الاستخدام المسموح بها.',
  absent: 'لا توجد حزمة محفوظة بهذا المعرف.',
};

const DEFAULT_DENY_MESSAGE = 'تعذر فتح الامتحان دون اتصال.';
const BROWSER_MESSAGE = 'هذه الصفحة تعمل داخل تطبيق أندرويد فقط بعد تحميل حزمة أسئلة.';
const CAPTURE_DENY_MESSAGE = 'تعذر حفظ الإجابة لأن الحزمة لم تعد صالحة.';
const SYNC_FALLBACK_MESSAGE = 'تعذّر تأكيد حالة المزامنة؛ بقيت الإجابات المحلية محفوظة.';
const SYNC_SUCCESS_CODES = new Set(['synced', 'no_pending_answers']);

export default function OfflineExamPage() {
  // The route param is display/context only — the bridge owns the package identity.
  const { packageId: routePackageId } = useParams<{ packageId: string }>();
  const [phase, setPhase] = useState<Phase>('loading');
  const [denyCode, setDenyCode] = useState('');
  const [payload, setPayload] = useState<OfflineExamPayload | null>(null);
  const [selection, setSelection] = useState<Record<string, string[]>>({});
  /**
   * F3 — the structured drafts for the non-single answer types. The bridge's
   * ONE capture method (captureOfflineAnswer) carries a single optionId per
   * call, so until the per-type sync protocol lands (workstream F4) these maps
   * are the page's complete structured record:
   *  - MultipleSelect: the full checked set ALSO lives in `selection` (the
   *    row renders it); the bridge records its FIRST element as the pending
   *    answer.
   *  - Essay: the free-text draft (free text cannot ride an optionId field).
   *  - وصل (Matching): the promptId → targetId pairing maps (the bridge
   *    records the first selected target).
   * Nothing is faked into the encrypted store — the drafts above stay in this
   * page state and per-type sync grading lands with F4.
   */
  const [essayDrafts, setEssayDrafts] = useState<Record<string, string>>({});
  const [matchingPairs, setMatchingPairs] = useState<Record<string, Record<string, string>>>({});
  const [matchingMultiPairs, setMatchingMultiPairs] = useState<Record<string, Record<string, string[]>>>({});
  const [showSubmitConfirm, setShowSubmitConfirm] = useState(false);
  const [syncPhase, setSyncPhase] = useState<SyncPhase>('idle');
  const [resultMessage, setResultMessage] = useState<string | null>(null);
  /** Per-question Date.now() accumulator — think-time since the last answer/reset. */
  const questionStartedAt = useRef<Record<string, number>>({});
  const syncTimer = useRef<number | null>(null);

  // ---- Phase machine: poll the bridge for the decrypted payload. ----
  useEffect(() => {
    if (phase !== 'loading') return;
    if (!isOfflineExamBridgeActive()) {
      setPhase('browser');
      return;
    }
    const startedAt = Date.now();
    let settled = false;
    const tick = () => {
      if (settled) return;
      const result = getOfflineExamPayload();
      if (result === null) {
        // Throwing bridge or malformed JSON — fail closed to the honest error.
        settled = true;
        setDenyCode('');
        setPhase('denied');
        return;
      }
      if (result.phase === 'loading') {
        if (Date.now() - startedAt > PAYLOAD_TIMEOUT_MS) {
          settled = true;
          setPhase('timeout');
        }
        return;
      }
      if (result.phase === 'denied') {
        settled = true;
        setDenyCode(result.code);
        setPhase('denied');
        return;
      }
      settled = true;
      const { payload: ready } = result;
      // Restore the encrypted store's pending answers into the selection map.
      setSelection(
        Object.fromEntries(ready.pendingAnswers.map((answer) => [answer.questionId, [answer.selectedOptionId]])),
      );
      const now = Date.now();
      questionStartedAt.current = Object.fromEntries(ready.questions.map((question) => [question.id, now]));
      setPayload(ready);
      setPhase('ready');
    };
    tick(); // first check without waiting a full interval
    const timer = window.setInterval(tick, PAYLOAD_POLL_MS);
    return () => {
      settled = true;
      window.clearInterval(timer);
    };
  }, [phase]);

  // Clear any live sync poll on unmount.
  useEffect(() => () => {
    if (syncTimer.current != null) window.clearInterval(syncTimer.current);
  }, []);

  // F3 — per-type answered counting: an option set, a non-empty essay draft or
  // any وصل pairing each count as answered (the وصل semantics mirror the online
  // ExamPage: any saved pair = answered).
  const answeredCount = useMemo(() => {
    if (!payload) return 0;
    let count = 0;
    for (const question of payload.questions) {
      if (isMatchingType(question.type)) {
        const hasPairs = question.matching?.allowMultiMap
          ? Object.values(matchingMultiPairs[question.id] ?? {}).some((targets) => targets.length > 0)
          : Object.keys(matchingPairs[question.id] ?? {}).length > 0;
        if (hasPairs) count++;
      } else if (question.type.toLowerCase() === 'essay') {
        if ((essayDrafts[question.id] ?? '').trim().length > 0) count++;
      } else if ((selection[question.id] ?? []).length > 0) {
        count++;
      }
    }
    return count;
  }, [payload, selection, essayDrafts, matchingPairs, matchingMultiPairs]);
  const total = payload?.questions.length ?? 0;

  /** Think-time since this question's last captured answer (floored + bridge-capped). */
  const takeDurationSeconds = useCallback((questionId: string) => {
    const startedAt = questionStartedAt.current[questionId] ?? Date.now();
    const durationSeconds = Math.min(
      OFFLINE_EXAM_MAX_DURATION_SECONDS,
      Math.max(0, Math.floor((Date.now() - startedAt) / 1000)),
    );
    questionStartedAt.current[questionId] = Date.now();
    return durationSeconds;
  }, []);

  /** Records one single-optionId capture; false → the caller reverts + toasts. */
  const recordCapture = useCallback(
    (questionId: string, optionId: string) =>
      captureOfflineAnswer(questionId, optionId, takeDurationSeconds(questionId)) === 'recorded',
    [takeDurationSeconds],
  );

  // ---- Selection: optimistic set + synchronous native capture (deny → revert). ----
  const handleSelect = useCallback(
    (question: OfflineExamQuestionPayload, optionId: string) => {
      const previous = selection[question.id] ?? [];
      // MultipleSelect TOGGLES inside the set (the full set renders as checked
      // checkboxes); every other choice type replaces the set (single answer).
      const next = question.type === 'MultipleSelect'
        ? (previous.includes(optionId) ? previous.filter((id) => id !== optionId) : [...previous, optionId])
        : [optionId];
      setSelection((prev) => ({ ...prev, [question.id]: next }));
      // The bridge's capture contract takes ONE optionId per call: the FIRST
      // element of the current set records the pending answer (the structured
      // set itself stays in `selection` — per-type sync grading lands with F4).
      // An emptied set has nothing to record — the bridge exposes no clear
      // method, so the last captured answer stays in the encrypted store.
      const capturedOptionId = next[0];
      if (!capturedOptionId) return;
      if (!recordCapture(question.id, capturedOptionId)) {
        toast.error(CAPTURE_DENY_MESSAGE);
        setSelection((prev) => ({ ...prev, [question.id]: previous }));
      }
    },
    [selection, recordCapture],
  );

  // ---- Essay: the structured free-text draft (the row's essayDraft surface). ----
  // Free text cannot ride the single-optionId capture method (an id is capped
  // at 256 chars and is not prose); the draft stays in this page state until
  // the per-type sync protocol (F4) carries it — no fake capture is recorded.
  const handleEssayChange = useCallback((questionId: string, value: string) => {
    setEssayDrafts((prev) => ({ ...prev, [questionId]: value }));
  }, []);

  // ---- وصل pairing: optimistic map + capture of the first selected target. ----
  const handleMatchingPairsChange = useCallback(
    (question: OfflineExamQuestionPayload, pairs: Record<string, string>) => {
      const previous = matchingPairs[question.id] ?? {};
      setMatchingPairs((prev) => ({ ...prev, [question.id]: pairs }));
      // Same single-optionId bridge contract: the FIRST selected target records
      // the answer event; the full structured pairing stays in the map above.
      const firstTargetId = Object.values(pairs)[0];
      if (!firstTargetId) return;
      if (!recordCapture(question.id, firstTargetId)) {
        toast.error(CAPTURE_DENY_MESSAGE);
        setMatchingPairs((prev) => ({ ...prev, [question.id]: previous }));
      }
    },
    [matchingPairs, recordCapture],
  );

  // ---- وصل multi-map pairing: promptId → the selected target set. ----
  const handleMatchingMultiPairsChange = useCallback(
    (question: OfflineExamQuestionPayload, multi: Record<string, string[]>) => {
      const previous = matchingMultiPairs[question.id] ?? {};
      setMatchingMultiPairs((prev) => ({ ...prev, [question.id]: multi }));
      const firstTargetId = Object.values(multi).flat()[0];
      if (!firstTargetId) return;
      if (!recordCapture(question.id, firstTargetId)) {
        toast.error(CAPTURE_DENY_MESSAGE);
        setMatchingMultiPairs((prev) => ({ ...prev, [question.id]: previous }));
      }
    },
    [matchingMultiPairs, recordCapture],
  );

  /**
   * Per-row answered gate for the SHARED row. Single-choice types keep today's
   * behavior (the row locks after the first captured answer). MultipleSelect,
   * Essay and وصل rows stay interactive while their structured drafts grow —
   * the row's `answered` flag disables its controls, which would make
   * multi-answer capture impossible after the first toggle/keystroke/pair.
   * (The header's answered count is computed per-type above, not from this.)
   */
  const isRowAnswered = useCallback(
    (question: OfflineExamQuestionPayload) => {
      if (question.type === 'MultipleSelect' || isMatchingType(question.type) || question.type.toLowerCase() === 'essay') {
        return false;
      }
      return (selection[question.id] ?? []).length > 0;
    },
    [selection],
  );

  // ---- Submit: confirm dialog → enqueue sync → poll the disposition. ----
  const submit = useCallback(() => {
    if (syncPhase === 'submitting') return;
    setShowSubmitConfirm(false);
    const code = submitOfflineExam();
    if (code !== 'submitting') {
      toast.error(SYNC_FALLBACK_MESSAGE);
      setResultMessage(SYNC_FALLBACK_MESSAGE);
      setSyncPhase('done');
      return;
    }
    setSyncPhase('submitting');
    setResultMessage(null);
    const startedAt = Date.now();
    const finish = (status: string) => {
      const message = OFFLINE_EXAM_SYNC_MESSAGES[status] ?? SYNC_FALLBACK_MESSAGE;
      if (SYNC_SUCCESS_CODES.has(status)) toast.success(message);
      else toast.error(message);
      setResultMessage(message);
      setSyncPhase('done');
    };
    const timer = window.setInterval(() => {
      const status = getOfflineExamSyncStatus();
      if (status == null || status === 'idle' || status === 'submitting') {
        if (Date.now() - startedAt > SYNC_TIMEOUT_MS) {
          window.clearInterval(timer);
          if (syncTimer.current === timer) syncTimer.current = null;
          finish('timeout');
        }
        return;
      }
      window.clearInterval(timer);
      if (syncTimer.current === timer) syncTimer.current = null;
      finish(status);
    }, SYNC_POLL_MS);
    syncTimer.current = timer;
  }, [syncPhase]);

  // ---- Screens ----
  if (phase === 'loading') {
    return (
      <main dir="rtl" data-testid="offline-exam-root" className="max-w-[880px] mx-auto px-4 py-6">
        <div data-testid="offline-exam-loading" className="flex flex-col items-center justify-center py-20">
          <Loader2 className="w-8 h-8 animate-spin text-[var(--c-primary-700)] mb-3" aria-hidden="true" />
          <p className="text-sm text-[var(--c-text-muted)]">جارٍ التحقق من الحزمة المحمية…</p>
          <span className="sr-only" lang="en">{routePackageId ?? ''}</span>
        </div>
      </main>
    );
  }

  if (phase === 'browser') {
    return (
      <main dir="rtl" data-testid="offline-exam-root" className="max-w-[880px] mx-auto px-4 py-6">
        <div data-testid="offline-exam-browser" className="max-w-lg mx-auto mt-12 rounded-2xl border border-[var(--c-border)] bg-[var(--c-surface)] p-7 text-center shadow-md">
          <CloudOff className="w-10 h-10 mx-auto mb-3 text-[var(--c-text-faint)]" aria-hidden="true" />
          <h2 className="font-bold text-lg mb-2 text-[var(--c-text)]">امتحان دون اتصال غير متاح</h2>
          <p className="text-sm leading-relaxed text-[var(--c-text-muted)]">{BROWSER_MESSAGE}</p>
        </div>
      </main>
    );
  }

  if (phase === 'denied' || phase === 'timeout') {
    const denyMessage = phase === 'timeout' ? DEFAULT_DENY_MESSAGE : DENY_MESSAGES[denyCode] ?? DEFAULT_DENY_MESSAGE;
    return (
      <main dir="rtl" data-testid="offline-exam-root" className="max-w-[880px] mx-auto px-4 py-6">
        <div data-testid="offline-exam-denied" className="max-w-lg mx-auto mt-12 rounded-2xl border border-[var(--c-danger-200)] bg-[var(--c-surface)] p-7 text-center shadow-md" role="alert">
          <XCircle className="w-9 h-9 mx-auto mb-3 text-[var(--c-danger-500)]" aria-hidden="true" />
          <h2 className="font-bold text-lg mb-2 text-[var(--c-text)]">تعذّر فتح الامتحان</h2>
          <p className="text-sm leading-relaxed text-[var(--c-text-muted)] mb-5">{denyMessage}</p>
        </div>
      </main>
    );
  }

  if (!payload || payload.questions.length === 0) return null;

  const rowData = (question: OfflineExamQuestionPayload, index: number): QuestionRowData => ({
    id: question.id,
    // «السؤال N من M» rides every row header (the shared row renders it), while
    // the page header carries the answered count + the package expiry window.
    number: index + 1,
    // The shared row renders the PLAIN text (it exposes no rich-text prop);
    // textHtml/explanationHtml stay wrapper-parsed for contract parity only.
    text: question.text,
    type: question.type,
    paragraphTag: question.paragraphTag ?? null,
    options: question.options.map((option) => ({
      id: option.id,
      letter: option.letter,
      text: option.text,
      imageUrl: option.imageUrl ?? null,
    })),
    images: (question.images ?? []).map((image) => ({
      id: image.id,
      imageUrl: image.imageUrl,
      altText: image.altText ?? null,
    })),
    matching: question.matching ?? null,
  });

  return (
    <main dir="rtl" data-testid="offline-exam-root" className="max-w-[880px] mx-auto px-4 py-6 space-y-4">
      {/* Exam-phase chrome (mirrors ExamPage's header bar + progress meter). */}
      <div
        className="flex flex-wrap items-center justify-between gap-4 p-4 rounded-2xl border backdrop-blur-xl"
        style={{ background: 'var(--c-glass)', borderColor: 'var(--c-border-glass)' }}
      >
        <div className="flex-1">
          <h2 className="text-sm font-bold text-[var(--c-text)]">امتحان دون اتصال</h2>
          <div className="text-xs text-[var(--c-text-muted)] mt-0.5">
            مجاب: <span className="font-bold text-[var(--c-primary-700)]" lang="en">{answeredCount}</span> من <span lang="en">{total}</span>
          </div>
        </div>
        <div
          className="flex items-center gap-2 px-4 py-2 rounded-xl bg-[var(--c-primary-50)] text-[var(--c-primary-700)] font-bold text-sm"
          aria-label="نافذة صلاحية الحزمة"
        >
          <Clock className="w-4 h-4" aria-hidden="true" />
          صالحة حتى: {formatDate(payload.expiresAt)}
        </div>
      </div>
      <div
        className="h-1.5 bg-[var(--c-neutral-200)] rounded-full overflow-hidden"
        role="progressbar"
        aria-valuemin={0}
        aria-valuemax={total}
        aria-valuenow={answeredCount}
        aria-label="تقدم الاختبار"
      >
        <motion.div
          className="h-full rounded-full"
          style={{ background: 'var(--grad-primary)' }}
          animate={{ width: `${(answeredCount / Math.max(1, total)) * 100}%` }}
          transition={{ duration: 0.3 }}
        />
      </div>

      {/* Sync result banner (inline, honest per disposition). */}
      {resultMessage && (
        <div
          role="status"
          data-testid="offline-exam-result"
          className="rounded-2xl border border-[var(--c-border)] bg-[var(--c-surface)] p-4 text-center text-sm font-bold text-[var(--c-text)] shadow-sm"
        >
          {resultMessage}
        </div>
      )}
      {syncPhase === 'submitting' && (
        <div className="flex items-center justify-center gap-2 text-sm text-[var(--c-text-muted)]" role="status">
          <Loader2 className="w-4 h-4 animate-spin" aria-hidden="true" />
          جارٍ فحص حالة الإبطال ثم المزامنة…
        </div>
      )}

      {/* The question LIST — the exact shared QuestionRow the online exam renders. */}
      <div
        className="rounded-2xl border border-[var(--c-border)] bg-[var(--c-surface)] px-4 py-1 shadow-md sm:px-6"
        data-testid="offline-exam-list"
      >
        {payload.questions.map((question, index) => (
          <Fragment key={question.id}>
            {/* NOTE: the row's essay capture rides essayDraft/onEssayChange (its
                controlled textarea surface). Its onConfirm button is practice-only
                UI («التصحيح فوري — إجابتك تُحفظ على الخادم») — that immediate
                server-grading claim is never true offline, so it stays unwired. */}
            <QuestionRow
              testIdPrefix="offline-exam"
              question={rowData(question, index)}
              index={index}
              total={total}
              isAnswered={isRowAnswered(question)}
              selected={selection[question.id] ?? []}
              onSelect={(optionId) => handleSelect(question, optionId)}
              essayDraft={essayDrafts[question.id] ?? ''}
              onEssayChange={(value) => handleEssayChange(question.id, value)}
              matchingPairs={matchingPairs[question.id] ?? {}}
              onMatchingPairsChange={(pairs) => handleMatchingPairsChange(question, pairs)}
              matchingMultiPairs={matchingMultiPairs[question.id] ?? {}}
              onMatchingMultiPairsChange={(multi) => handleMatchingMultiPairsChange(question, multi)}
            />
            {/* F3 — honest per-question note: the server OMITTED images it could
                not inline (unfetchable/oversized); the question itself stays valid. */}
            {(question.omittedImageCount ?? 0) > 0 && (
              <p
                role="note"
                data-testid={`offline-exam-omitted-images-${question.id}`}
                className="flex items-center gap-1.5 pb-3 text-xs text-[var(--cms-text-muted)]"
              >
                <ImageOff className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
                بعض الصور غير متاحة دون اتصال
              </p>
            )}
            {/* F3 — the post-submit explanation reveal. The shared row's feedback
                prop cannot carry it (its banner claims immediate server grading,
                which never happens offline), so a collapsed <details> below the
                row reveals the plain explanation + reference once the exam's
                sync settles. Correct answers NEVER ship in the payload. */}
            {syncPhase === 'done' && (question.explanation || question.reference) && (
              <details
                data-testid={`offline-exam-explanation-${question.id}`}
                className="mb-3 rounded-xl border border-[var(--cms-line)] p-3.5"
              >
                <summary className="flex cursor-pointer items-center gap-1.5 text-xs font-bold text-[var(--cms-teal-800)]">
                  <BookOpen className="h-3.5 w-3.5" aria-hidden="true" /> الشرح
                </summary>
                {question.explanation && (
                  <p className="mt-2 whitespace-pre-wrap text-sm leading-relaxed text-[var(--cms-text-soft)]">
                    {question.explanation}
                  </p>
                )}
                {question.reference && (
                  <p className="mt-2 text-xs text-[var(--cms-text-muted)]">المرجع: {question.reference}</p>
                )}
              </details>
            )}
          </Fragment>
        ))}
      </div>

      {/* Submit CTA — sticky under the list; the exam stays browsable after submit. */}
      <div className="sticky bottom-4 z-10 flex justify-center">
        <button
          type="button"
          onClick={() => setShowSubmitConfirm(true)}
          disabled={syncPhase === 'submitting'}
          data-testid="offline-exam-submit"
          className="press flex min-h-11 items-center gap-1.5 px-5 py-2.5 rounded-[10px] font-bold text-sm text-white transition-all disabled:opacity-60 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[var(--c-primary-700)]"
          style={{ background: 'var(--grad-success)', boxShadow: '0 4px 12px rgba(0,200,83,0.25)' }}
        >
          <Flag className="w-4 h-4" aria-hidden="true" />
          تسليم الاختبار
        </button>
      </div>

      <CenteredDialog
        open={showSubmitConfirm}
        onOpenChange={setShowSubmitConfirm}
        title="تأكيد التسليم"
        testId="offline-exam-submit-confirm"
      >
        <div className="w-12 h-12 rounded-xl flex items-center justify-center mb-4 mx-auto" style={{ background: 'rgba(255,179,0,0.10)' }}>
          <AlertTriangle className="w-6 h-6 text-[var(--c-warning-500)]" aria-hidden="true" />
        </div>
        <p className="text-sm text-[var(--c-text-muted)] text-center mb-1">
          أجبت على <strong className="text-[var(--c-text)]" lang="en">{answeredCount}</strong> من <strong className="text-[var(--c-text)]" lang="en">{total}</strong> سؤال.
        </p>
        {answeredCount < total && (
          <p className="text-xs text-[var(--c-danger-500)] text-center mb-4">
            هناك <span lang="en">{total - answeredCount}</span> سؤال غير مجاب.
          </p>
        )}
        <p className="text-xs text-[var(--c-text-muted)] text-center mb-2">
          تُزامَن الإجابات المشفّرة مع الخادم عند الاتصال — تبقى محفوظة محلياً إن تعذّر ذلك.
        </p>
        <div className="flex gap-2 justify-center mt-4">
          <button
            type="button"
            onClick={() => setShowSubmitConfirm(false)}
            className="press min-h-11 px-5 rounded-[10px] text-sm font-semibold text-[var(--c-text-muted)] hover:bg-[var(--c-neutral-100)] transition-colors"
          >
            متابعة الحل
          </button>
          <button
            type="button"
            onClick={() => submit()}
            data-testid="offline-exam-submit-final"
            className="press min-h-11 px-5 rounded-[10px] text-sm font-bold text-white bg-[var(--c-success-500)] hover:bg-[var(--c-success-600)] transition-colors"
          >
            تسليم نهائي
          </button>
        </div>
      </CenteredDialog>
    </main>
  );
}
