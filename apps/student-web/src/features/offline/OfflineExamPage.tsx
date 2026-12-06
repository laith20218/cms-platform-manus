import { Fragment, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useParams } from 'react-router-dom';
import { motion } from 'framer-motion';
import { toast } from 'sonner';
import { AlertTriangle, BookOpen, CheckCircle2, Clock, CloudOff, Flag, ImageOff, Loader2, XCircle } from 'lucide-react';
import { QuestionRow, type QuestionRowData } from '@/components/QuestionRow';
import { isMatchingType } from '@/features/questions/services/matching';
// W1b — the Ordering type probe (the ordered capture itself rides the bridge wrapper).
import { isOrderingType } from '@/features/questions/services/ordering';
// D-24 parity — the submit confirm rides the shared Radix CenteredDialog
// (focus-trapped + ESC), exactly like the online ExamPage.
import { CenteredDialog } from '@/components/ui/Overlays';
import {
  captureOfflineAnswer,
  captureOfflineStructuredAnswer,
  getOfflineExamPayload,
  getOfflineExamSyncAck,
  getOfflineExamSyncStatus,
  isOfflineExamBridgeActive,
  OFFLINE_EXAM_MAX_DURATION_SECONDS,
  OFFLINE_EXAM_SYNC_MESSAGES,
  submitOfflineExam,
  type OfflineExamAnswerAck,
  type OfflineExamPayload,
  type OfflineExamQuestionPayload,
  type OfflineStructuredAnswerPayload,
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
 *  - 'ready'    → the exam: pendingAnswers restore the per-type draft maps,
 *                 every capture rides the F4 structured contract (single /
 *                 set / pairs / essay / W1b ordered sequence — latest-wins,
 *                 never a duplicate), submit enqueues the package sync, polls
 *                 its status, then surfaces the PER-ANSWER acknowledgments
 *                 (accepted / rejected + reason).
 *  - 'browser'  → no bridge: this page works only inside the Android exam
 *                 webview after downloading a question package.
 *
 * Memory only: NOTHING is written to localStorage/sessionStorage — answers
 * live in the encrypted native store, restored via pendingAnswers.
 *
 * F4 (2026-12) — on an OLDER build (a bridge without the structured methods)
 * every capture degrades to the legacy single-option path: MultipleSelect
 * records its first element, وصل its first target, essays stay page-state
 * drafts — the same honest pre-F4 behavior, never a fake capture.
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
  denied_clock: 'تعذّر التحقق من نافذة صلاحية الحزمة (الوقت غير الموثوق).',
  unsupported_version: 'إصدار حزمة غير مدعوم — حدّث التطبيق.',
  absent: 'لا توجد حزمة محفوظة بهذا المعرف.',
};

const DEFAULT_DENY_MESSAGE = 'تعذر فتح الامتحان دون اتصال.';
const BROWSER_MESSAGE = 'هذه الصفحة تعمل داخل تطبيق أندرويد فقط بعد تحميل حزمة أسئلة.';
const CAPTURE_DENY_MESSAGE = 'تعذر حفظ الإجابة لأن الحزمة لم تعد صالحة.';
const SYNC_FALLBACK_MESSAGE = 'تعذّر تأكيد حالة المزامنة؛ بقيت الإجابات المحلية محفوظة.';
const SYNC_SUCCESS_CODES = new Set(['synced', 'no_pending_answers']);
/** F4 — per-answer acknowledgment strings (Arabic, the page's banner patterns). */
const ACK_ACCEPTED_MESSAGE = 'تم قبول الإجابة ومزامنتها.';
const ACK_REJECTED_PREFIX = 'لم تُقبل الإجابة: ';
const ACK_REJECTED_RETRY_NOTE = '؛ بقيت محفوظة محلياً ويمكن إعادة المزامنة.';
/** F4 — the essay capture debounce: one write per settled draft, never per keystroke. */
const ESSAY_CAPTURE_DEBOUNCE_MS = 1_200;

/** F4 — flattens a promptId → targetId pairing map into the structured pairs payload. */
function pairsFromMap(map: Record<string, string>): Array<{ promptId: string; targetId: string }> | null {
  const pairs = Object.entries(map)
    .filter(([, targetId]) => Boolean(targetId))
    .map(([promptId, targetId]) => ({ promptId, targetId }));
  return pairs.length > 0 ? pairs : null;
}

/**
 * F3 — the offline server contract grades MultipleSelect, Clinical, ImageBased
 * and Interactive by OPTION-SET equality (`OfflineHandlers.GradeAnswer`
 * accepts `selectedOptionIds` ONLY for these four types; a single-option shape is
 * rejected with "هذا النوع من الأسئلة يقبل مجموعة خيارات فقط"). The web player
 * must therefore capture TOGGLED SETS for all four — exactly like the Android
 * native fallback — or every answer for the three non-MultipleSelect types is
 * silently unanswerable (captured single, then rejected at sync). Mcq/TrueFalse
 * stay single-choice (their server branch requires exactly one option).
 *
 * W1b (owner decision A) — Ordering LEFT this set: the student's SEQUENCE is
 * the answer, so an Ordering row captures the ordered shape
 * ({"orderedOptionIds":[…]}) instead of a set, and the row renders the numbered
 * arrangement board instead of checkboxes (same items in a different order are
 * graded DIFFERENTLY — set equality would erase exactly that).
 */
const SET_ANSWER_TYPES = new Set(['multipleselect', 'clinical', 'imagebased', 'interactive']);
function isSetAnswerType(type: string): boolean {
  return SET_ANSWER_TYPES.has(type.trim().toLowerCase());
}

export default function OfflineExamPage() {
  // The route param is display/context only — the bridge owns the package identity.
  const { packageId: routePackageId } = useParams<{ packageId: string }>();
  const [phase, setPhase] = useState<Phase>('loading');
  const [denyCode, setDenyCode] = useState('');
  const [payload, setPayload] = useState<OfflineExamPayload | null>(null);
  const [selection, setSelection] = useState<Record<string, string[]>>({});
  /**
   * The structured drafts for the non-single answer types — the page's live
   * state the shared row renders (and restores from the encrypted store):
   *  - MultipleSelect: the full checked set ALSO lives in `selection`;
   *  - Essay: the free-text draft (F4: persisted through the structured
   *    capture once it settles — one write per settled draft);
   *  - وصل (Matching): the promptId → targetId pairing maps (F4: every map
   *    change captures the full pairing as the structured pairs payload);
   *  - Ordering (W1b): the student's arrangement per question — every move
   *    captures the FULL sequence as the structured order payload (the exact
   *    order is the answer; latest-wins, mirroring the set capture).
   * F4 — every draft captures through the per-type structured contract;
   * only an older bridge build degrades to the legacy single-option capture.
   */
  const [essayDrafts, setEssayDrafts] = useState<Record<string, string>>({});
  const [matchingPairs, setMatchingPairs] = useState<Record<string, Record<string, string>>>({});
  const [matchingMultiPairs, setMatchingMultiPairs] = useState<Record<string, Record<string, string[]>>>({});
  const [orderings, setOrderings] = useState<Record<string, string[]>>({});
  const [showSubmitConfirm, setShowSubmitConfirm] = useState(false);
  const [syncPhase, setSyncPhase] = useState<SyncPhase>('idle');
  const [resultMessage, setResultMessage] = useState<string | null>(null);
  /**
   * F4 — the per-answer acknowledgments of the last sync (mapped per question:
   * a question is accepted only when EVERY entry for it was accepted; a
   * rejection carries the server's localized reason). Null until the last sync
   * produced acknowledgments (an older build / network failure).
   */
  const [answerAcks, setAnswerAcks] = useState<Record<string, OfflineExamAnswerAck> | null>(null);
  /** Per-question Date.now() accumulator — think-time since the last answer/reset. */
  const questionStartedAt = useRef<Record<string, number>>({});
  const syncTimer = useRef<number | null>(null);
  /** F4 — one pending debounce timer per essay question (a settled draft = one write). */
  const essayTimers = useRef<Record<string, number>>({});

  // Clear any live sync poll + essay debounce on unmount.
  useEffect(() => {
    const timers = essayTimers.current;
    return () => {
      if (syncTimer.current != null) window.clearInterval(syncTimer.current);
      Object.values(timers).forEach((timer) => window.clearTimeout(timer));
    };
  }, []);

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
      // F4 — restore the encrypted store's pending answers into their per-type
      // draft maps (single selection, option set, وصل pairing, essay text,
      // W1b ordered sequence).
      const restoredSelection: Record<string, string[]> = {};
      const restoredEssays: Record<string, string> = {};
      const restoredPairs: Record<string, Record<string, string>> = {};
      const restoredMultiPairs: Record<string, Record<string, string[]>> = {};
      const restoredOrderings: Record<string, string[]> = {};
      const multiMapQuestions = new Set(
        ready.questions
          .filter((question) => question.matching?.allowMultiMap === true)
          .map((question) => question.id),
      );
      for (const answer of ready.pendingAnswers) {
        if (answer.selectedOptionId) {
          restoredSelection[answer.questionId] = [answer.selectedOptionId];
        } else if (answer.selectedOptionIds?.length) {
          restoredSelection[answer.questionId] = answer.selectedOptionIds;
        }
        if (answer.matchingPairs?.length) {
          const pairMap: Record<string, string> = {};
          const multiMap: Record<string, string[]> = {};
          for (const pair of answer.matchingPairs) {
            pairMap[pair.promptId] = pair.targetId;
            if (multiMapQuestions.has(answer.questionId)) {
              multiMap[pair.promptId] = [pair.targetId];
            }
          }
          if (multiMapQuestions.has(answer.questionId)) {
            restoredMultiPairs[answer.questionId] = multiMap;
          } else {
            restoredPairs[answer.questionId] = pairMap;
          }
        }
        if (answer.essayText) {
          restoredEssays[answer.questionId] = answer.essayText;
        }
        // W1b — an Ordering draft restores as the student's exact sequence; the
        // arrangement renders verbatim (never the deterministic shuffle).
        if (answer.orderedOptionIds?.length) {
          restoredOrderings[answer.questionId] = answer.orderedOptionIds;
        }
      }
      setSelection(restoredSelection);
      setEssayDrafts(restoredEssays);
      setMatchingPairs(restoredPairs);
      setMatchingMultiPairs(restoredMultiPairs);
      setOrderings(restoredOrderings);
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

  // F3 — per-type answered counting: an option set, a non-empty essay draft,
  // any وصل pairing or a captured W1b arrangement each count as answered (the
  // وصل semantics mirror the online ExamPage: any saved pair = answered).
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
      } else if (isOrderingType(question.type)) {
        // W1b — a captured arrangement (≥1 move) counts; the seeded shuffle
        // display alone is NOT an answer.
        if ((orderings[question.id] ?? []).length > 0) count++;
      } else if ((selection[question.id] ?? []).length > 0) {
        count++;
      }
    }
    return count;
  }, [payload, selection, essayDrafts, matchingPairs, matchingMultiPairs, orderings]);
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

  /** Legacy single-optionId capture (an older bridge build); false → revert + toast. */
  const recordCapture = useCallback(
    (questionId: string, optionId: string) =>
      captureOfflineAnswer(questionId, optionId, takeDurationSeconds(questionId)) === 'recorded',
    [takeDurationSeconds],
  );

  /**
   * One single-option capture with the F4 structured contract first; null (an
   * older bridge build without the method) falls back to the legacy path.
   */
  const captureSingleChoice = useCallback(
    (questionId: string, optionId: string) => {
      const structured = captureOfflineStructuredAnswer(questionId, { kind: 'single', optionId }, takeDurationSeconds(questionId));
      if (structured === null) return recordCapture(questionId, optionId);
      return structured === 'recorded';
    },
    [recordCapture, takeDurationSeconds],
  );

  /**
   * F4 — one structured capture with the honest pre-F4 degradation: when the
   * bridge build lacks the structured method (null), the legacy single-option
   * capture records the fallback element (the first option / first target); a
   * shape the legacy method cannot carry (an essay, an emptied set) simply
   * stays a page-state draft — never a fake capture.
   */
  const captureStructuredWithLegacyFallback = useCallback(
    (questionId: string, structured: OfflineStructuredAnswerPayload, legacyOptionId: string | undefined) => {
      const code = captureOfflineStructuredAnswer(questionId, structured, takeDurationSeconds(questionId));
      if (code === null) {
        if (!legacyOptionId) return true; // cannot ride the legacy method — the draft stays page-state
        return recordCapture(questionId, legacyOptionId);
      }
      return code === 'recorded';
    },
    [recordCapture, takeDurationSeconds],
  );

  // ---- Selection: optimistic set + synchronous native capture (deny → revert). ----
  const handleSelect = useCallback(
    (question: OfflineExamQuestionPayload, optionId: string) => {
      const previous = selection[question.id] ?? [];
      // F3 — every set-graded type (MultipleSelect + Ordering/Clinical/
      // ImageBased/Interactive) TOGGLES inside the set (the full set renders as
      // checked checkboxes); the single-choice types replace the set. The set
      // types ride the structured SET capture (exact set-equality grading); a
      // single-choice captures its one option. An emptied set has nothing to
      // record — the last captured answer honestly stays pending.
      const isMulti = isSetAnswerType(question.type);
      const next = isMulti
        ? (previous.includes(optionId) ? previous.filter((id) => id !== optionId) : [...previous, optionId])
        : [optionId];
      setSelection((prev) => ({ ...prev, [question.id]: next }));
      // F4 — set types capture the FULL checked set (exact set-equality
      // grading); a single-choice captures its one option. An emptied set has
      // nothing to record — the last captured answer honestly stays pending.
      if (isMulti) {
        if (next.length === 0) return;
        if (!captureStructuredWithLegacyFallback(question.id, { kind: 'set', optionIds: next }, next[0])) {
          toast.error(CAPTURE_DENY_MESSAGE);
          setSelection((prev) => ({ ...prev, [question.id]: previous }));
        }
        return;
      }
      if (!captureSingleChoice(question.id, optionId)) {
        toast.error(CAPTURE_DENY_MESSAGE);
        setSelection((prev) => ({ ...prev, [question.id]: previous }));
      }
    },
    [selection, captureStructuredWithLegacyFallback, captureSingleChoice],
  );

  // ---- Essay: the debounced structured free-text draft (the row's essayDraft surface). ----
  // F4 — once the draft settles (no keystroke for the debounce window, or the
  // submit click flushing it), the full text rides the structured capture; a
  // blank draft is simply not re-captured. On an older build the structured
  // capture returns null and the draft stays in this page state (pre-F4 behavior).
  const handleEssayChange = useCallback((questionId: string, value: string) => {
    setEssayDrafts((prev) => ({ ...prev, [questionId]: value }));
    window.clearTimeout(essayTimers.current[questionId]);
    essayTimers.current[questionId] = window.setTimeout(() => {
      const text = value.trim();
      if (!text) return; // a blank draft is not re-captured
      const captured = captureOfflineStructuredAnswer(questionId, { kind: 'essay', text }, 0);
      if (captured === 'denied' || captured === 'invalid_args') {
        toast.error(CAPTURE_DENY_MESSAGE);
      }
    }, ESSAY_CAPTURE_DEBOUNCE_MS);
  }, []);

  /** Flushes an essay draft immediately (before submit). */
  const flushEssayDraft = useCallback((questionId: string) => {
    window.clearTimeout(essayTimers.current[questionId]);
    const text = (essayDrafts[questionId] ?? '').trim();
    if (!text) return;
    captureOfflineStructuredAnswer(questionId, { kind: 'essay', text }, 0);
  }, [essayDrafts]);

  // ---- وصل pairing: optimistic map + capture of the FULL pairing. ----
  const handleMatchingPairsChange = useCallback(
    (question: OfflineExamQuestionPayload, pairs: Record<string, string>) => {
      const previous = matchingPairs[question.id] ?? {};
      setMatchingPairs((prev) => ({ ...prev, [question.id]: pairs }));
      const structured = pairsFromMap(pairs);
      if (!structured) return; // no pairing yet — the last captured draft honestly stays pending
      const firstTargetId = structured[0]?.targetId;
      if (!captureStructuredWithLegacyFallback(question.id, { kind: 'pairs', pairs: structured }, firstTargetId)) {
        toast.error(CAPTURE_DENY_MESSAGE);
        setMatchingPairs((prev) => ({ ...prev, [question.id]: previous }));
      }
    },
    [matchingPairs, captureStructuredWithLegacyFallback],
  );

  // ---- وصل multi-map pairing: promptId → the selected target set. ----
  const handleMatchingMultiPairsChange = useCallback(
    (question: OfflineExamQuestionPayload, multi: Record<string, string[]>) => {
      const previous = matchingMultiPairs[question.id] ?? {};
      setMatchingMultiPairs((prev) => ({ ...prev, [question.id]: multi }));
      // Flatten EVERY prompt's target set into the pairs payload — a prompt may
      // legitimately pair with several targets (allowMultiMap set-equality grading).
      const structured: Array<{ promptId: string; targetId: string }> = [];
      for (const [promptId, targets] of Object.entries(multi)) {
        for (const targetId of targets) structured.push({ promptId, targetId });
      }
      if (structured.length === 0) return;
      const firstTargetId = structured[0]?.targetId;
      if (!captureStructuredWithLegacyFallback(question.id, { kind: 'pairs', pairs: structured }, firstTargetId)) {
        toast.error(CAPTURE_DENY_MESSAGE);
        setMatchingMultiPairs((prev) => ({ ...prev, [question.id]: previous }));
      }
    },
    [matchingMultiPairs, captureStructuredWithLegacyFallback],
  );

  // ---- W1b Ordering: optimistic arrangement + capture of the FULL sequence. ----
  // Every up/down move captures the student's EXACT sequence as the structured
  // order payload (latest-wins, mirroring the set capture); a deny reverts the
  // move + toasts like handleSelect. On an OLDER bridge build the structured
  // method answers null — the arrangement honestly stays a page-state draft
  // (the essay degradation: the legacy single-option capture cannot carry a
  // sequence, so nothing is faked onto it).
  const handleOrderChange = useCallback(
    (question: OfflineExamQuestionPayload, optionIds: string[]) => {
      const previous = orderings[question.id] ?? [];
      setOrderings((prev) => ({ ...prev, [question.id]: optionIds }));
      const code = captureOfflineStructuredAnswer(question.id, { kind: 'order', optionIds }, takeDurationSeconds(question.id));
      if (code === 'denied' || code === 'invalid_args') {
        toast.error(CAPTURE_DENY_MESSAGE);
        setOrderings((prev) => ({ ...prev, [question.id]: previous }));
      }
    },
    [orderings, takeDurationSeconds],
  );

  /**
   * Per-row answered gate for the SHARED row. Single-choice types keep today's
   * behavior (the row locks after the first captured answer). Set-graded types
   * (F3), Essay, وصل and Ordering (W1b) rows stay interactive while their
   * structured drafts grow — the row's `answered` flag disables its controls,
   * which would make multi-answer capture impossible after the first
   * toggle/keystroke/pair/move. (The header's answered count is computed
   * per-type above, not from this.)
   */
  const isRowAnswered = useCallback(
    (question: OfflineExamQuestionPayload) => {
      if (
        isSetAnswerType(question.type)
        || isMatchingType(question.type)
        || isOrderingType(question.type)
        || question.type.toLowerCase() === 'essay'
      ) {
        return false;
      }
      return (selection[question.id] ?? []).length > 0;
    },
    [selection],
  );

  // ---- Submit: confirm dialog → enqueue sync → poll the disposition + acks. ----
  const submit = useCallback(() => {
    if (syncPhase === 'submitting') return;
    setShowSubmitConfirm(false);
    // F4 — every unsettled essay draft persists BEFORE the sync leaves (the
    // store keeps it pending even if the process dies mid-sync).
    Object.keys(essayDrafts).forEach(flushEssayDraft);
    const code = submitOfflineExam();
    if (code !== 'submitting') {
      toast.error(SYNC_FALLBACK_MESSAGE);
      setResultMessage(SYNC_FALLBACK_MESSAGE);
      setSyncPhase('done');
      return;
    }
    setSyncPhase('submitting');
    setResultMessage(null);
    setAnswerAcks(null);
    const startedAt = Date.now();
    const finish = (status: string) => {
      const message = OFFLINE_EXAM_SYNC_MESSAGES[status] ?? SYNC_FALLBACK_MESSAGE;
      // F4 — the per-answer acknowledgments refine the honest summary: HTTP 2xx
      // ≠ everything synced; only Accepted entries persisted server-side.
      const acks = getOfflineExamSyncAck();
      const ackByQuestion: Record<string, OfflineExamAnswerAck> = {};
      if (acks) {
        for (const ack of acks) {
          const existing = ackByQuestion[ack.questionId];
          // A question with several attempt entries is accepted only when EVERY
          // entry was accepted; a rejection keeps the server's first reason.
          if (existing?.accepted && !ack.accepted) {
            ackByQuestion[ack.questionId] = { ...ack };
          } else if (!existing) {
            ackByQuestion[ack.questionId] = ack;
          }
        }
        const acceptedCount = Object.values(ackByQuestion).filter((ack) => ack.accepted).length;
        const rejectedCount = Object.values(ackByQuestion).length - acceptedCount;
        if (acceptedCount > 0 || rejectedCount > 0) {
          const summary = `${message} (قُبلت ${acceptedCount} ورُفضت ${rejectedCount})`;
          if (rejectedCount === 0) toast.success(message);
          else toast.warning(summary);
          setResultMessage(summary);
          setAnswerAcks(ackByQuestion);
          setSyncPhase('done');
          return;
        }
      }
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
  }, [syncPhase, essayDrafts, flushEssayDraft]);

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

  // F3 — the package-level incompleteness aggregate: the sum of every
  // question's omittedImageCount (question AND option images the server
  // could not inline). Surfaced as a FIRST-CLASS banner — a package with
  // omitted required images is never presented as content-complete.
  const packageOmittedImageCount = payload.questions.reduce(
    (sum, question) => sum + (question.omittedImageCount ?? 0),
    0,
  );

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

      {/* F3 — the package-level incompleteness banner: the server omitted N
          images (question or option) it could not inline. The package is NOT
          content-complete; this is surfaced up-front, never silently. */}
      {packageOmittedImageCount > 0 && (
        <div
          role="note"
          data-testid="offline-exam-omitted-images-package"
          className="flex items-start gap-2 rounded-2xl border border-[var(--c-warning-200)] bg-[var(--c-warning-50)] p-4 text-sm text-[var(--c-warning-700)]"
        >
          <ImageOff className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
          <span>
            محتوى غير مكتمل: لم تُرفق <strong lang="en">{packageOmittedImageCount}</strong> صورة/صور (تعذّر جلبها أو تجاوزت الحد الحجمي) — الأسئلة والإجابات متاحة، والصور الناقصة مُشار إليها تحت كل سؤال.
          </span>
        </div>
      )}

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
              /* F3 — the offline server contract grades the remaining set types
                 (MultipleSelect/Clinical/ImageBased/Interactive) by set equality;
                 the row must render checkbox semantics for them (online pages
                 keep their own MultipleSelect-only default). W1b — Ordering
                 rides the ordering board below instead, NOT checkbox semantics. */
              multi={isSetAnswerType(question.type)}
              essayDraft={essayDrafts[question.id] ?? ''}
              onEssayChange={(value) => handleEssayChange(question.id, value)}
              matchingPairs={matchingPairs[question.id] ?? {}}
              onMatchingPairsChange={(pairs) => handleMatchingPairsChange(question, pairs)}
              matchingMultiPairs={matchingMultiPairs[question.id] ?? {}}
              onMatchingMultiPairsChange={(multi) => handleMatchingMultiPairsChange(question, multi)}
              /* W1b — the Ordering arrangement: controlled sequence + the
                 deterministic shuffle seed scoped to THIS package (stable across
                 remounts/restarts, never the payload/authoring order). */
              orderable={isOrderingType(question.type)}
              orderedOptionIds={orderings[question.id] ?? []}
              onOrderChange={(optionIds) => handleOrderChange(question, optionIds)}
              orderShuffleSeed={`${question.id}:${payload.packageId}`}
            />
            {/* F4 — the per-answer acknowledgment: only an Accepted entry was
                persisted server-side; a rejection keeps the localized reason and
                the answer stays pending (retryable with the next submit). */}
            {syncPhase === 'done' && answerAcks?.[question.id] && (
              <p
                role="status"
                data-testid={`offline-exam-ack-${question.id}`}
                className={`flex items-center gap-1.5 pb-3 text-xs font-bold ${
                  answerAcks[question.id].accepted
                    ? 'text-[var(--c-success-600)]'
                    : 'text-[var(--c-danger-500)]'
                }`}
              >
                {answerAcks[question.id].accepted ? (
                  <>
                    <CheckCircle2 className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
                    {ACK_ACCEPTED_MESSAGE}
                  </>
                ) : (
                  <>
                    <XCircle className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
                    {ACK_REJECTED_PREFIX}
                    {answerAcks[question.id].reason ?? ''}
                    {ACK_REJECTED_RETRY_NOTE}
                  </>
                )}
              </p>
            )}
            {/* F3 — honest per-question note: the server OMITTED images it could
                not inline (unfetchable/oversized); the question itself stays valid. */}
            {(question.omittedImageCount ?? 0) > 0 && (
              <p
                role="note"
                data-testid={`offline-exam-omitted-images-${question.id}`}
                className="flex items-center gap-1.5 pb-3 text-xs text-[var(--cms-text-muted)]"
              >
                <ImageOff className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
                صور غير متاحة دون اتصال ({question.omittedImageCount})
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
