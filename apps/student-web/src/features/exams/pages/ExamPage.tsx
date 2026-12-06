import { useCallback, useEffect, useMemo, useState } from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import { motion } from 'framer-motion';
import { toast } from 'sonner';
import { AlertTriangle, Clock, Flag, Loader2, Target, TrendingUp, XCircle } from 'lucide-react';
import { examApi, type ExamQuestion, type ExamResult, type ExamSession } from '../services/exam-api';
import { QuestionRow } from '@/components/QuestionRow';
// W1b — the Ordering type probe (the ordered answer rides the shared answers map).
import { isOrderingType } from '@/features/questions/services/ordering';
// D-24 (Wave 18.3): both confirm dialogs ride the shared Radix CenteredDialog —
// focus-trapped + ESC — replacing the untrapped framer overlay and window.confirm.
import { CenteredDialog } from '@/components/ui/Overlays';
// W16.6 error hardening — axios errors are `instanceof Error`, so the old
// `instanceof Error ? message : fallback` leaked raw axios text ("Request failed
// with status code 400"). getApiErrorMessage prefers the backend's Arabic
// ProblemDetails `detail` and keeps the Arabic fallback otherwise.
import { getApiErrorMessage } from '@/utils/api-error';
import { useLogicalBack } from '@/hooks/useLogicalBack';
// W1 (UX 1D) — contextual «تحميل دون اتصال» CTA for the offline package hub.
import { OfflineDownloadCta } from '@/features/offline/OfflineDownloadCta';
import {
  isMatchingType,
  parseMatchingAnswer,
  serializeMatchingAnswer,
  serializeMatchingAnswerMulti,
} from '@/features/questions/services/matching';

type Phase = 'loading' | 'exam' | 'submitting' | 'results' | 'error';

function sessionStorageKey(examId: string) { return `cms-exam-session:${examId}`; }
function remainingSeconds(expiresAt: string) { return Math.max(0, Math.ceil((new Date(expiresAt).getTime() - Date.now()) / 1000)); }
function parseSavedAnswer(value?: string | null): string[] {
  if (!value) return [];
  try {
    const parsed = JSON.parse(value);
    if (Array.isArray(parsed) && parsed.every(item => typeof item === 'string')) return parsed;
  } catch { /* Legacy one-option values are handled below. */ }
  return value.split(',').map(item => item.trim()).filter(Boolean);
}

export default function ExamPage() {
  const { examId } = useParams<{ examId: string }>();
  const navigate = useNavigate();
  // Wave C — «العودة للمادة» on a direct URL entry lands on the exams list
  // (the page's logical parent), never outside the app.
  const goBack = useLogicalBack('/exams');
  const [phase, setPhase] = useState<Phase>('loading');
  const [session, setSession] = useState<ExamSession | null>(null);
  const [answers, setAnswers] = useState<Record<string, string[]>>({});
  // W20.6 — per-question وصل pairing maps (promptId → targetId); autosaved as the
  // W20.5 wire JSON exactly like the options selections above.
  const [matchingAnswers, setMatchingAnswers] = useState<Record<string, Record<string, string>>>({});

  // Night Task 7.1 — multi-map matching answers ({promptId → target set} per question).
  const [matchingMultiAnswers, setMatchingMultiAnswers] = useState<Record<string, Record<string, string[]>>>({});
  const [timeLeft, setTimeLeft] = useState(0);
  const [result, setResult] = useState<ExamResult | null>(null);
  const [showSubmitConfirm, setShowSubmitConfirm] = useState(false);
  // D-42 (Wave 18.3): the cancel confirmation is a real dialog now, not window.confirm.
  const [showCancelConfirm, setShowCancelConfirm] = useState(false);
  const [savingQuestionId, setSavingQuestionId] = useState<string | null>(null);
  const [loadError, setLoadError] = useState('');

  const hydrateSession = useCallback((data: ExamSession) => {
    // W20.6 — a وصل savedAnswer restores as its pairing map (never through the
    // string[] parser, which would mangle the {promptId,targetId} JSON).
    const matchingQuestions = data.questions.filter(question => isMatchingType(question.type));
    const restoredMatching = Object.fromEntries(
      matchingQuestions
        .filter(question => question.savedAnswer)
        .map(question => [question.id, parseMatchingAnswer(question.savedAnswer)]),
    );
    const optionQuestions = data.questions.filter(question => !isMatchingType(question.type));
    const restoredAnswers = Object.fromEntries(optionQuestions.map(question => [question.id, parseSavedAnswer(question.savedAnswer)]).filter(([, answer]) => answer.length > 0));
    setSession(data); setAnswers(restoredAnswers); setMatchingAnswers(restoredMatching); setTimeLeft(remainingSeconds(data.expiresAt));
  }, []);

  const loadResult = useCallback(async (sessionId: string) => {
    const data = await examApi.getResults(sessionId);
    setResult(data); setPhase('results');
  }, []);

  const openAttempt = useCallback(async () => {
    if (!examId) return;
    setPhase('loading'); setLoadError('');
    try {
      const storedSessionId = sessionStorage.getItem(sessionStorageKey(examId!));
      let data: ExamSession;
      if (storedSessionId) {
        try { data = await examApi.getSession(storedSessionId); }
        catch { data = await examApi.start(examId!); }
      } else {
        data = await examApi.start(examId!);
      }
      sessionStorage.setItem(sessionStorageKey(examId!), data.sessionId);
      hydrateSession(data);
      if (data.status === 'Completed' || data.status === 'TimedOut') await loadResult(data.sessionId);
      else if (data.status === 'Cancelled') { sessionStorage.removeItem(sessionStorageKey(examId!)); goBack(); }
      else setPhase('exam');
    } catch (error) {
      setLoadError(getApiErrorMessage(error, 'تعذّر بدء الاختبار. تحقق من اتصالك ثم أعد المحاولة.')); setPhase('error');
    }
  }, [examId, hydrateSession, loadResult, goBack]);

  useEffect(() => {
    void openAttempt();
  }, [openAttempt]);

  // W14.4 (C.1, D9) — retake: clears the stored session pointer and starts a FRESH
  // attempt (attempt limits are re-enforced server-side; a 403 surfaces as a toast).
  const retakeAttempt = useCallback(async () => {
    if (!examId) return;
    sessionStorage.removeItem(sessionStorageKey(examId));
    setSession(null); setResult(null); setAnswers({}); setMatchingAnswers({});
    await openAttempt();
  }, [examId, openAttempt]);

  useEffect(() => {
    if (phase !== 'exam' || !session) return;
    const tick = () => setTimeLeft(remainingSeconds(session.expiresAt));
    tick();
    const timer = window.setInterval(tick, 1000);
    return () => window.clearInterval(timer);
  }, [phase, session]);

  useEffect(() => {
    if (phase !== 'exam' || !session || timeLeft > 0) return;
    setPhase('submitting');
    void examApi.submit(session.sessionId)
      .then(data => { setResult(data); setPhase('results'); })
      .catch(error => { setLoadError(getApiErrorMessage(error, 'تعذّر تثبيت انتهاء الوقت. تحقق من اتصالك ثم أعد المحاولة.')); setPhase('error'); });
  }, [phase, session, timeLeft]);

  const answeredCount = useMemo(() => {
    // W20.6 — a وصل question counts as answered once ANY pair is saved (the
    // server's own semantics: a non-null SelectedAnswer = answered).
    const optionAnswered = Object.values(answers).filter(answer => answer.length > 0).length;
    const matchingAnswered = Object.values(matchingAnswers).filter(pairs => Object.keys(pairs).length > 0).length;
    return optionAnswered + matchingAnswered;
  }, [answers, matchingAnswers]);

  const saveSelection = useCallback(async (question: ExamQuestion, selected: string[], index: number) => {
    if (!session) return;
    setSavingQuestionId(question.id);
    try {
      const response = await examApi.saveAnswer(session.sessionId, question.id, selected.length ? JSON.stringify(selected) : null, index, selected.length === 0);
      setTimeLeft(remainingSeconds(response.expiresAt));
      if (response.status !== 'InProgress') await loadResult(session.sessionId);
    } catch (error) {
      toast.error(getApiErrorMessage(error, 'تعذّر حفظ الإجابة. تحقق من اتصالك ثم أعد المحاولة.'));
    } finally { setSavingQuestionId(null); }
  }, [loadResult, session]);

  // W15.0 (P4-C3): the inline list has no "current" index — each selection saves with
  // ITS OWN question index (the workorder's contract), so the resume order tracks the
  // last question the student actually answered.
  const handleSelectOption = useCallback((question: ExamQuestion, optionId: string, index: number) => {
    const current = answers[question.id] ?? [];
    const next = question.type === 'MultipleSelect'
      ? (current.includes(optionId) ? current.filter(id => id !== optionId) : [...current, optionId])
      : [optionId];
    setAnswers(previous => ({ ...previous, [question.id]: next }));
    void saveSelection(question, next, index);
  }, [answers, saveSelection]);

  // W1b (owner decision A) — an Ordering arrangement autosaves through the SAME
  // saveAnswer path the multi-select options ride: the wire field carries the
  // JSON array string of option ids IN THE STUDENT'S ORDER (the server grades
  // element-wise against the expected sequence — same items in a different
  // order are a DIFFERENT answer). A resumed session restores it through the
  // shared parseSavedAnswer (a JSON array string parsed order-preserving), so
  // the arrangement lives in the same `answers` map as option selections.
  const handleOrderChange = useCallback((question: ExamQuestion, orderedIds: string[], index: number) => {
    setAnswers(previous => ({ ...previous, [question.id]: orderedIds }));
    void saveSelection(question, orderedIds, index);
  }, [saveSelection]);

  // W20.6 — وصل pairing autosaves with the same per-question contract: any change
  // persists immediately (a fully-emptied map CLEARS the server answer).
  const saveMatchingAnswer = useCallback(async (question: ExamQuestion, pairs: Record<string, string>, index: number) => {
    if (!session) return;
    setSavingQuestionId(question.id);
    try {
      const hasPairs = Object.keys(pairs).length > 0;
      const response = await examApi.saveAnswer(session.sessionId, question.id, hasPairs ? serializeMatchingAnswer(pairs) : null, index, !hasPairs);
      setTimeLeft(remainingSeconds(response.expiresAt));
      if (response.status !== 'InProgress') await loadResult(session.sessionId);
    } catch (error) {
      toast.error(getApiErrorMessage(error, 'تعذّر حفظ الإجابة. تحقق من اتصالك وأعد المحاولة.'));
    } finally { setSavingQuestionId(null); }
  }, [loadResult, session]);

  const handleMatchingPairsChange = useCallback((question: ExamQuestion, pairs: Record<string, string>, index: number) => {
    setMatchingAnswers(previous => ({ ...previous, [question.id]: pairs }));
    void saveMatchingAnswer(question, pairs, index);
  }, [saveMatchingAnswer]);

  // Night Task 7.1 — multi-map save: same wire field + per-question contract.
  const saveMatchingMultiAnswer = useCallback(async (question: ExamQuestion, multi: Record<string, string[]>, index: number) => {
    if (!session) return;
    setSavingQuestionId(question.id);
    try {
      const hasPairs = Object.values(multi).some(ids => ids.length > 0);
      const response = await examApi.saveAnswer(session.sessionId, question.id, hasPairs ? serializeMatchingAnswerMulti(multi) : null, index, !hasPairs);
      setTimeLeft(remainingSeconds(response.expiresAt));
      if (response.status !== 'InProgress') await loadResult(session.sessionId);
    } catch (error) {
      toast.error(getApiErrorMessage(error, 'تعذّر حفظ الإجابة. تحقق من اتصالك وأعد المحاولة.'));
    } finally { setSavingQuestionId(null); }
  }, [loadResult, session]);

  const handleMatchingMultiPairsChange = useCallback((question: ExamQuestion, multi: Record<string, string[]>, index: number) => {
    setMatchingMultiAnswers(previous => ({ ...previous, [question.id]: multi }));
    void saveMatchingMultiAnswer(question, multi, index);
  }, [saveMatchingMultiAnswer]);

  const submit = useCallback(async () => {
    if (!session) return;
    setShowSubmitConfirm(false); setPhase('submitting');
    try {
      const data = await examApi.submit(session.sessionId);
      setResult(data); setPhase('results');
      if (data.isResultVisible && data.passed) toast.success('تم تسليم الاختبار بنجاح.');
      else if (data.isResultVisible) toast.message('تم تسليم الاختبار. يمكنك متابعة الدراسة والمحاولة لاحقاً إن كانت متاحة.');
    } catch (error) {
      toast.error(getApiErrorMessage(error, 'تعذّر تسليم الاختبار. تحقق من اتصالك ثم أعد المحاولة.')); setPhase('exam');
    }
  }, [session]);

  const cancelAttempt = useCallback(async () => {
    if (!session) return;
    try {
      await examApi.cancel(session.sessionId);
      if (examId) sessionStorage.removeItem(sessionStorageKey(examId));
      toast.message('أُلغيت المحاولة ولم تُحتسب.'); goBack();
    } catch (error) { toast.error(getApiErrorMessage(error, 'تعذّر إلغاء المحاولة. حاول مجدداً.')); }
  }, [examId, goBack, session]);

  if (phase === 'loading' || phase === 'submitting') return <div className="flex flex-col items-center justify-center py-20"><Loader2 className="w-8 h-8 animate-spin text-[var(--c-primary-700)] mb-3" /><p className="text-sm text-[var(--c-text-muted)]">{phase === 'submitting' ? 'جارٍ تثبيت النتيجة من الخادم…' : 'جارٍ تحضير الاختبار من الخادم…'}</p></div>;
  if (phase === 'error') return <div className="max-w-lg mx-auto mt-12 rounded-2xl border border-[var(--c-danger-200)] bg-[var(--c-surface)] p-7 text-center"><XCircle className="w-9 h-9 mx-auto mb-3 text-[var(--c-danger-500)]" /><h2 className="font-bold text-lg mb-2">تعذّر فتح الاختبار</h2><p className="text-sm text-[var(--c-text-muted)] mb-5">{loadError}</p><button onClick={() => goBack()} className="px-5 py-2.5 rounded-[10px] text-sm font-bold text-white" style={{ background: 'var(--grad-primary)' }}>العودة للمادة</button></div>;
  if (phase === 'results' && result) return <ExamResults result={result} onBack={() => { if (examId) sessionStorage.removeItem(sessionStorageKey(examId)); goBack(); }} onReview={() => navigate(`/exams/${result.sessionId}/review`)} onRetake={() => void retakeAttempt()} />;
  if (!session || session.questions.length === 0) return null;

  const minutes = Math.floor(timeLeft / 60);
  const seconds = timeLeft % 60;
  const isTimeLow = timeLeft < 300;

  return <div className="space-y-4 max-w-[880px] mx-auto">
    {/* flex-wrap keeps the action cluster at full touch targets on 375px —
        the cluster drops below the title instead of squeezing it. */}
    <div className="flex flex-wrap items-center justify-between gap-4 p-4 rounded-2xl border backdrop-blur-xl" style={{ background: 'var(--c-glass)', borderColor: 'var(--c-border-glass)' }}>
      <div className="flex-1"><h2 className="text-sm font-bold text-[var(--c-text)] truncate">{session.examTitle}</h2><div className="text-xs text-[var(--c-text-muted)] mt-0.5">مجاب: <span className="font-bold text-[var(--c-primary-700)]" lang="en">{answeredCount}</span> من <span lang="en">{session.totalQuestions}</span></div></div>
      <div className="flex items-center gap-2">
        {/* D-42 (Wave 18.3): the timer announces once per MINUTE (aria-live) — the
            per-second digits stay silent, a screen reader would otherwise chatter. */}
        <div
          className={`flex items-center gap-2 px-4 py-2 rounded-xl font-bold text-sm ${isTimeLow ? 'bg-[var(--c-danger-50)] text-[var(--c-danger-700)] animate-pulse' : 'bg-[var(--c-primary-50)] text-[var(--c-primary-700)]'}`}
          role="timer"
          aria-label="الوقت المتبقي"
        >
          <Clock className="w-4 h-4" aria-hidden="true" />
          <span lang="en" aria-hidden="true">{String(minutes).padStart(2, '0')}:{String(seconds).padStart(2, '0')}</span>
          <span className="sr-only" aria-live="polite">{isTimeLow ? `وقت حرج — متبقٍ ${minutes} دقيقة` : `متبقٍ ${minutes} دقيقة`}</span>
        </div>
        {/* W1 (UX 1D) — «تحميل دون اتصال» (exam phase only): pre-bakes this
            exam's question package while online so the student can retake it
            offline. The ExamSession/ExamQuestion DTOs carry no subject
            identifier and the route is exam-scoped, so the request passes
            examId only (subjectId genuinely unavailable — omitted). */}
        <OfflineDownloadCta
          kind="package"
          examId={examId ?? undefined}
          title={session.examTitle}
          testId="exam-offline-download-cta"
        />
        {/* D-42: visible on mobile too (was hidden sm:inline) + a 44px target. */}
        {answeredCount === 0 && (
          <button
            type="button"
            onClick={() => setShowCancelConfirm(true)}
            data-testid="exam-cancel-attempt"
            className="press inline-flex min-h-11 items-center rounded-xl border border-[var(--c-danger-200)] px-3 text-xs font-bold text-[var(--c-danger-600)] transition-colors hover:bg-[var(--c-danger-50)]"
          >
            إلغاء المحاولة
          </button>
        )}
      </div>
    </div>
    <div className="h-1.5 bg-[var(--c-neutral-200)] rounded-full overflow-hidden" role="progressbar" aria-valuemin={0} aria-valuemax={session.totalQuestions} aria-valuenow={answeredCount} aria-label="تقدم الاختبار"><motion.div className="h-full rounded-full" style={{ background: 'var(--grad-primary)' }} animate={{ width: `${(answeredCount / Math.max(1, session.totalQuestions)) * 100}%` }} transition={{ duration: 0.3 }} /></div>
    {/* W15.0 (P4-C3) — the question LIST: every exam question renders as a shared
        <QuestionRow> (no pager). Selections still autosave immediately with the
        question's OWN index; NO correctness is shown during the run (server-gated
        to the post-submit review). */}
    <div className="rounded-2xl border border-[var(--c-border)] bg-[var(--c-surface)] px-4 py-1 shadow-md sm:px-6" data-testid="exam-list">
      {session.questions.map((question, index) => (
        <QuestionRow
          key={question.id}
          testIdPrefix="exam"
          question={question}
          index={index}
          total={session.totalQuestions}
          isAnswered={
            isMatchingType(question.type)
              ? (question.matching?.allowMultiMap
                  ? Object.values(matchingMultiAnswers[question.id] ?? {}).some(ids => ids.length > 0)
                  : Object.keys(matchingAnswers[question.id] ?? {}).length > 0)
              // W1b — an Ordering row stays interactive across moves (the row's
              // `answered` flag would disable the board after the first move);
              // the arrangement still counts in answeredCount via `answers`.
              : isOrderingType(question.type)
                ? false
                : (answers[question.id] ?? []).length > 0
          }
          selected={answers[question.id] ?? []}
          pending={savingQuestionId === question.id}
          onSelect={(optionId) => handleSelectOption(question, optionId, index)}
          matchingPairs={matchingAnswers[question.id] ?? {}}
          onMatchingPairsChange={(pairs) => handleMatchingPairsChange(question, pairs, index)}
          matchingMultiPairs={matchingMultiAnswers[question.id] ?? {}}
          onMatchingMultiPairsChange={(multi) => handleMatchingMultiPairsChange(question, multi, index)}
          /* W1b — the Ordering arrangement: controlled sequence (answers map) +
             the deterministic shuffle seed scoped to THIS exam session (stable
             across remounts/restarts, never the payload/authoring order). */
          orderable={isOrderingType(question.type)}
          orderedOptionIds={answers[question.id] ?? []}
          onOrderChange={(orderedIds) => handleOrderChange(question, orderedIds, index)}
          orderShuffleSeed={`${question.id}:${session.sessionId}`}
        />
      ))}
    </div>

    {/* Submit CTA — always visible under the list (was the last-question footer). */}
    <div className="flex items-center justify-center">
      <button onClick={() => setShowSubmitConfirm(true)} className="flex items-center gap-1.5 px-5 py-2.5 rounded-[10px] font-bold text-sm text-white transition-all" style={{ background: 'var(--grad-success)', boxShadow: '0 4px 12px rgba(0,200,83,0.25)' }}><Flag className="w-4 h-4" />تسليم الاختبار</button>
    </div>
    {/* D-24 (Wave 18.3): both confirms are Radix dialogs now (focus trap + ESC). */}
    <CenteredDialog
      open={showSubmitConfirm}
      onOpenChange={setShowSubmitConfirm}
      title="تأكيد التسليم"
      testId="exam-submit-confirm"
    >
      <div className="w-12 h-12 rounded-xl flex items-center justify-center mb-4 mx-auto" style={{ background: 'rgba(255,179,0,0.10)' }}>
        <AlertTriangle className="w-6 h-6 text-[var(--c-warning-500)]" aria-hidden="true" />
      </div>
      <p className="text-sm text-[var(--c-text-muted)] text-center mb-1">أجبت على <strong className="text-[var(--c-text)]" lang="en">{answeredCount}</strong> من <strong className="text-[var(--c-text)]" lang="en">{session.totalQuestions}</strong> سؤال.</p>
      {answeredCount < session.totalQuestions && <p className="text-xs text-[var(--c-danger-500)] text-center mb-4">هناك <span lang="en">{session.totalQuestions - answeredCount}</span> سؤال غير مجاب.</p>}
      <div className="flex gap-2 justify-center mt-4">
        <button type="button" onClick={() => setShowSubmitConfirm(false)} className="press min-h-11 px-5 rounded-[10px] text-sm font-semibold text-[var(--c-text-muted)] hover:bg-[var(--c-neutral-100)] transition-colors">متابعة الحل</button>
        <button type="button" onClick={() => void submit()} data-testid="exam-submit-final" className="press min-h-11 px-5 rounded-[10px] text-sm font-bold text-white bg-[var(--c-success-500)] hover:bg-[var(--c-success-600)] transition-colors">تسليم نهائي</button>
      </div>
    </CenteredDialog>
    <CenteredDialog
      open={showCancelConfirm}
      onOpenChange={setShowCancelConfirm}
      title="إلغاء المحاولة؟"
      testId="exam-cancel-confirm"
    >
      <p className="text-sm text-[var(--c-text-muted)] text-center mb-1">هل تريد إلغاء الاختبار قبل الإجابة؟ لن تُحتسب هذه المحاولة.</p>
      <div className="flex gap-2 justify-center mt-4">
        <button type="button" onClick={() => setShowCancelConfirm(false)} className="press min-h-11 px-5 rounded-[10px] text-sm font-semibold text-[var(--c-text-muted)] hover:bg-[var(--c-neutral-100)] transition-colors">متابعة الحل</button>
        <button type="button" onClick={() => { setShowCancelConfirm(false); void cancelAttempt(); }} data-testid="exam-cancel-final" className="press min-h-11 px-5 rounded-[10px] text-sm font-bold text-white bg-[var(--c-danger-500)] hover:bg-[var(--c-danger-600)] transition-colors">إلغاء المحاولة</button>
      </div>
    </CenteredDialog>
  </div>;
}

function ExamResults({ result, onBack, onReview, onRetake }: { result: ExamResult; onBack: () => void; onReview: () => void; onRetake: () => void }) {
  if (!result.isResultVisible || result.score == null || result.passed == null) return <div className="space-y-5 max-w-[680px] mx-auto"><section className="bg-[var(--c-surface)] border border-[var(--c-border)] rounded-3xl p-8 text-center shadow-lg"><Clock className="w-12 h-12 mx-auto mb-4 text-[var(--c-primary-700)]" /><h1 className="text-xl font-bold mb-2">تم تثبيت محاولتك</h1><p className="text-sm text-[var(--c-text-muted)]">اختار المسؤول عدم إظهار النتيجة مباشرة. تم حفظ إجاباتك ووقت الاختبار بأمان على الخادم.</p></section><div className="flex gap-3 justify-center"><button onClick={onBack} className="px-5 py-2.5 rounded-[10px] text-sm font-semibold border border-[var(--c-border-strong)] text-[var(--c-text-soft)]">العودة للمادة</button>{result.canReview && <button onClick={onReview} className="px-5 py-2.5 rounded-[10px] text-sm font-bold text-white" style={{ background: 'var(--grad-primary)' }}>مراجعة الاختبار</button>}</div></div>;
  const passed = result.passed; const scoreColor = passed ? 'var(--c-success-500)' : 'var(--c-danger-500)';
  const canRetake = result.remainingAttempts == null || result.remainingAttempts > 0;
  const strongTopics = result.strongTopics ?? [];
  const attempts = result.attempts ?? [];
  return <div className="space-y-6 max-w-[680px] mx-auto"><motion.div initial={{ opacity: 0, y: 20 }} animate={{ opacity: 1, y: 0 }} className="bg-[var(--c-surface)] border border-[var(--c-border)] rounded-3xl p-8 text-center shadow-lg"><div className="relative w-32 h-32 mx-auto mb-4"><svg viewBox="0 0 120 120" className="w-full h-full -rotate-90"><circle cx="60" cy="60" r="52" fill="none" stroke="var(--c-neutral-200)" strokeWidth="10" /><motion.circle cx="60" cy="60" r="52" fill="none" stroke={scoreColor} strokeWidth="10" strokeLinecap="round" strokeDasharray={2 * Math.PI * 52} initial={{ strokeDashoffset: 2 * Math.PI * 52 }} animate={{ strokeDashoffset: 2 * Math.PI * 52 * (1 - result.score / 100) }} transition={{ duration: 1, ease: 'easeOut' }} /></svg><div className="absolute inset-0 flex flex-col items-center justify-center"><span className="text-3xl font-extrabold" style={{ color: scoreColor }} lang="en">{result.score.toFixed(0)}%</span><span className={`text-xs font-bold ${passed ? 'text-[var(--cms-success-700)]' : 'text-[var(--c-danger-700)]'}`}>{passed ? 'نجاح' : 'لم يتحقق حد النجاح'}</span></div></div><h1 className="text-xl font-bold mb-2">{result.status === 'TimedOut' ? 'انتهى الوقت وثُبتت النتيجة' : passed ? 'تم تسليم الاختبار بنجاح' : 'تم تسليم الاختبار'}</h1><div className="grid grid-cols-4 gap-3 mt-6"><Metric value={result.correctAnswers} label="صحيح" color="text-[var(--c-success-500)]" /><Metric value={result.wrongCount} label="خاطئ" color="text-[var(--c-danger-500)]" dataTestId="result-wrong-count" /><Metric value={result.unansweredQuestions} label="غير مجاب" color="text-[var(--c-text-muted)]" /><Metric value={`${Math.floor(result.durationSeconds / 60)}:${String(result.durationSeconds % 60).padStart(2, '0')}`} label="المدة" color="text-[var(--c-text)]" /></div></motion.div>{result.comparison && <section className="bg-[var(--c-surface)] border border-[var(--c-border)] rounded-2xl p-5"><h3 className="text-sm font-bold mb-3 flex items-center gap-2"><TrendingUp className="w-4 h-4 text-[var(--c-primary-700)]" />مقارنة</h3>{[['نتيجتك', result.comparison.yourScore, 'var(--c-primary-700)'], ['المتوسط', result.comparison.averageScore, 'var(--c-text-muted)'], ['الأعلى', result.comparison.topScore, 'var(--cms-success-700)']].map(([label, value, color]) => <div key={String(label)} className="flex items-center gap-3 mb-2"><span className="text-xs w-16 text-[var(--c-text-muted)]">{label}</span><div className="flex-1 h-2 bg-[var(--c-neutral-200)] rounded-full overflow-hidden"><div className="h-full rounded-full" style={{ width: `${Number(value)}%`, background: String(color) }} /></div><span className="text-xs font-bold w-10 text-end" style={{ color: String(color) }} lang="en">{Number(value).toFixed(0)}%</span></div>)}</section>}{strongTopics.length > 0 && <section className="bg-[var(--c-surface)] border border-[var(--c-border)] rounded-2xl p-5" data-testid="result-strong-topics"><h3 className="text-sm font-bold mb-3 flex items-center gap-2"><Target className="w-4 h-4 text-[var(--c-success-500)]" />المواضيع الأقوى</h3>{strongTopics.map(topic => <div key={topic.tag} className="flex items-center gap-3 mb-2"><span className="text-xs font-medium w-20">#{topic.tag}</span><div className="flex-1 h-2 bg-[var(--c-neutral-200)] rounded-full overflow-hidden"><div className="h-full rounded-full" style={{ width: `${topic.accuracy}%`, background: 'var(--c-success-500)' }} /></div><span className="text-xs font-bold w-10 text-end" lang="en">{topic.accuracy.toFixed(0)}%</span></div>)}</section>}{result.weakestTopics.length > 0 && <section className="bg-[var(--c-surface)] border border-[var(--c-border)] rounded-2xl p-5" data-testid="result-weakest-topics"><h3 className="text-sm font-bold mb-3 flex items-center gap-2"><Target className="w-4 h-4 text-[var(--c-warning-500)]" />المواضيع الأضعف</h3>{result.weakestTopics.map(topic => <div key={topic.tag} className="flex items-center gap-3 mb-2"><span className="text-xs font-medium w-20">#{topic.tag}</span><div className="flex-1 h-2 bg-[var(--c-neutral-200)] rounded-full overflow-hidden"><div className="h-full rounded-full" style={{ width: `${topic.accuracy}%`, background: topic.accuracy < 40 ? 'var(--c-danger-500)' : 'var(--c-warning-500)' }} /></div><span className="text-xs font-bold w-10 text-end" lang="en">{topic.accuracy.toFixed(0)}%</span></div>)}</section>}{attempts.length > 1 && <section className="bg-[var(--c-surface)] border border-[var(--c-border)] rounded-2xl p-5" data-testid="result-attempts"><h3 className="text-sm font-bold mb-3 flex items-center gap-2"><Clock className="w-4 h-4 text-[var(--c-primary-700)]" />سجل المحاولات</h3><ul className="divide-y divide-[var(--c-border)]">{attempts.map((attempt, index) => <li key={attempt.sessionId} className="flex items-center justify-between gap-3 py-2.5" data-testid={`result-attempt-${index}`}><div className="flex items-center gap-2 min-w-0"><span className="text-xs font-bold text-[var(--c-text-soft)] shrink-0" lang="en">#{attempts.length - index}</span><span className="text-xs text-[var(--c-text-muted)]">{new Date(attempt.startedAt).toLocaleDateString('ar')}</span>{attempt.isCurrent && <span className="rounded-full bg-[var(--c-primary-50)] px-2 py-0.5 text-[11px] font-bold text-[var(--cms-teal-800)]">هذه المحاولة</span>}</div><div className="flex items-center gap-2 shrink-0">{attempt.score != null && <span className="text-xs font-extrabold" style={{ color: attempt.passed ? 'var(--cms-success-700)' : 'var(--c-danger-500)' }} lang="en">{Math.round(attempt.score)}%</span>}{attempt.status === 'TimedOut' && <span className="text-[11px] font-semibold text-[var(--cms-warning-700)]">انتهى الوقت</span>}{attempt.status === 'Completed' && attempt.passed && <span className="text-[11px] font-semibold text-[var(--cms-success-700)]">نجاح</span>}</div></li>)}</ul></section>}<div className="flex gap-3 justify-center flex-wrap">{canRetake && <button onClick={onRetake} data-testid="result-retake" className="px-5 py-2.5 rounded-[10px] text-sm font-bold text-white" style={{ background: 'var(--grad-primary)' }}>إعادة المحاولة{result.remainingAttempts != null && <span lang="en"> ({result.remainingAttempts})</span>}</button>}<button onClick={onBack} className="px-5 py-2.5 rounded-[10px] text-sm font-semibold border border-[var(--c-border-strong)] text-[var(--c-text-soft)] hover:bg-[var(--c-primary-50)]">العودة للمادة</button>{result.canReview && <button onClick={onReview} className="px-5 py-2.5 rounded-[10px] text-sm font-bold text-white" style={{ background: 'var(--grad-primary)' }}>مراجعة الأسئلة</button>}</div></div>;
}
function Metric({ value, label, color, dataTestId }: { value: string | number; label: string; color: string; dataTestId?: string }) { return <div className="text-center" data-testid={dataTestId}><div className={`text-2xl font-extrabold ${color}`} lang="en">{value}</div><div className="text-xs text-[var(--c-text-muted)]">{label}</div></div>; }
