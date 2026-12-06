import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, fireEvent, cleanup, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';

/**
 * W1b (owner decision A) — Ordering questions capture the student's EXACT
 * SEQUENCE. Locks, per surface:
 *
 *  1. Wrapper (native-offline-exam.ts): { kind: 'order' } serializes to the
 *     frozen 5th structured shape {"orderedOptionIds":[…]} with the ids in
 *     THE STUDENT'S ORDER, and fails closed on duplicates / an empty list /
 *     an oversized list (> 64) / junk ids; the pendingAnswers restore parses
 *     orderedOptionIds order-preserving and junk-tolerant.
 *  2. QuestionRow ordering mode: NUMBERED slots 1..N, real up/down <button>s
 *     (Arabic aria-labels) that move items and emit the FULL arrangement,
 *     disabled at the ends, and a DETERMINISTIC initial shuffle (same seed →
 *     same order across remounts; different seed → different order; never
 *     the payload order — that is the expected sequence/answer).
 *  3. OfflineExamPage: the FIRST move captures { kind: 'order' } with the
 *     moved sequence; a restored pendingAnswer renders the saved arrangement;
 *     an OLD bridge build (no structured method) keeps the draft page-state
 *     only — never a fake capture (the essay degradation).
 *  4. ExamPage / PracticePage: the ordered answer rides the SAME wire field
 *     the multi-select path uses, as a JSON array string IN THE STUDENT'S
 *     ORDER; a resumed session restores the saved sequence.
 *  5. ExamReviewPage: the submitted sequence renders in order + the
 *     reveal-gated expected sequence («الترتيب الصحيح»).
 */

// ---- shared api-client mocks (hoisted) — the online surfaces ----
const { getMock, postMock, putMock, deleteMock } = vi.hoisted(() => ({
  getMock: vi.fn(), postMock: vi.fn(), putMock: vi.fn(), deleteMock: vi.fn(),
}));

vi.mock('@/services/api-client', () => ({
  apiClient: {
    get: (...args: unknown[]) => getMock(...args),
    post: (...args: unknown[]) => postMock(...args),
    put: (...args: unknown[]) => putMock(...args),
    delete: (...args: unknown[]) => deleteMock(...args),
  },
}));

vi.mock('@/features/entitlements/services/entitlement-api', async () => {
  const actual = await vi.importActual<typeof import('@/features/entitlements/services/entitlement-api')>(
    '@/features/entitlements/services/entitlement-api'
  );
  return { ...actual, entitlementRequestConfig: async () => ({}) };
});

vi.mock('@/app/providers/useAuth', () => ({
  useAuth: () => ({ user: { fullName: 'طالب تجريبي', phone: '0999999999' } }),
}));

vi.mock('@/features/security/useContentProtection', () => ({
  useContentProtection: () => undefined,
  useAntiCopy: () => undefined,
  useDevToolsDetection: () => undefined,
  useWatermark: () => undefined,
  useScreenshotDetection: () => undefined,
}));

// ---- sonner toast spy (hoisted so the pages see the mock) ----
const { toastErrorMock } = vi.hoisted(() => ({ toastErrorMock: vi.fn() }));

vi.mock('sonner', () => ({
  toast: { message: vi.fn(), error: toastErrorMock, success: vi.fn(), info: vi.fn(), warning: vi.fn() },
}));

import {
  QuestionRow,
  type QuestionRowData,
  type QuestionRowProps,
} from '@/components/QuestionRow';
// W1b — the deterministic display shuffle (asserted verbatim in these tests).
import { deterministicOrderShuffle } from '@/features/questions/services/ordering';
import OfflineExamPage from '@/features/offline/OfflineExamPage';
import ExamPage from '@/features/exams/pages/ExamPage';
import ExamReviewPage from '@/features/exams/pages/ExamReviewPage';
import PracticePage from '@/features/practice/pages/PracticePage';

// =====================================================================
// fixtures
// =====================================================================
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

const W1B_PACKAGE_ID = 'w1b-pkg-1';
const W1B_QUESTION_ID = 'w1b-q1';
const W1B_OPTIONS = ['w1b-opt-1', 'w1b-opt-2', 'w1b-opt-3', 'w1b-opt-4'] as const;

function offlineReadyPayloadJson(payloadOverrides: Record<string, unknown> = {}): string {
  return JSON.stringify({
    phase: 'ready',
    payload: {
      packageId: W1B_PACKAGE_ID,
      subjectIds: ['sub-1'],
      expiresAt: '2027-01-01T00:00:00Z',
      questions: [
        {
          id: W1B_QUESTION_ID,
          text: 'رتّب خطوات إسعاف المصاب بالغصّة.',
          type: 'Ordering',
          difficulty: 'Medium',
          tags: ['emergency'],
          options: W1B_OPTIONS.map((id, index) => ({
            id,
            letter: String.fromCharCode(65 + index),
            text: `الخطوة ${index + 1}`,
          })),
        },
      ],
      pendingAnswers: [],
      ...payloadOverrides,
    },
  });
}

/** The rendered arrangement of an ordering board, as option-id list. */
function renderedOrder(prefix: string): string[] {
  return screen
    .getAllByTestId(new RegExp(`^${prefix}-order-item-`))
    .map((node) => node.getAttribute('data-testid')!.split('-order-item-')[1]);
}

/** The rendered slot numbers (1..N) of an ordering board, in document order. */
function renderedSlots(prefix: string): (string | null)[] {
  return screen
    .getAllByTestId(new RegExp(`^${prefix}-order-item-`))
    .map((node) => node.firstChild?.textContent ?? null);
}

beforeEach(() => {
  removeExamBridge();
  vi.clearAllMocks();
  sessionStorage.clear();
});

afterEach(() => {
  removeExamBridge();
  cleanup();
  vi.restoreAllMocks();
});

// =====================================================================
// 1) wrapper — the { kind: 'order' } structured capture + restore parse
// =====================================================================
describe('W1b wrapper (native-offline-exam.ts) — the ordered sequence shape', () => {
  it('serializes { kind: "order" } to the exact {"orderedOptionIds":[…]} JSON, order preserved', async () => {
    const structuredSpy = vi.fn<(questionId: string, answerJson: string, durationSeconds: number) => string>(() => 'recorded');
    installF4Bridge({ captureOfflineStructuredAnswer: structuredSpy });
    const { captureOfflineStructuredAnswer } = await import('@/utils/native-offline-exam');

    expect(
      captureOfflineStructuredAnswer(W1B_QUESTION_ID, { kind: 'order', optionIds: [W1B_OPTIONS[2], W1B_OPTIONS[0], W1B_OPTIONS[3]] }, 12),
    ).toBe('recorded');
    // The EXACT frozen wire shape — ids in THE STUDENT'S ORDER, nothing else.
    expect(structuredSpy).toHaveBeenCalledTimes(1);
    expect(structuredSpy.mock.calls[0][0]).toBe(W1B_QUESTION_ID);
    expect(structuredSpy.mock.calls[0][1]).toBe(`{"orderedOptionIds":["${W1B_OPTIONS[2]}","${W1B_OPTIONS[0]}","${W1B_OPTIONS[3]}"]}`);
    expect(structuredSpy.mock.calls[0][2]).toBe(12);
  });

  it('rejects duplicates, an empty sequence, an oversized sequence and junk ids — null, never a trimmed capture', async () => {
    installF4Bridge();
    const { captureOfflineStructuredAnswer } = await import('@/utils/native-offline-exam');

    expect(captureOfflineStructuredAnswer(W1B_QUESTION_ID, { kind: 'order', optionIds: [W1B_OPTIONS[0], W1B_OPTIONS[1], W1B_OPTIONS[0]] }, 0)).toBeNull();
    expect(captureOfflineStructuredAnswer(W1B_QUESTION_ID, { kind: 'order', optionIds: [] }, 0)).toBeNull();
    expect(
      captureOfflineStructuredAnswer(W1B_QUESTION_ID, { kind: 'order', optionIds: Array.from({ length: 65 }, (_, index) => `w1b-big-${index}`) }, 0),
    ).toBeNull();
    expect(captureOfflineStructuredAnswer(W1B_QUESTION_ID, { kind: 'order', optionIds: [W1B_OPTIONS[0], '   '] }, 0)).toBeNull();
    expect(captureOfflineStructuredAnswer('   ', { kind: 'order', optionIds: [W1B_OPTIONS[0]] }, 0)).toBeNull();
    // 64 distinct ids is the ceiling — still valid.
    expect(
      captureOfflineStructuredAnswer(W1B_QUESTION_ID, { kind: 'order', optionIds: Array.from({ length: 64 }, (_, index) => `w1b-max-${index}`) }, 0),
    ).toBe('recorded');
  });

  it('answers null in a plain browser (never a fake capture)', async () => {
    const { captureOfflineStructuredAnswer } = await import('@/utils/native-offline-exam');
    expect(captureOfflineStructuredAnswer(W1B_QUESTION_ID, { kind: 'order', optionIds: [W1B_OPTIONS[0]] }, 0)).toBeNull();
  });

  it('parses orderedOptionIds from pendingAnswers order-preserving and junk-tolerant', async () => {
    installExamBridge({
      getOfflineExamPayload: () =>
        offlineReadyPayloadJson({
          pendingAnswers: [
            { questionId: 'w1b-q1', orderedOptionIds: [W1B_OPTIONS[2], W1B_OPTIONS[0], W1B_OPTIONS[3], W1B_OPTIONS[1]] },
            { questionId: 'w1b-q2', orderedOptionIds: ['   ', W1B_OPTIONS[1], 'x'.repeat(300)] },
            { questionId: 'w1b-q3', orderedOptionIds: 'junk-not-an-array' },
            { questionId: 'w1b-q4', orderedOptionIds: [] },
            { questionId: 'w1b-q5', orderedOptionIds: Array.from({ length: 70 }, (_, index) => `w1b-restore-${index}`) },
          ],
        }),
    });
    const { getOfflineExamPayload } = await import('@/utils/native-offline-exam');
    const result = getOfflineExamPayload();
    expect(result).not.toBeNull();
    if (result!.phase !== 'ready') throw new Error('expected ready payload');
    const pending = result!.payload.pendingAnswers;
    // The student's exact sequence restores VERBATIM (order preserved).
    expect(pending[0].orderedOptionIds).toEqual([W1B_OPTIONS[2], W1B_OPTIONS[0], W1B_OPTIONS[3], W1B_OPTIONS[1]]);
    // Junk ids drop, the surviving order stays intact.
    expect(pending[1].orderedOptionIds).toEqual([W1B_OPTIONS[1]]);
    // A non-array / an empty list is ignored (the field stays absent).
    expect(pending[2].orderedOptionIds).toBeUndefined();
    expect(pending[3].orderedOptionIds).toBeUndefined();
    // Oversized lists are bounded to MAX_STRUCTURED_ITEMS, order preserved.
    expect(pending[4].orderedOptionIds).toHaveLength(64);
    expect(pending[4].orderedOptionIds![0]).toBe('w1b-restore-0');
    expect(pending[4].orderedOptionIds![63]).toBe('w1b-restore-63');
  });
});

// =====================================================================
// 2) QuestionRow — the ordering board
// =====================================================================
const ORDER_ROW_QUESTION: QuestionRowData = {
  id: 'q1',
  number: 1,
  text: 'رتّب خطوات الفحص السريري.',
  type: 'Ordering',
  options: [
    { id: 'o1', letter: 'A', text: 'الخطوة الأولى' },
    { id: 'o2', letter: 'B', text: 'الخطوة الثانية' },
    { id: 'o3', letter: 'C', text: 'الخطوة الثالثة' },
    { id: 'o4', letter: 'D', text: 'الخطوة الرابعة' },
  ],
};

const ROW_OPTION_IDS = ['o1', 'o2', 'o3', 'o4'];

const BASE_ROW_PROPS: QuestionRowProps = {
  question: ORDER_ROW_QUESTION,
  index: 0,
  total: 1,
  isAnswered: false,
  selected: [],
  orderable: true,
  orderShuffleSeed: 'q1:scope-1',
};

function renderOrderRow(props: Partial<QuestionRowProps> = {}) {
  const view = render(<QuestionRow {...BASE_ROW_PROPS} {...props} />);
  return {
    ...view,
    // A controlled parent feeds every emitted arrangement straight back in —
    // exactly how the pages wire orderedOptionIds/onOrderChange.
    rerenderRow: (next: Partial<QuestionRowProps> = {}) =>
      view.rerender(<QuestionRow {...BASE_ROW_PROPS} {...props} {...next} />),
  };
}

describe('W1b QuestionRow — the ordering board', () => {
  it('renders NUMBERED slots 1..N in the deterministic seed order (never the payload order)', () => {
    renderOrderRow();

    const expected = deterministicOrderShuffle(ROW_OPTION_IDS, 'q1:scope-1');
    // The seeded shuffle is NOT the payload/authoring order — displaying that
    // would display the expected sequence (the answer).
    expect(expected).not.toEqual(ROW_OPTION_IDS);
    expect(renderedOrder('question-row')).toEqual(expected);
    expect(renderedSlots('question-row')).toEqual(['1', '2', '3', '4']);
    // No radio/checkbox options render — the board replaces them.
    expect(screen.queryByTestId('question-row-option-o1')).toBeNull();
  });

  it('up/down moves emit the FULL new arrangement; a controlled arrangement renders verbatim', () => {
    const onOrderChange = vi.fn();
    // Controlled state: the parent's captured arrangement renders verbatim.
    const view = renderOrderRow({ orderedOptionIds: ['o1', 'o4', 'o2', 'o3'], onOrderChange });
    expect(renderedOrder('question-row')).toEqual(['o1', 'o4', 'o2', 'o3']);

    // Move o4 (slot 2) UP → emits the full arrangement with o4 first.
    fireEvent.click(screen.getByTestId('question-row-order-up-o4'));
    expect(onOrderChange).toHaveBeenCalledTimes(1);
    expect(onOrderChange).toHaveBeenCalledWith(['o4', 'o1', 'o2', 'o3']);

    // The parent feeds the new arrangement back (the controlled contract) and
    // the NEXT move builds on it: o1 (slot 2) DOWN → o1 after o2.
    view.rerenderRow({ orderedOptionIds: onOrderChange.mock.calls[0][0] });
    fireEvent.click(screen.getByTestId('question-row-order-down-o1'));
    expect(onOrderChange).toHaveBeenCalledTimes(2);
    expect(onOrderChange).toHaveBeenLastCalledWith(['o4', 'o2', 'o1', 'o3']);
  });

  it('disables the up button on the first slot and the down button on the last slot', () => {
    renderOrderRow();
    const order = renderedOrder('question-row');
    expect(order).toEqual(deterministicOrderShuffle(ROW_OPTION_IDS, 'q1:scope-1'));

    // First slot: up disabled, down enabled.
    expect(screen.getByTestId(`question-row-order-up-${order[0]}`)).toBeDisabled();
    expect(screen.getByTestId(`question-row-order-down-${order[0]}`)).not.toBeDisabled();
    // Middle slots: both enabled.
    expect(screen.getByTestId(`question-row-order-up-${order[1]}`)).not.toBeDisabled();
    expect(screen.getByTestId(`question-row-order-down-${order[1]}`)).not.toBeDisabled();
    // Last slot: down disabled, up enabled.
    expect(screen.getByTestId(`question-row-order-up-${order[3]}`)).not.toBeDisabled();
    expect(screen.getByTestId(`question-row-order-down-${order[3]}`)).toBeDisabled();
    // Accessible move buttons: real <button>s with the Arabic aria-labels —
    // one up + one down per item.
    expect(screen.getAllByRole('button', { name: 'انقل لأعلى' })).toHaveLength(4);
    expect(screen.getAllByRole('button', { name: 'انقل لأسفل' })).toHaveLength(4);
  });

  it('same seed → the same order across remounts; a different seed → a different order', () => {
    const firstSeedOrder = deterministicOrderShuffle(ROW_OPTION_IDS, 'q1:scope-1');
    const secondSeedOrder = deterministicOrderShuffle(ROW_OPTION_IDS, 'q1:scope-2');
    expect(secondSeedOrder).not.toEqual(firstSeedOrder); // the seeds genuinely differ

    const { unmount } = renderOrderRow();
    expect(renderedOrder('question-row')).toEqual(firstSeedOrder);
    unmount();

    // Remount with the SAME seed: the identical order (stable, no randomness).
    renderOrderRow();
    expect(renderedOrder('question-row')).toEqual(firstSeedOrder);
    cleanup();

    // A different seed (a different scope): a different arrangement.
    renderOrderRow({ orderShuffleSeed: 'q1:scope-2' });
    expect(renderedOrder('question-row')).toEqual(secondSeedOrder);
  });

  it('review mode renders the submitted sequence in order + the expected sequence (reveal-gated), no move buttons', () => {
    renderOrderRow({
      readOnly: true,
      orderedOptionIds: ['o2', 'o3', 'o1', 'o4'],
      showCorrectAnswers: true,
      reviewOrderedCorrectIds: ['o1', 'o2', 'o3', 'o4'],
    });

    // The submitted sequence renders in order, numbered 1..N.
    expect(renderedOrder('question-row')).toEqual(['o2', 'o3', 'o1', 'o4']);
    expect(renderedSlots('question-row')).toEqual(['1', '2', '3', '4']);
    // Read-only: no move buttons at all.
    expect(screen.queryByTestId('question-row-order-up-o2')).toBeNull();
    expect(screen.queryByTestId('question-row-order-down-o2')).toBeNull();
    // The expected sequence renders as «الترتيب الصحيح».
    const correct = screen.getByTestId('question-row-order-correct-q1');
    expect(correct).toHaveTextContent('الترتيب الصحيح');
    expect(correct.textContent).toContain('الخطوة الأولى');
  });
});

// =====================================================================
// 3) OfflineExamPage — the offline ordered capture
// =====================================================================
function renderOfflineExamPage(packageId: string = W1B_PACKAGE_ID): void {
  render(
    <MemoryRouter initialEntries={[`/offline-exam/${packageId}`]}>
      <Routes>
        <Route path="/offline-exam/:packageId" element={<OfflineExamPage />} />
      </Routes>
    </MemoryRouter>,
  );
}

describe('W1b OfflineExamPage — the ordered offline capture', () => {
  it('captures { kind: "order" } on the FIRST move, with the moved sequence', async () => {
    const structuredSpy = vi.fn<(questionId: string, answerJson: string, durationSeconds: number) => string>(() => 'recorded');
    installF4Bridge({ getOfflineExamPayload: () => offlineReadyPayloadJson(), captureOfflineStructuredAnswer: structuredSpy });
    renderOfflineExamPage();
    await screen.findByTestId('offline-exam-list');

    // The unanswered row displays the deterministic package-seeded shuffle.
    const initialOrder = deterministicOrderShuffle([...W1B_OPTIONS], `${W1B_QUESTION_ID}:${W1B_PACKAGE_ID}`);
    expect(initialOrder).not.toEqual([...W1B_OPTIONS]); // never the payload order
    expect(renderedOrder('offline-exam')).toEqual(initialOrder);

    // Move the FIRST item down → the capture carries the moved arrangement.
    fireEvent.click(screen.getByTestId(`offline-exam-order-down-${initialOrder[0]}`));
    expect(structuredSpy).toHaveBeenCalledTimes(1);
    expect(structuredSpy.mock.calls[0][0]).toBe(W1B_QUESTION_ID);
    const expectedArrangement = [initialOrder[1], initialOrder[0], initialOrder[2], initialOrder[3]];
    expect(JSON.parse(structuredSpy.mock.calls[0][1])).toEqual({ orderedOptionIds: expectedArrangement });

    // The board re-renders in the moved order and the arrangement counts as answered.
    expect(renderedOrder('offline-exam')).toEqual(expectedArrangement);
    expect(screen.getByRole('progressbar')).toHaveAttribute('aria-valuenow', '1');
  });

  it('restores a pending orderedOptionIds draft as the saved arrangement', async () => {
    installF4Bridge({
      getOfflineExamPayload: () =>
        offlineReadyPayloadJson({
          pendingAnswers: [{ questionId: W1B_QUESTION_ID, orderedOptionIds: [W1B_OPTIONS[2], W1B_OPTIONS[0], W1B_OPTIONS[3], W1B_OPTIONS[1]] }],
        }),
    });
    renderOfflineExamPage();
    await screen.findByTestId('offline-exam-list');

    // The saved sequence renders VERBATIM (never the seeded shuffle).
    expect(renderedOrder('offline-exam')).toEqual([W1B_OPTIONS[2], W1B_OPTIONS[0], W1B_OPTIONS[3], W1B_OPTIONS[1]]);
    expect(renderedSlots('offline-exam')).toEqual(['1', '2', '3', '4']);
    expect(screen.getByRole('progressbar')).toHaveAttribute('aria-valuenow', '1');
  });

  it('an OLD bridge build (no structured method) degrades to a page-state draft — never a fake capture', async () => {
    const legacySpy = vi.fn<(questionId: string, optionId: string, durationSeconds: number) => string>(() => 'recorded');
    installExamBridge({
      getOfflineExamPayload: () => offlineReadyPayloadJson(),
      captureOfflineAnswer: legacySpy, // the pre-F4 four-method surface only
    });
    renderOfflineExamPage();
    await screen.findByTestId('offline-exam-list');

    const initialOrder = deterministicOrderShuffle([...W1B_OPTIONS], `${W1B_QUESTION_ID}:${W1B_PACKAGE_ID}`);
    fireEvent.click(screen.getByTestId(`offline-exam-order-up-${initialOrder[1]}`));

    // The arrangement stays a live page-state draft (the student can still work)…
    expect(renderedOrder('offline-exam')).toEqual([initialOrder[1], initialOrder[0], initialOrder[2], initialOrder[3]]);
    // …but NOTHING is captured — no legacy single-option fallback (a sequence
    // cannot ride it), no error toast (the honest essay-style degradation).
    expect(legacySpy).not.toHaveBeenCalled();
    expect(toastErrorMock).not.toHaveBeenCalled();
  });

  it('a denied capture reverts the move and toasts (the handleSelect contract)', async () => {
    installF4Bridge({
      getOfflineExamPayload: () => offlineReadyPayloadJson(),
      captureOfflineStructuredAnswer: () => 'denied',
    });
    renderOfflineExamPage();
    await screen.findByTestId('offline-exam-list');

    const initialOrder = deterministicOrderShuffle([...W1B_OPTIONS], `${W1B_QUESTION_ID}:${W1B_PACKAGE_ID}`);
    fireEvent.click(screen.getByTestId(`offline-exam-order-down-${initialOrder[0]}`));

    expect(toastErrorMock).toHaveBeenCalled();
    // The move reverted — the displayed arrangement is the pre-move one.
    expect(renderedOrder('offline-exam')).toEqual(initialOrder);
  });
});

// =====================================================================
// 4a) ExamPage — the ordered online exam answer
// =====================================================================
const EXAM_SESSION_ORDERING = {
  sessionId: 'es2', examId: 'ex1', examTitle: 'اختبار الترتيب', status: 'InProgress',
  totalQuestions: 1, durationMinutes: 30,
  startedAt: new Date().toISOString(), expiresAt: new Date(Date.now() + 30 * 60_000).toISOString(),
  currentQuestionOrder: 0,
  questions: [
    {
      id: 'sq2', sourceQuestionId: 'q2', number: 1, type: 'Ordering',
      text: 'رتّب خطوات سحب عينة الدم.', textHtml: null,
      options: [
        { id: 'so1', letter: 'A', text: 'ربط الشريط', textHtml: null, imageUrl: null },
        { id: 'so2', letter: 'B', text: 'تعقيم الموضع', textHtml: null, imageUrl: null },
        { id: 'so3', letter: 'C', text: 'إدخال الإبرة', textHtml: null, imageUrl: null },
      ],
      images: [], savedAnswer: null as string | null,
    },
  ],
};

function stubExamApi(session = EXAM_SESSION_ORDERING): void {
  postMock.mockImplementation(async (url: string) => {
    if (url.includes('/exams/ex1/start')) return { data: session };
    return { data: {} };
  });
  putMock.mockImplementation(async () => ({
    data: {
      sessionId: session.sessionId, questionId: 'sq2', savedAnswer: null, answeredQuestions: 1,
      currentQuestionOrder: 0, expiresAt: session.expiresAt, status: 'InProgress',
    },
  }));
  getMock.mockImplementation(async () => ({ data: {} }));
}

function renderExamPage(): void {
  render(
    <MemoryRouter initialEntries={['/exams/ex1']}>
      <Routes>
        <Route path="/exams/:examId" element={<ExamPage />} />
      </Routes>
    </MemoryRouter>,
  );
}

describe('W1b ExamPage — the ordered online exam answer', () => {
  it('autosaves every arrangement change as the JSON array string IN THE STUDENT\'S ORDER', async () => {
    stubExamApi();
    renderExamPage();
    await screen.findByTestId('exam-list');

    // The unanswered row displays the session-seeded shuffle (never the payload order).
    const initialOrder = deterministicOrderShuffle(['so1', 'so2', 'so3'], 'sq2:es2');
    expect(initialOrder).not.toEqual(['so1', 'so2', 'so3']);
    expect(renderedOrder('exam')).toEqual(initialOrder);

    // Move so2 (slot 2) up → the moved arrangement autosaves through the SAME
    // saveAnswer call the multi-select path uses.
    fireEvent.click(screen.getByTestId(`exam-order-up-${initialOrder[1]}`));
    const expectedArrangement = [initialOrder[1], initialOrder[0], initialOrder[2]];
    await waitFor(() => {
      expect(putMock).toHaveBeenCalledWith(
        `/exams/sessions/${EXAM_SESSION_ORDERING.sessionId}/questions/sq2/answer`,
        { questionId: 'sq2', answer: JSON.stringify(expectedArrangement), currentQuestionOrder: 0, clearAnswer: false },
        expect.anything(),
      );
    });
    expect(renderedOrder('exam')).toEqual(expectedArrangement);
  });

  it('restores a saved ordered answer (a JSON array string) in the saved order', async () => {
    stubExamApi({
      ...EXAM_SESSION_ORDERING,
      questions: [{ ...EXAM_SESSION_ORDERING.questions[0], savedAnswer: '["so3","so1","so2"]' }],
    });
    renderExamPage();
    await screen.findByTestId('exam-list');

    // The resumed arrangement renders VERBATIM — order preserved end-to-end.
    expect(renderedOrder('exam')).toEqual(['so3', 'so1', 'so2']);
    expect(renderedSlots('exam')).toEqual(['1', '2', '3']);
  });
});

// =====================================================================
// 4b) PracticePage — the ordered practice answer
// =====================================================================
const PRACTICE_ORDERING_QUESTIONS = [
  {
    id: 'pq1', number: 1, text: 'رتّب مراحل تطور المرض.', textHtml: null,
    type: 'Ordering', difficulty: 'Medium', paragraphTag: null, lectureTitle: 'محاضرة الأمراض',
    options: [
      { id: 'po1', letter: 'A', text: 'المرحلة الأولى', imageUrl: null },
      { id: 'po2', letter: 'B', text: 'المرحلة الثانية', imageUrl: null },
      { id: 'po3', letter: 'C', text: 'المرحلة الثالثة', imageUrl: null },
    ],
    images: [],
  },
];

const PRACTICE_START_ORDERING = {
  sessionId: 'ps1', anchorExamModelId: 'ex1', created: true, status: 'InProgress',
  startedAt: '2026-01-01T00:00:00Z', lastAccessedAt: '2026-01-01T00:00:00Z', score: null,
  totalQuestions: 1, questions: PRACTICE_ORDERING_QUESTIONS, answers: [] as unknown[],
};

const PRACTICE_ANSWER_RESULT = {
  sessionId: 'ps1', questionId: 'pq1', isCorrect: false, answeredCount: 1, totalQuestions: 1,
  score: null, status: 'InProgress', correctOptionIds: null, correctAnswerText: null,
  explanation: null, explanationHtml: null, reference: null,
};

const PRACTICE_PROGRESS = {
  sessionId: 'ps1', examModelId: 'ex1', status: 'InProgress', totalQuestions: 1,
  answeredCount: 1, correctCount: 0, wrongCount: 1, ungradedCount: 0,
  completionPercent: 100, score: null, startedAt: '2026-01-01T00:00:00Z', lastAccessedAt: '2026-01-01T00:00:00Z',
};

function stubPracticeApi(start: Record<string, unknown> = PRACTICE_START_ORDERING): void {
  postMock.mockImplementation(async (url: string) => {
    if (url.includes('/practice/categorized/s1/start')) return { data: start };
    return { data: {} };
  });
  putMock.mockImplementation(async (url: string) => {
    if (url.includes('/practice/ps1/answer')) return { data: PRACTICE_ANSWER_RESULT };
    return { data: {} };
  });
  getMock.mockImplementation(async (url: string) => {
    if (url.includes('/subjects/my-subjects')) return { data: [{ id: 's1', slug: 'باطنة', nameAr: 'الباطنة', contentScopes: ['QuestionsExams'] }] };
    if (url.includes('/practice/ps1/progress')) return { data: PRACTICE_PROGRESS };
    return { data: {} };
  });
  deleteMock.mockResolvedValue({ status: 204 });
}

function renderPracticePage(): void {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <QueryClientProvider client={queryClient}>
      <MemoryRouter initialEntries={['/practice/categorized/s1']}>
        <Routes>
          <Route path="/practice/categorized/:subjectId" element={<PracticePage />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe('W1b PracticePage — the ordered practice answer', () => {
  it('submits the ordered JSON array string through the existing answer path (confirm-gated)', async () => {
    stubPracticeApi();
    renderPracticePage();
    await screen.findByTestId('practice-list');

    // The confirm gate: no captured arrangement yet → disabled.
    expect(screen.getByTestId('practice-confirm-pq1')).toBeDisabled();

    // The unanswered row displays the practice-session-seeded shuffle.
    const initialOrder = deterministicOrderShuffle(['po1', 'po2', 'po3'], 'pq1:ps1');
    expect(renderedOrder('practice')).toEqual(initialOrder);

    // Move the first item down, then confirm.
    fireEvent.click(screen.getByTestId(`practice-order-down-${initialOrder[0]}`));
    const expectedArrangement = [initialOrder[1], initialOrder[0], initialOrder[2]];
    expect(screen.getByTestId('practice-confirm-pq1')).not.toBeDisabled();
    fireEvent.click(screen.getByTestId('practice-confirm-pq1'));

    await waitFor(() => {
      expect(putMock).toHaveBeenCalledWith(
        '/practice/ps1/answer',
        expect.objectContaining({ questionId: 'pq1', selectedAnswer: JSON.stringify(expectedArrangement) }),
        expect.anything(),
      );
    });
  });

  it('restores a resumed session\'s ordered answer as the saved arrangement', async () => {
    stubPracticeApi({
      ...PRACTICE_START_ORDERING,
      answers: [{ questionId: 'pq1', sortOrder: 0, selectedAnswer: '["po1","po3","po2"]', isCorrect: false, answeredAt: '2026-01-01T00:00:00Z' }],
    });
    renderPracticePage();
    await screen.findByTestId('practice-list');

    // The saved sequence renders VERBATIM + the previously-answered banner.
    expect(renderedOrder('practice')).toEqual(['po1', 'po3', 'po2']);
    expect(screen.getByText('أجبت هذا السؤال سابقاً')).toBeTruthy();
  });
});

// =====================================================================
// 5) ExamReviewPage — the ordered review display
// =====================================================================
const EXAM_REVIEW_ORDERING = {
  sessionId: 'rv1', showCorrectAnswers: true, showExplanations: false,
  questions: [
    {
      id: 'rq1', sourceQuestionId: 'q1', number: 1, type: 'Ordering',
      text: 'رتّب خطوات الغسل الجراحي.',
      options: [
        { id: 'ro1', letter: 'A', text: 'الخطوة الأولى', isCorrect: true, isUserAnswer: true },
        { id: 'ro2', letter: 'B', text: 'الخطوة الثانية', isCorrect: true, isUserAnswer: true },
        { id: 'ro3', letter: 'C', text: 'الخطوة الثالثة', isCorrect: true, isUserAnswer: true },
      ],
      userAnswer: '["ro2","ro3","ro1"]',
      correctAnswer: '["ro1","ro2","ro3"]',
      isCorrect: false,
      explanation: null,
    },
  ],
};

describe('W1b ExamReviewPage — the ordered review display', () => {
  it('renders the submitted sequence in order + the expected sequence (reveal-gated)', async () => {
    getMock.mockImplementation(async (url: string) => {
      if (url.includes('/exams/sessions/rv1/review')) return { data: EXAM_REVIEW_ORDERING };
      return { data: {} };
    });
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={queryClient}>
        <MemoryRouter initialEntries={['/exams/rv1/review']}>
          <Routes>
            <Route path="/exams/:sessionId/review" element={<ExamReviewPage />} />
          </Routes>
        </MemoryRouter>
      </QueryClientProvider>,
    );

    await screen.findByTestId('review-list');
    // The submitted sequence renders in the recorded order (not the payload order).
    expect(renderedOrder('review')).toEqual(['ro2', 'ro3', 'ro1']);
    expect(renderedSlots('review')).toEqual(['1', '2', '3']);
    // No move buttons in review.
    expect(screen.queryByTestId('review-order-up-ro2')).toBeNull();
    // The expected sequence («الترتيب الصحيح») renders as the numbered reveal.
    const correct = screen.getByTestId('review-order-correct-rq1');
    expect(correct).toHaveTextContent('الترتيب الصحيح');
    expect(correct.textContent?.indexOf('الخطوة الأولى')).toBeLessThan(correct.textContent?.indexOf('الخطوة الثانية') ?? -1);
  });
});
