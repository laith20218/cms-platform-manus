import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, fireEvent } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';

/**
 * F4 (2026-12) — offline answer semantics + reliable acknowledgments.
 *
 * Locks:
 *  1. Wrapper (native-offline-exam.ts): the structured capture builds EXACTLY
 *     ONE shape per call (single / set / pairs / essay) and fails closed on a
 *     missing method (an older build), junk ids, an oversized essay or an
 *     invalid duration; getOfflineExamSyncAck parses the per-answer
 *     acknowledgments and fails closed on empty/malformed payloads; the
 *     pendingAnswers restoration carries every per-type shape.
 *  2. OfflineExamPage: every capture rides the STRUCTURED contract (the full
 *     MultipleSelect set, the full وصل pairing, the settled essay text, the
 *     single option) — the pre-F4 "first element only" capture is gone on an
 *     F4 build and stays only as the honest older-build degradation; the submit
 *     flow surfaces the PER-ANSWER acknowledgments (accepted + rejected with
 *     the server's Arabic reason) in the banner and under each question.
 */

type MutableGlobal = Record<string, unknown>;

function installExamBridge(overrides: Record<string, unknown> = {}): void {
  (globalThis as unknown as MutableGlobal).CmsOfflineExam = {
    getOfflineExamPayload: () => '{"phase":"loading"}',
    captureOfflineAnswer: () => 'recorded',
    submitOfflineExam: () => 'submitting',
    getOfflineExamSyncStatus: () => 'idle',
    ...overrides,
  };
}

function installF4Bridge(overrides: Record<string, unknown> = {}): void {
  installExamBridge({
    captureOfflineStructuredAnswer: () => 'recorded',
    getOfflineExamSyncAck: () => '',
    ...overrides,
  });
}

function removeExamBridge(): void {
  delete (globalThis as unknown as MutableGlobal).CmsOfflineExam;
}

const PACKAGE_ID = '55555555-5555-5555-5555-555555555555';
const QUESTION_ID = '11111111-2222-4333-8444-555555555555';
const OPTION_A = 'aaaaaaaa-1111-4222-8333-444444444444';
const OPTION_B = 'bbbbbbbb-2222-4333-8444-555555555555';
const MULTI_QUESTION_ID = '22222222-3333-4444-8555-666666666666';
const MULTI_OPTION_A = 'aaaa1111-2222-4333-8444-555555555555';
const MULTI_OPTION_B = 'bbbb2222-3333-4444-8555-666666666666';
const MATCH_QUESTION_ID = '33333333-4444-5555-8666-777777777777';
const ESSAY_QUESTION_ID = '44444444-5555-6666-8777-888888888888';
/** F3 — the four set-graded types share one option-pair fixture. */
const SET_TYPE_QUESTION_ID = '66666666-7777-4555-8555-666666666666';
const SET_TYPE_OPTION_A = '77777777-1111-4222-8333-444444444441';
const SET_TYPE_OPTION_B = '77777777-2222-4333-8444-444444444442';
const CLINICAL_QUESTION_ID = '88888888-8888-4555-8555-666666666666';
const IMAGE_QUESTION_ID = '99999999-9999-4555-8555-666666666666';
const INTERACTIVE_QUESTION_ID = 'aaaaaaaa-aaaa-4555-8555-666666666666';

function readyPayloadJson(payloadOverrides: Record<string, unknown> = {}): string {
  return JSON.stringify({
    phase: 'ready',
    payload: {
      packageId: PACKAGE_ID,
      subjectIds: ['sub-1'],
      expiresAt: '2027-01-01T00:00:00Z',
      questions: [
        {
          id: QUESTION_ID,
          text: 'ما هو العرض الكلاسيكي لاحتشاء العضلة القلبية؟',
          type: 'Mcq',
          difficulty: 'medium',
          tags: ['cardiology'],
          options: [
            { id: OPTION_A, letter: 'A', text: 'ألم صدري ضاغط' },
            { id: OPTION_B, letter: 'B', text: 'طنين في الأذن' },
          ],
        },
        {
          id: MULTI_QUESTION_ID,
          text: 'ما هي الأدوية التي تُعطى قبل القسطرة؟',
          type: 'MultipleSelect',
          difficulty: 'Hard',
          tags: ['pharmacology'],
          options: [
            { id: MULTI_OPTION_A, letter: 'A', text: 'الأسبرين' },
            { id: MULTI_OPTION_B, letter: 'B', text: 'الكلوبيدوغريل' },
          ],
        },
        {
          id: MATCH_QUESTION_ID,
          text: 'صل كل عضلة بعصبها.',
          type: 'Matching',
          difficulty: 'Medium',
          tags: ['anatomy'],
          matching: {
            prompts: [
              { id: 'p1', text: 'العضلة الدائرية للفم', sortOrder: 0 },
              { id: 'p2', text: 'العضلة الهرمية', sortOrder: 1 },
            ],
            targets: [
              { id: 't1', text: 'العصب الوجهي', sortOrder: 0 },
              { id: 't2', text: 'العصب مثلث التوائم', sortOrder: 1 },
            ],
            allowMultiMap: false,
          },
          options: [],
        },
        {
          id: ESSAY_QUESTION_ID,
          text: 'اشرح الفيزيولوجيا المرضية للوذمة الرئوية.',
          type: 'Essay',
          difficulty: 'Hard',
          tags: ['physiology'],
          options: [],
        },
      ],
      pendingAnswers: [],
      ...payloadOverrides,
    },
  });
}

// ---- sonner toast spy (hoisted so the page sees the mock) ----
const { toastSuccessMock, toastErrorMock, toastWarningMock } = vi.hoisted(() => ({
  toastSuccessMock: vi.fn(),
  toastErrorMock: vi.fn(),
  toastWarningMock: vi.fn(),
}));

vi.mock('sonner', () => ({
  toast: { message: vi.fn(), error: toastErrorMock, success: toastSuccessMock, info: vi.fn(), warning: toastWarningMock },
}));

import OfflineExamPage from '@/features/offline/OfflineExamPage';

function renderPage(packageId: string = PACKAGE_ID): void {
  render(
    <MemoryRouter initialEntries={[`/offline-exam/${packageId}`]}>
      <Routes>
        <Route path="/offline-exam/:packageId" element={<OfflineExamPage />} />
      </Routes>
    </MemoryRouter>,
  );
}

beforeEach(() => {
  removeExamBridge();
  vi.clearAllMocks();
});

afterEach(() => {
  removeExamBridge();
  vi.restoreAllMocks();
});

// ---------------------------------------------------------------------
// 1) wrapper — the structured capture + the per-answer acknowledgments
// ---------------------------------------------------------------------
describe('offline exam wrapper (native-offline-exam.ts) — F4', () => {
  it('stays inactive in a plain browser — the structured capture and ack answer null', async () => {
    const { captureOfflineStructuredAnswer, getOfflineExamSyncAck } = await import('@/utils/native-offline-exam');
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'single', optionId: OPTION_A }, 0)).toBeNull();
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'set', optionIds: [OPTION_A] }, 0)).toBeNull();
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'pairs', pairs: [{ promptId: 'p1', targetId: 't1' }] }, 0)).toBeNull();
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'essay', text: 'نص' }, 0)).toBeNull();
    expect(getOfflineExamSyncAck()).toBeNull();
  });

  it('an older bridge build (no structured methods) answers null — never a fake capture', async () => {
    installExamBridge(); // the pre-F4 four-method surface only
    const { captureOfflineStructuredAnswer, getOfflineExamSyncAck } = await import('@/utils/native-offline-exam');
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'single', optionId: OPTION_A }, 0)).toBeNull();
    expect(getOfflineExamSyncAck()).toBeNull();
  });

  it('builds EXACTLY ONE answer shape per call — single, set, pairs, essay', async () => {
    const structuredSpy = vi.fn<(questionId: string, answerJson: string, durationSeconds: number) => string>(() => 'recorded');
    installF4Bridge({ captureOfflineStructuredAnswer: structuredSpy });
    const { captureOfflineStructuredAnswer } = await import('@/utils/native-offline-exam');

    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'single', optionId: OPTION_A }, 7)).toBe('recorded');
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'set', optionIds: [OPTION_A, OPTION_B] }, 8)).toBe('recorded');
    expect(
      captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'pairs', pairs: [{ promptId: 'p1', targetId: 't1' }, { promptId: 'p2', targetId: 't2' }] }, 9),
    ).toBe('recorded');
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'essay', text: 'نص التحرير' }, 10)).toBe('recorded');

    expect(structuredSpy).toHaveBeenNthCalledWith(1, QUESTION_ID, JSON.stringify({ selectedOptionId: OPTION_A }), 7);
    expect(structuredSpy).toHaveBeenNthCalledWith(2, QUESTION_ID, JSON.stringify({ selectedOptionIds: [OPTION_A, OPTION_B] }), 8);
    expect(structuredSpy).toHaveBeenNthCalledWith(3, QUESTION_ID, JSON.stringify({ matchingPairs: [{ promptId: 'p1', targetId: 't1' }, { promptId: 'p2', targetId: 't2' }] }), 9);
    expect(structuredSpy).toHaveBeenNthCalledWith(4, QUESTION_ID, JSON.stringify({ essayText: 'نص التحرير' }), 10);
  });

  it('a prompt may legitimately pair with several targets — only an exact duplicate pair drops', async () => {
    const structuredSpy = vi.fn<(questionId: string, answerJson: string, durationSeconds: number) => string>(() => 'recorded');
    installF4Bridge({ captureOfflineStructuredAnswer: structuredSpy });
    const { captureOfflineStructuredAnswer } = await import('@/utils/native-offline-exam');

    expect(
      captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'pairs', pairs: [{ promptId: 'p1', targetId: 't1' }, { promptId: 'p1', targetId: 't2' }] }, 5),
    ).toBe('recorded');
    expect(JSON.parse(structuredSpy.mock.calls[0][1])).toEqual({
      matchingPairs: [
        { promptId: 'p1', targetId: 't1' },
        { promptId: 'p1', targetId: 't2' },
      ],
    });
  });

  it('fails closed on junk ids, an oversized essay, or an invalid duration', async () => {
    installF4Bridge();
    const { captureOfflineStructuredAnswer } = await import('@/utils/native-offline-exam');
    expect(captureOfflineStructuredAnswer('   ', { kind: 'single', optionId: OPTION_A }, 0)).toBeNull();
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'single', optionId: '   ' }, 0)).toBeNull();
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'set', optionIds: [] }, 0)).toBeNull();
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'pairs', pairs: [] }, 0)).toBeNull();
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'essay', text: '   ' }, 0)).toBeNull();
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'essay', text: 'أ'.repeat(8_001) }, 0)).toBeNull();
    expect(captureOfflineStructuredAnswer(QUESTION_ID, { kind: 'essay', text: 'نص' }, -1)).toBeNull();
  });

  it('parses the per-answer acknowledgments of the last sync; empty/malformed answer null', async () => {
    installF4Bridge({
      getOfflineExamSyncAck: () =>
        JSON.stringify([
          { questionId: QUESTION_ID, accepted: true },
          { questionId: MULTI_QUESTION_ID, accepted: false, reason: 'الإجابة لا تنتمي إلى خيارات السؤال' },
        ]),
    });
    const { getOfflineExamSyncAck } = await import('@/utils/native-offline-exam');
    const acks = getOfflineExamSyncAck();
    expect(acks).toEqual([
      { questionId: QUESTION_ID, accepted: true },
      { questionId: MULTI_QUESTION_ID, accepted: false, reason: 'الإجابة لا تنتمي إلى خيارات السؤال' },
    ]);

    installF4Bridge({ getOfflineExamSyncAck: () => '' });
    expect(getOfflineExamSyncAck()).toBeNull();
    installF4Bridge({ getOfflineExamSyncAck: () => '[]' });
    expect(getOfflineExamSyncAck()).toBeNull();
    installF4Bridge({ getOfflineExamSyncAck: () => '{not-json' });
    expect(getOfflineExamSyncAck()).toBeNull();
    installF4Bridge({ getOfflineExamSyncAck: () => JSON.stringify([{ questionId: QUESTION_ID }]) });
    expect(getOfflineExamSyncAck()).toBeNull(); // accepted is required
  });

  it('parses every per-type pendingAnswer shape for restoration', async () => {
    installExamBridge({
      getOfflineExamPayload: () =>
        readyPayloadJson({
          pendingAnswers: [
            { questionId: QUESTION_ID, selectedOptionId: OPTION_B },
            { questionId: MULTI_QUESTION_ID, selectedOptionIds: [MULTI_OPTION_A, MULTI_OPTION_B] },
            { questionId: MATCH_QUESTION_ID, matchingPairs: [{ promptId: 'p1', targetId: 't1' }] },
            { questionId: ESSAY_QUESTION_ID, essayText: 'نص محفوظ' },
          ],
        }),
    });
    const { getOfflineExamPayload } = await import('@/utils/native-offline-exam');
    const result = getOfflineExamPayload();
    expect(result).not.toBeNull();
    if (result!.phase !== 'ready') return;
    expect(result!.payload.pendingAnswers).toEqual([
      { questionId: QUESTION_ID, selectedOptionId: OPTION_B },
      { questionId: MULTI_QUESTION_ID, selectedOptionIds: [MULTI_OPTION_A, MULTI_OPTION_B] },
      { questionId: MATCH_QUESTION_ID, matchingPairs: [{ promptId: 'p1', targetId: 't1' }] },
      { questionId: ESSAY_QUESTION_ID, essayText: 'نص محفوظ' },
    ]);
  });
});

// ---------------------------------------------------------------------
// 2) OfflineExamPage — structured capture + per-answer acknowledgment feedback
// ---------------------------------------------------------------------
describe('OfflineExamPage — F4', () => {
  it('captures the FULL checked set per MultipleSelect toggle (never the first element only)', async () => {
    const structuredSpy = vi.fn<(questionId: string, answerJson: string, durationSeconds: number) => string>(() => 'recorded');
    installF4Bridge({ getOfflineExamPayload: () => readyPayloadJson(), captureOfflineStructuredAnswer: structuredSpy });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    fireEvent.click(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_A}`));
    expect(structuredSpy).toHaveBeenCalledTimes(1);
    expect(structuredSpy.mock.calls[0][0]).toBe(MULTI_QUESTION_ID);
    expect(JSON.parse(structuredSpy.mock.calls[0][1])).toEqual({ selectedOptionIds: [MULTI_OPTION_A] });

    fireEvent.click(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_B}`));
    expect(structuredSpy).toHaveBeenCalledTimes(2);
    // The SECOND toggle delivers the FULL set — the first-element-only capture is gone.
    expect(JSON.parse(structuredSpy.mock.calls[1][1])).toEqual({ selectedOptionIds: [MULTI_OPTION_A, MULTI_OPTION_B] });
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_A}`)).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_B}`)).toHaveAttribute('aria-checked', 'true');
  });

  it('a single-choice capture rides the structured single shape', async () => {
    const structuredSpy = vi.fn<(questionId: string, answerJson: string, durationSeconds: number) => string>(() => 'recorded');
    installF4Bridge({ getOfflineExamPayload: () => readyPayloadJson(), captureOfflineStructuredAnswer: structuredSpy });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    fireEvent.click(screen.getByTestId(`offline-exam-option-${OPTION_A}`));
    expect(structuredSpy).toHaveBeenCalledTimes(1);
    expect(structuredSpy.mock.calls[0][0]).toBe(QUESTION_ID);
    expect(JSON.parse(structuredSpy.mock.calls[0][1])).toEqual({ selectedOptionId: OPTION_A });
  });

  it('F3 — Ordering/Clinical/ImageBased/Interactive capture the FULL checked set (never a server-rejected single shape)', async () => {
    // The offline server contract (OfflineHandlers.GradeAnswer) grades these four
    // types by option-SET equality and REJECTS the single-option shape with
    // "هذا النوع من الأسئلة يقبل مجموعة خيارات فقط". Before the F3 web fix the
    // player rendered them as radio → every answer was unanswerable. The rows
    // must render checkbox semantics and capture the full set.
    const structuredSpy = vi.fn<(questionId: string, answerJson: string, durationSeconds: number) => string>(() => 'recorded');
    installF4Bridge({
      getOfflineExamPayload: () => readyPayloadJson({
        questions: [
          {
            id: SET_TYPE_QUESTION_ID,
            text: 'رتّب خطوات الفحص السريري.',
            type: 'Ordering',
            difficulty: 'Medium',
            tags: ['clinical'],
            options: [
              { id: SET_TYPE_OPTION_A, letter: 'A', text: 'الخطوة الأولى' },
              { id: SET_TYPE_OPTION_B, letter: 'B', text: 'الخطوة الثانية' },
            ],
          },
          {
            id: CLINICAL_QUESTION_ID,
            text: 'اختر العلامات السريرية المطابقة.',
            type: 'Clinical',
            difficulty: 'Hard',
            tags: ['clinical'],
            options: [
              { id: SET_TYPE_OPTION_A, letter: 'A', text: 'علامة ١' },
              { id: SET_TYPE_OPTION_B, letter: 'B', text: 'علامة ٢' },
            ],
          },
          {
            id: IMAGE_QUESTION_ID,
            text: 'اختر كل الموجودات في الصورة.',
            type: 'ImageBased',
            difficulty: 'Medium',
            tags: ['radiology'],
            options: [
              { id: SET_TYPE_OPTION_A, letter: 'A', text: 'موجود ١' },
              { id: SET_TYPE_OPTION_B, letter: 'B', text: 'موجود ٢' },
            ],
          },
          {
            id: INTERACTIVE_QUESTION_ID,
            text: 'اختر كل التفاعلات الصحيحة.',
            type: 'Interactive',
            difficulty: 'Easy',
            tags: ['pharmacology'],
            options: [
              { id: SET_TYPE_OPTION_A, letter: 'A', text: 'تفاعل ١' },
              { id: SET_TYPE_OPTION_B, letter: 'B', text: 'تفاعل ٢' },
            ],
          },
        ],
      }),
      captureOfflineStructuredAnswer: structuredSpy,
    });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    // All four types render CHECKBOX semantics (multi-select sets).
    for (const option of [SET_TYPE_OPTION_A, SET_TYPE_OPTION_B]) {
      expect(screen.getAllByTestId(`offline-exam-option-${option}`).every((node) => node)).toBeTruthy();
    }
    expect(screen.getAllByTestId(`offline-exam-option-${SET_TYPE_OPTION_A}`).length).toBe(4);
    // The FIRST click already captures a structured SET for the Ordering question.
    fireEvent.click(screen.getAllByTestId(`offline-exam-option-${SET_TYPE_OPTION_A}`)[0]);
    expect(structuredSpy).toHaveBeenCalledTimes(1);
    expect(structuredSpy.mock.calls[0][0]).toBe(SET_TYPE_QUESTION_ID);
    expect(JSON.parse(structuredSpy.mock.calls[0][1])).toEqual({ selectedOptionIds: [SET_TYPE_OPTION_A] });
    // The row stays interactive (never locks after the first toggle)…
    expect(screen.getAllByTestId(`offline-exam-option-${SET_TYPE_OPTION_B}`)[0]).not.toBeDisabled();
    // …and the second toggle delivers the FULL set (the server's set-equality shape).
    fireEvent.click(screen.getAllByTestId(`offline-exam-option-${SET_TYPE_OPTION_B}`)[0]);
    expect(JSON.parse(structuredSpy.mock.calls[1][1])).toEqual({
      selectedOptionIds: [SET_TYPE_OPTION_A, SET_TYPE_OPTION_B],
    });

    // Clinical behaves identically (the set shape, not a single optionId).
    fireEvent.click(screen.getAllByTestId(`offline-exam-option-${SET_TYPE_OPTION_B}`)[1]);
    expect(structuredSpy.mock.calls[2][0]).toBe(CLINICAL_QUESTION_ID);
    expect(JSON.parse(structuredSpy.mock.calls[2][1])).toEqual({ selectedOptionIds: [SET_TYPE_OPTION_B] });

    // ImageBased + Interactive likewise capture sets.
    fireEvent.click(screen.getAllByTestId(`offline-exam-option-${SET_TYPE_OPTION_A}`)[2]);
    expect(structuredSpy.mock.calls[3][0]).toBe(IMAGE_QUESTION_ID);
    expect(JSON.parse(structuredSpy.mock.calls[3][1])).toEqual({ selectedOptionIds: [SET_TYPE_OPTION_A] });
    fireEvent.click(screen.getAllByTestId(`offline-exam-option-${SET_TYPE_OPTION_B}`)[3]);
    expect(structuredSpy.mock.calls[4][0]).toBe(INTERACTIVE_QUESTION_ID);
    expect(JSON.parse(structuredSpy.mock.calls[4][1])).toEqual({ selectedOptionIds: [SET_TYPE_OPTION_B] });
  });

  it('captures the FULL وصل pairing as the structured pairs payload', async () => {
    const structuredSpy = vi.fn<(questionId: string, answerJson: string, durationSeconds: number) => string>(() => 'recorded');
    installF4Bridge({ getOfflineExamPayload: () => readyPayloadJson(), captureOfflineStructuredAnswer: structuredSpy });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    // Two pairing events on the board — the second delivers BOTH pairs.
    fireEvent.click(screen.getByTestId('offline-exam-matching-target-t1'));
    fireEvent.click(screen.getByTestId('offline-exam-matching-pairzone-p1'));
    expect(structuredSpy).toHaveBeenCalledTimes(1);
    expect(JSON.parse(structuredSpy.mock.calls[0][1])).toEqual({ matchingPairs: [{ promptId: 'p1', targetId: 't1' }] });

    fireEvent.click(screen.getByTestId('offline-exam-matching-target-t2'));
    fireEvent.click(screen.getByTestId('offline-exam-matching-pairzone-p2'));
    expect(structuredSpy).toHaveBeenCalledTimes(2);
    expect(JSON.parse(structuredSpy.mock.calls[1][1])).toEqual({
      matchingPairs: [
        { promptId: 'p1', targetId: 't1' },
        { promptId: 'p2', targetId: 't2' },
      ],
    });
  });

  it('flushes the essay draft through the structured capture on submit', async () => {
    const structuredSpy = vi.fn<(questionId: string, answerJson: string, durationSeconds: number) => string>(() => 'recorded');
    let syncStatus = 'submitting';
    installF4Bridge({
      getOfflineExamPayload: () => readyPayloadJson(),
      captureOfflineStructuredAnswer: structuredSpy,
      submitOfflineExam: () => {
        syncStatus = 'synced';
        return 'submitting';
      },
      getOfflineExamSyncStatus: () => syncStatus,
    });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    const textarea = screen.getByTestId(`offline-exam-essay-${ESSAY_QUESTION_ID}`) as HTMLTextAreaElement;
    fireEvent.change(textarea, { target: { value: 'ارتفاع الضغط الشعري الرئوي يدفع السوائل نحو الحيز البيني.' } });
    expect(structuredSpy).not.toHaveBeenCalled(); // debounced — not per keystroke

    fireEvent.click(screen.getByTestId('offline-exam-submit'));
    fireEvent.click(screen.getByTestId('offline-exam-submit-final'));

    // The submit flushes the unsettled essay draft BEFORE the sync leaves.
    const essayCall = structuredSpy.mock.calls.find(([, json]) => JSON.parse(json).essayText != null);
    expect(essayCall).toBeDefined();
    expect(essayCall![0]).toBe(ESSAY_QUESTION_ID);
    expect(JSON.parse(essayCall![1])).toEqual({ essayText: 'ارتفاع الضغط الشعري الرئوي يدفع السوائل نحو الحيز البيني.' });
    expect(await screen.findByTestId('offline-exam-result', {}, { timeout: 4000 })).toBeInTheDocument();
  });

  it('the settled essay draft captures after the debounce window', async () => {
    const structuredSpy = vi.fn<(questionId: string, answerJson: string, durationSeconds: number) => string>(() => 'recorded');
    installF4Bridge({ getOfflineExamPayload: () => readyPayloadJson(), captureOfflineStructuredAnswer: structuredSpy });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    const textarea = screen.getByTestId(`offline-exam-essay-${ESSAY_QUESTION_ID}`) as HTMLTextAreaElement;
    fireEvent.change(textarea, { target: { value: 'مسودة أولى' } });
    await new Promise((resolve) => setTimeout(resolve, 1_600));

    expect(structuredSpy).toHaveBeenCalledTimes(1);
    expect(structuredSpy.mock.calls[0][0]).toBe(ESSAY_QUESTION_ID);
    expect(JSON.parse(structuredSpy.mock.calls[0][1])).toEqual({ essayText: 'مسودة أولى' });
  });

  it('restores every per-type pending draft from the encrypted store', async () => {
    installF4Bridge({
      getOfflineExamPayload: () =>
        readyPayloadJson({
          pendingAnswers: [
            { questionId: QUESTION_ID, selectedOptionId: OPTION_B },
            { questionId: MULTI_QUESTION_ID, selectedOptionIds: [MULTI_OPTION_A, MULTI_OPTION_B] },
            { questionId: MATCH_QUESTION_ID, matchingPairs: [{ promptId: 'p1', targetId: 't1' }] },
            { questionId: ESSAY_QUESTION_ID, essayText: 'نص محفوظ' },
          ],
        }),
    });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    expect(screen.getByTestId(`offline-exam-option-${OPTION_B}`)).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_A}`)).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_B}`)).toHaveAttribute('aria-checked', 'true');
    expect((screen.getByTestId(`offline-exam-essay-${ESSAY_QUESTION_ID}`) as HTMLTextAreaElement).value).toBe('نص محفوظ');
    // The وصل pairing restores its submitted chip.
    expect(screen.getByTestId('offline-exam-matching-submitted-p1')).toHaveTextContent('العصب الوجهي');
  });

  it('surfaces the per-answer acknowledgments — accepted and rejected with the Arabic reason', async () => {
    let syncStatus = 'submitting';
    installF4Bridge({
      getOfflineExamPayload: () => readyPayloadJson(),
      submitOfflineExam: () => {
        syncStatus = 'synced';
        return 'submitting';
      },
      getOfflineExamSyncStatus: () => syncStatus,
      getOfflineExamSyncAck: () =>
        JSON.stringify([
          { questionId: QUESTION_ID, accepted: true },
          { questionId: MULTI_QUESTION_ID, accepted: false, reason: 'انتهت صلاحية الحزمة؛ لم تُقبل أي إجابة' },
        ]),
    });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    fireEvent.click(screen.getByTestId('offline-exam-submit'));
    fireEvent.click(screen.getByTestId('offline-exam-submit-final'));

    // The banner carries the honest per-answer summary: 1 accepted, 1 rejected.
    const banner = await screen.findByTestId('offline-exam-result', {}, { timeout: 4000 });
    expect(banner).toHaveTextContent('تمت مزامنة الإجابات بنجاح.');
    expect(banner).toHaveTextContent('قُبلت 1 ورُفضت 1');
    expect(toastWarningMock).toHaveBeenCalled();

    // Per-question notes: the accepted one + the rejected one with the reason.
    const acceptedNote = await screen.findByTestId(`offline-exam-ack-${QUESTION_ID}`);
    expect(acceptedNote).toHaveTextContent('تم قبول الإجابة ومزامنتها.');
    const rejectedNote = screen.getByTestId(`offline-exam-ack-${MULTI_QUESTION_ID}`);
    expect(rejectedNote).toHaveTextContent('لم تُقبل الإجابة: انتهت صلاحية الحزمة؛ لم تُقبل أي إجابة');
    expect(rejectedNote).toHaveTextContent('بقيت محفوظة محلياً ويمكن إعادة المزامنة.');
    // A question with NO acknowledgment entry carries no note.
    expect(screen.queryByTestId(`offline-exam-ack-${ESSAY_QUESTION_ID}`)).not.toBeInTheDocument();
  });

  it('an all-accepted sync surfaces the accepted note and the success toast', async () => {
    let syncStatus = 'submitting';
    installF4Bridge({
      getOfflineExamPayload: () => readyPayloadJson(),
      submitOfflineExam: () => {
        syncStatus = 'synced';
        return 'submitting';
      },
      getOfflineExamSyncStatus: () => syncStatus,
      getOfflineExamSyncAck: () => JSON.stringify([{ questionId: QUESTION_ID, accepted: true }]),
    });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    fireEvent.click(screen.getByTestId('offline-exam-submit'));
    fireEvent.click(screen.getByTestId('offline-exam-submit-final'));

    const banner = await screen.findByTestId('offline-exam-result', {}, { timeout: 4000 });
    expect(banner).toHaveTextContent('قُبلت 1 ورُفضت 0');
    expect(toastSuccessMock).toHaveBeenCalledWith('تمت مزامنة الإجابات بنجاح.');
    expect(await screen.findByTestId(`offline-exam-ack-${QUESTION_ID}`)).toHaveTextContent('تم قبول الإجابة ومزامنتها.');
  });

  it('degrades to the legacy first-element capture on an older bridge build', async () => {
    const legacySpy = vi.fn<(questionId: string, optionId: string, durationSeconds: number) => string>(() => 'recorded');
    installExamBridge({
      getOfflineExamPayload: () => readyPayloadJson(),
      captureOfflineAnswer: legacySpy, // the pre-F4 four-method surface only
    });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    fireEvent.click(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_A}`));
    expect(legacySpy).toHaveBeenCalledTimes(1);
    expect(legacySpy.mock.calls[0][0]).toBe(MULTI_QUESTION_ID);
    expect(legacySpy.mock.calls[0][1]).toBe(MULTI_OPTION_A); // the honest pre-F4 degradation
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_A}`)).toHaveAttribute('aria-checked', 'true');
  });
});
