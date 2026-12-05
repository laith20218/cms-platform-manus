import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, fireEvent } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';

/**
 * Wave 3 (UX 2A) — offline exam player regression suite.
 *
 * Locks:
 *  1. Wrapper (native-offline-exam.ts): feature-detect in a plain browser,
 *     ready/loading/denied phase parsing, malformed payloads and throwing
 *     bridges → null (fail closed), arg validation on capture/submit, the
 *     exact Arabic sync-message map.
 *  2. OfflineExamPage: honest browser state without the bridge; a ready
 *     payload renders the shared QuestionRow rows; selection captures through
 *     the bridge with the right ids + a non-negative duration; a deny reverts
 *     the selection; the submit flow polls the sync status and surfaces the
 *     Arabic success message; denied/malformed payloads fail closed.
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

function removeExamBridge(): void {
  delete (globalThis as unknown as MutableGlobal).CmsOfflineExam;
}

const PACKAGE_ID = '55555555-5555-5555-5555-555555555555';
const QUESTION_ID = '11111111-2222-4333-8444-555555555555';
const OPTION_A = 'aaaaaaaa-1111-4222-8333-444444444444';
const OPTION_B = 'bbbbbbbb-1111-4222-8333-444444444444';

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
      ],
      pendingAnswers: [],
      ...payloadOverrides,
    },
  });
}

// ---- F3 (contentVersion 2) — the content-complete camelCase payload fixtures ----
const MULTI_QUESTION_ID = '22222222-3333-4444-8555-666666666666';
const MATCH_QUESTION_ID = '33333333-4444-5555-8666-777777777777';
const ESSAY_QUESTION_ID = '44444444-5555-6666-8777-888888888888';
const OMITTED_QUESTION_ID = '55555555-6666-7777-8888-999999999999';
const MULTI_OPTION_A = 'aaaa1111-2222-4333-8444-555555555555';
const MULTI_OPTION_B = 'bbbb2222-3333-4444-8555-666666666666';
const MULTI_OPTION_C = 'cccc3333-4444-5555-8666-777777777777';
const OMITTED_OPTION_A = 'dddd4444-5555-6666-8777-888888888888';
const OMITTED_OPTION_B = 'eeee5555-6666-7777-8888-999999999999';
const IMAGE_ID = 'ffff6666-7777-8888-9999-000000000000';
const OPTION_IMAGE_URL = 'data:image/png;base64,QUJD';
const QUESTION_IMAGE_URL = 'data:image/png;base64,iVBORw0KGgo=';

/** The full contentVersion-2 question set — one question per payload type. */
function v2Questions(): unknown[] {
  return [
    {
      // Mcq — every content field the server freezes in contentVersion 2.
      id: QUESTION_ID,
      text: 'ما هو العرض الكلاسيكي لاحتشاء العضلة القلبية؟',
      textHtml: '<p>ما هو العرض الكلاسيكي لاحتشاء العضلة القلبية؟</p>',
      type: 'Mcq',
      difficulty: 'Medium',
      year: 2024,
      tags: ['cardiology'],
      paragraphTag: 'فسيولوجيا القلب',
      reference: 'Guyton — الفصل 9',
      explanation: 'الألم الصدري الضاغط هو العرض الكلاسيكي لاحتشاء العضلة القلبية.',
      explanationHtml: '<p>الألم الصدري الضاغط هو العرض الكلاسيكي.</p>',
      matching: null,
      options: [
        { id: OPTION_A, letter: 'A', text: 'ألم صدري ضاغط', textHtml: '<p>ألم صدري ضاغط</p>', imageUrl: OPTION_IMAGE_URL },
        { id: OPTION_B, letter: 'B', text: 'طنين في الأذن', textHtml: null, imageUrl: null },
      ],
      images: [
        { id: IMAGE_ID, imageUrl: QUESTION_IMAGE_URL, altText: 'مخطط القلب الكهربائي', caption: 'الشكل 1', sortOrder: 0 },
      ],
      omittedImageCount: 0,
    },
    {
      // MultipleSelect — the checkbox set + its full-set hint.
      id: MULTI_QUESTION_ID,
      text: 'ما هي الأدوية التي تُعطى قبل القسطرة؟',
      type: 'MultipleSelect',
      difficulty: 'Hard',
      year: 2023,
      tags: ['pharmacology'],
      paragraphTag: null,
      reference: null,
      explanation: 'الأسبرين والكلوبيدوغريل معاً قبل القسطرة.',
      explanationHtml: null,
      matching: null,
      options: [
        { id: MULTI_OPTION_A, letter: 'A', text: 'الأسبرين', textHtml: null, imageUrl: null },
        { id: MULTI_OPTION_B, letter: 'B', text: 'الكلوبيدوغريل', textHtml: null, imageUrl: null },
        { id: MULTI_OPTION_C, letter: 'C', text: 'الميتفورمين', textHtml: null, imageUrl: null },
      ],
      images: [],
      omittedImageCount: 0,
    },
    {
      // Matching — options may be EMPTY; the board is the answer surface.
      id: MATCH_QUESTION_ID,
      text: 'صل كل عضلة بعصبها.',
      type: 'Matching',
      difficulty: 'Medium',
      year: 2022,
      tags: ['anatomy'],
      paragraphTag: null,
      reference: 'مرجع التشريح',
      explanation: 'كل عضلة تُعصَّب من العصب المقابل لها.',
      explanationHtml: null,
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
        promptNumbering: null,
        targetNumbering: null,
      },
      options: [],
      images: [],
      omittedImageCount: 0,
    },
    {
      // Essay — NO options are required (the free text is the answer).
      id: ESSAY_QUESTION_ID,
      text: 'اشرح الفيزيولوجيا المرضية للوذمة الرئوية.',
      type: 'Essay',
      difficulty: 'Hard',
      year: 2024,
      tags: ['physiology'],
      paragraphTag: null,
      reference: 'Guyton — الفصل 14',
      explanation: 'ارتفاع الضغط الشعري الرئوي يدفع السوائل نحو الحيز البيني.',
      explanationHtml: null,
      matching: null,
      options: [],
      images: [],
      omittedImageCount: 0,
    },
    {
      // Mcq whose images the server OMITTED (unfetchable/oversized) — honest note.
      id: OMITTED_QUESTION_ID,
      text: 'سؤال لم تُدرج صوره دون اتصال.',
      type: 'Mcq',
      difficulty: 'Easy',
      year: null,
      tags: ['radiology'],
      paragraphTag: null,
      reference: null,
      explanation: 'شرح مختصر لسؤال الصور المفقودة.',
      explanationHtml: null,
      matching: null,
      options: [
        { id: OMITTED_OPTION_A, letter: 'A', text: 'الاحتمال الأول', textHtml: null, imageUrl: null },
        { id: OMITTED_OPTION_B, letter: 'B', text: 'الاحتمال الثاني', textHtml: null, imageUrl: null },
      ],
      images: [],
      omittedImageCount: 2,
    },
  ];
}

function v2ReadyPayloadJson(payloadOverrides: Record<string, unknown> = {}): string {
  return JSON.stringify({
    phase: 'ready',
    payload: {
      packageId: PACKAGE_ID,
      subjectIds: ['sub-1'],
      expiresAt: '2027-01-01T00:00:00Z',
      questions: v2Questions(),
      pendingAnswers: [],
      ...payloadOverrides,
    },
  });
}

// ---- sonner toast spy (hoisted so the page sees the mock) ----
const { toastSuccessMock, toastErrorMock } = vi.hoisted(() => ({
  toastSuccessMock: vi.fn(),
  toastErrorMock: vi.fn(),
}));

vi.mock('sonner', () => ({
  toast: { message: vi.fn(), error: toastErrorMock, success: toastSuccessMock, info: vi.fn(), warning: vi.fn() },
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
// 1) wrapper — feature-detect + phase parsing + fail-closed validation
// ---------------------------------------------------------------------
describe('offline exam wrapper (native-offline-exam.ts)', () => {
  it('stays inactive in a plain browser — every helper answers null', async () => {
    const {
      isOfflineExamBridgeActive,
      getOfflineExamPayload,
      captureOfflineAnswer,
      submitOfflineExam,
      getOfflineExamSyncStatus,
    } = await import('@/utils/native-offline-exam');
    expect(isOfflineExamBridgeActive()).toBe(false);
    expect(getOfflineExamPayload()).toBeNull();
    expect(captureOfflineAnswer(QUESTION_ID, OPTION_A, 0)).toBeNull();
    expect(submitOfflineExam()).toBeNull();
    expect(getOfflineExamSyncStatus()).toBeNull();
  });

  it('parses the loading and denied phases verbatim', async () => {
    installExamBridge({ getOfflineExamPayload: () => '{"phase":"loading"}' });
    const { getOfflineExamPayload } = await import('@/utils/native-offline-exam');
    expect(getOfflineExamPayload()).toEqual({ phase: 'loading' });

    installExamBridge({ getOfflineExamPayload: () => '{"phase":"denied","code":"denied_session"}' });
    expect(getOfflineExamPayload()).toEqual({ phase: 'denied', code: 'denied_session' });
  });

  it('parses a ready payload with every validated field', async () => {
    installExamBridge({
      getOfflineExamPayload: () =>
        readyPayloadJson({ subjectIds: ['  sub-1  ', 'sub-2'], pendingAnswers: [{ questionId: QUESTION_ID, selectedOptionId: OPTION_B }] }),
    });
    const { getOfflineExamPayload } = await import('@/utils/native-offline-exam');
    const result = getOfflineExamPayload();
    expect(result).not.toBeNull();
    expect(result!.phase).toBe('ready');
    if (result!.phase !== 'ready') return;
    // subjectIds are trimmed; every required field survives validation.
    expect(result!.payload).toMatchObject({
      packageId: PACKAGE_ID,
      subjectIds: ['sub-1', 'sub-2'],
      expiresAt: '2027-01-01T00:00:00Z',
      pendingAnswers: [{ questionId: QUESTION_ID, selectedOptionId: OPTION_B }],
    });
    expect(result!.payload.questions).toHaveLength(1);
    expect(result!.payload.questions[0]).toMatchObject({
      id: QUESTION_ID,
      text: 'ما هو العرض الكلاسيكي لاحتشاء العضلة القلبية؟',
      type: 'Mcq',
      difficulty: 'medium',
      tags: ['cardiology'],
    });
    expect(result!.payload.questions[0].options).toEqual([
      { id: OPTION_A, letter: 'A', text: 'ألم صدري ضاغط' },
      { id: OPTION_B, letter: 'B', text: 'طنين في الأذن' },
    ]);
  });

  it('fails closed on malformed payloads (broken JSON, bad fields, junk phases)', async () => {
    const { getOfflineExamPayload } = await import('@/utils/native-offline-exam');
    const malformed = [
      '{not-json',                                        // broken JSON
      '""',                                               // not an object
      '{"phase":"weird"}',                                // unknown phase
      '{"phase":"ready"}',                                // missing payload
      '{"phase":"ready","payload":{}}',                   // missing packageId/questions
      '{"phase":"ready","payload":{"packageId":"p","expiresAt":"not-a-date","questions":[]}}', // junk expiry + no questions
      readyPayloadJson({ packageId: '   ' }),             // blank id
      readyPayloadJson({ questions: [] }),                // empty question list
      readyPayloadJson({                                  // blank question text
        questions: [{ id: QUESTION_ID, text: '   ', type: 'Mcq', options: [{ id: OPTION_A, letter: 'A', text: 'x' }] }],
      }),
      readyPayloadJson({                                  // empty options
        questions: [{ id: QUESTION_ID, text: 'سؤال', type: 'Mcq', options: [] }],
      }),
      readyPayloadJson({                                  // malformed option (no text)
        questions: [{ id: QUESTION_ID, text: 'سؤال', type: 'Mcq', options: [{ id: OPTION_A, letter: 'A' }] }],
      }),
      // F3 (contentVersion 2) — the per-type malformed matrix:
      readyPayloadJson({                                  // missing question id
        questions: [{ text: 'سؤال', type: 'Mcq', options: [{ id: OPTION_A, letter: 'A', text: 'x' }] }],
      }),
      readyPayloadJson({                                  // missing question text
        questions: [{ id: QUESTION_ID, type: 'Mcq', options: [{ id: OPTION_A, letter: 'A', text: 'x' }] }],
      }),
      readyPayloadJson({                                  // Matching with < 2 prompts
        questions: [{
          id: QUESTION_ID, text: 'سؤال', type: 'Matching', options: [],
          matching: {
            prompts: [{ id: 'p1', text: 'أ', sortOrder: 0 }],
            targets: [{ id: 't1', text: 'ب', sortOrder: 0 }, { id: 't2', text: 'ج', sortOrder: 1 }],
          },
        }],
      }),
      readyPayloadJson({                                  // Matching with < 2 targets
        questions: [{
          id: QUESTION_ID, text: 'سؤال', type: 'Matching', options: [],
          matching: {
            prompts: [{ id: 'p1', text: 'أ', sortOrder: 0 }, { id: 'p2', text: 'ب', sortOrder: 1 }],
            targets: [{ id: 't1', text: 'ج', sortOrder: 0 }],
          },
        }],
      }),
      readyPayloadJson({                                  // Matching with a malformed item (no text)
        questions: [{
          id: QUESTION_ID, text: 'سؤال', type: 'Matching', options: [],
          matching: {
            prompts: [{ id: 'p1', sortOrder: 0 }, { id: 'p2', text: 'ب', sortOrder: 1 }],
            targets: [{ id: 't1', text: 'ج', sortOrder: 0 }, { id: 't2', text: 'د', sortOrder: 1 }],
          },
        }],
      }),
      readyPayloadJson({                                  // Matching question with NO board
        questions: [{ id: QUESTION_ID, text: 'سؤال', type: 'Matching', options: [] }],
      }),
      readyPayloadJson({                                  // Matching with a junk board
        questions: [{ id: QUESTION_ID, text: 'سؤال', type: 'Matching', options: [], matching: { prompts: 'not-a-list' } }],
      }),
      readyPayloadJson({                                  // option image that is NOT an inlined data: URL
        questions: [{
          id: QUESTION_ID, text: 'سؤال', type: 'Mcq',
          options: [{ id: OPTION_A, letter: 'A', text: 'x', imageUrl: 'https://evil.example/pixel.png' }],
        }],
      }),
      readyPayloadJson({                                  // question image that is NOT an inlined data: URL
        questions: [{
          id: QUESTION_ID, text: 'سؤال', type: 'Mcq',
          options: [{ id: OPTION_A, letter: 'A', text: 'x' }],
          images: [{ id: IMAGE_ID, imageUrl: 'https://evil.example/x.png', sortOrder: 0 }],
        }],
      }),
      readyPayloadJson({                                  // oversized inlined image (above the display cap)
        questions: [{
          id: QUESTION_ID, text: 'سؤال', type: 'Mcq',
          options: [{ id: OPTION_A, letter: 'A', text: 'x' }],
          images: [{ id: IMAGE_ID, imageUrl: `data:image/png;base64,${'A'.repeat(2_000_001)}`, sortOrder: 0 }],
        }],
      }),
    ];
    for (const raw of malformed) {
      installExamBridge({ getOfflineExamPayload: () => raw });
      expect(getOfflineExamPayload(), `payload must fail closed: ${raw.slice(0, 60)}`).toBeNull();
    }
  });

  it('parses a contentVersion-2 payload with every content field (Essay + Matching without options)', async () => {
    installExamBridge({ getOfflineExamPayload: () => v2ReadyPayloadJson() });
    const { getOfflineExamPayload } = await import('@/utils/native-offline-exam');
    const result = getOfflineExamPayload();
    expect(result).not.toBeNull();
    expect(result!.phase).toBe('ready');
    if (result!.phase !== 'ready') return;
    const questions = result!.payload.questions;
    expect(questions).toHaveLength(5);
    // Mcq — every rich field survives validation (v1 fields stay pinned above).
    expect(questions[0]).toMatchObject({
      id: QUESTION_ID,
      text: 'ما هو العرض الكلاسيكي لاحتشاء العضلة القلبية؟',
      textHtml: '<p>ما هو العرض الكلاسيكي لاحتشاء العضلة القلبية؟</p>',
      type: 'Mcq',
      difficulty: 'Medium',
      year: 2024,
      tags: ['cardiology'],
      paragraphTag: 'فسيولوجيا القلب',
      reference: 'Guyton — الفصل 9',
      explanation: 'الألم الصدري الضاغط هو العرض الكلاسيكي لاحتشاء العضلة القلبية.',
      explanationHtml: '<p>الألم الصدري الضاغط هو العرض الكلاسيكي.</p>',
      omittedImageCount: 0,
    });
    // The option carries its HTML + inlined image; JSON nulls stay absent keys.
    expect(questions[0].options[0]).toEqual({
      id: OPTION_A, letter: 'A', text: 'ألم صدري ضاغط',
      textHtml: '<p>ألم صدري ضاغط</p>', imageUrl: OPTION_IMAGE_URL,
    });
    expect(questions[0].options[1]).toEqual({ id: OPTION_B, letter: 'B', text: 'طنين في الأذن' });
    // The question image rides with its accessibility + caption metadata.
    expect(questions[0].images).toEqual([
      { id: IMAGE_ID, imageUrl: QUESTION_IMAGE_URL, altText: 'مخطط القلب الكهربائي', caption: 'الشكل 1', sortOrder: 0 },
    ]);
    // MultipleSelect — a plain choice question with the set semantics.
    expect(questions[1]).toMatchObject({ id: MULTI_QUESTION_ID, type: 'MultipleSelect' });
    expect(questions[1].options).toHaveLength(3);
    // Matching — EMPTY options are valid; the board is the STUDENT surface.
    expect(questions[2]).toMatchObject({ id: MATCH_QUESTION_ID, type: 'Matching', options: [] });
    expect(questions[2].matching).toEqual({
      prompts: [
        { id: 'p1', text: 'العضلة الدائرية للفم', sortOrder: 0 },
        { id: 'p2', text: 'العضلة الهرمية', sortOrder: 1 },
      ],
      targets: [
        { id: 't1', text: 'العصب الوجهي', sortOrder: 0 },
        { id: 't2', text: 'العصب مثلث التوائم', sortOrder: 1 },
      ],
      allowMultiMap: false,
    });
    // Essay — NO options required (the free text is the answer).
    expect(questions[3]).toMatchObject({
      id: ESSAY_QUESTION_ID, type: 'Essay', options: [],
      explanation: 'ارتفاع الضغط الشعري الرئوي يدفع السوائل نحو الحيز البيني.',
    });
    // omittedImageCount > 0 survives (the page renders its honest note).
    expect(questions[4]).toMatchObject({ id: OMITTED_QUESTION_ID, type: 'Mcq', omittedImageCount: 2 });
  });

  it('accepts a minimal Essay (no options at all) as a full ready payload', async () => {
    installExamBridge({
      getOfflineExamPayload: () =>
        readyPayloadJson({
          questions: [{ id: ESSAY_QUESTION_ID, text: 'اشرح الفيزيولوجيا المرضية للوذمة الرئوية.', type: 'Essay', options: [] }],
        }),
    });
    const { getOfflineExamPayload } = await import('@/utils/native-offline-exam');
    const result = getOfflineExamPayload();
    expect(result).not.toBeNull();
    expect(result!.phase).toBe('ready');
    if (result!.phase !== 'ready') return;
    expect(result!.payload.questions[0]).toMatchObject({ id: ESSAY_QUESTION_ID, type: 'Essay', options: [] });
  });

  it('never forwards a smuggled pairs grading map inside matching', async () => {
    installExamBridge({
      getOfflineExamPayload: () =>
        readyPayloadJson({
          questions: [{
            id: MATCH_QUESTION_ID, text: 'صل كل عضلة بعصبها.', type: 'Matching', options: [],
            matching: {
              prompts: [{ id: 'p1', text: 'أ', sortOrder: 0 }, { id: 'p2', text: 'ب', sortOrder: 1 }],
              targets: [{ id: 't1', text: 'ج', sortOrder: 0 }, { id: 't2', text: 'د', sortOrder: 1 }],
              allowMultiMap: false,
              // A hostile grading map must never reach the page.
              pairs: { p1: 't1', p2: 't2' },
            },
          }],
        }),
    });
    const { getOfflineExamPayload } = await import('@/utils/native-offline-exam');
    const result = getOfflineExamPayload();
    expect(result).not.toBeNull();
    expect(result!.phase).toBe('ready');
    if (result!.phase !== 'ready') return;
    const matching = result!.payload.questions[0].matching!;
    // Only the four student-facing fields are copied through — never a pairs map.
    expect(matching).not.toHaveProperty('pairs');
    expect(Object.keys(matching)).not.toContain('pairs');
    expect(matching).toEqual({
      prompts: [
        { id: 'p1', text: 'أ', sortOrder: 0 },
        { id: 'p2', text: 'ب', sortOrder: 1 },
      ],
      targets: [
        { id: 't1', text: 'ج', sortOrder: 0 },
        { id: 't2', text: 'د', sortOrder: 1 },
      ],
      allowMultiMap: false,
    });
    expect(JSON.stringify(matching)).not.toContain('pairs');
  });

  it('treats a throwing bridge as absent (never propagates)', async () => {
    installExamBridge({
      getOfflineExamPayload: () => { throw new Error('boom'); },
      captureOfflineAnswer: () => { throw new Error('boom'); },
      submitOfflineExam: () => { throw new Error('boom'); },
      getOfflineExamSyncStatus: () => { throw new Error('boom'); },
    });
    const {
      isOfflineExamBridgeActive,
      getOfflineExamPayload,
      captureOfflineAnswer,
      submitOfflineExam,
      getOfflineExamSyncStatus,
    } = await import('@/utils/native-offline-exam');
    expect(isOfflineExamBridgeActive()).toBe(true); // feature-detected present…
    expect(getOfflineExamPayload()).toBeNull();     // …but every call fails closed
    expect(captureOfflineAnswer(QUESTION_ID, OPTION_A, 0)).toBeNull();
    expect(submitOfflineExam()).toBeNull();
    expect(getOfflineExamSyncStatus()).toBeNull();
  });

  it('capture passes trimmed ids and floors the duration; bad args never reach the bridge', async () => {
    const captureSpy = vi.fn(() => 'recorded');
    installExamBridge({ captureOfflineAnswer: captureSpy });
    const { captureOfflineAnswer } = await import('@/utils/native-offline-exam');
    expect(captureOfflineAnswer(`  ${QUESTION_ID} `, `\t${OPTION_A}`, 2.9)).toBe('recorded');
    expect(captureSpy).toHaveBeenCalledWith(QUESTION_ID, OPTION_A, 2);
    // Our own arg bugs fail closed without a native call.
    expect(captureOfflineAnswer('x'.repeat(300), OPTION_A, 0)).toBeNull();
    expect(captureOfflineAnswer(QUESTION_ID, '', 0)).toBeNull();
    expect(captureOfflineAnswer(QUESTION_ID, OPTION_A, -1)).toBeNull();
    expect(captureOfflineAnswer(QUESTION_ID, OPTION_A, 86_401)).toBeNull();
    expect(captureSpy).toHaveBeenCalledTimes(1);
    // Unknown native codes degrade to null (the page treats non-recorded as deny).
    installExamBridge({ captureOfflineAnswer: () => 'unexpected' });
    expect((await import('@/utils/native-offline-exam')).captureOfflineAnswer(QUESTION_ID, OPTION_A, 0)).toBeNull();
  });

  it('submit and sync status pass through their contract codes', async () => {
    const { submitOfflineExam, getOfflineExamSyncStatus } = await import('@/utils/native-offline-exam');
    installExamBridge({ submitOfflineExam: () => 'submitting', getOfflineExamSyncStatus: () => 'auth_rejected' });
    expect(submitOfflineExam()).toBe('submitting');
    expect(getOfflineExamSyncStatus()).toBe('auth_rejected');
    installExamBridge({ submitOfflineExam: () => 'denied' });
    expect(submitOfflineExam()).toBeNull();
  });

  it('carries the exact Arabic sync message map (spot-check)', async () => {
    const { OFFLINE_EXAM_SYNC_MESSAGES } = await import('@/utils/native-offline-exam');
    expect(OFFLINE_EXAM_SYNC_MESSAGES.synced).toBe('تمت مزامنة الإجابات بنجاح.');
    expect(OFFLINE_EXAM_SYNC_MESSAGES.no_pending_answers).toBe('لا توجد إجابات بانتظار المزامنة.');
    expect(OFFLINE_EXAM_SYNC_MESSAGES.auth_rejected).toBe('انتهت الجلسة؛ سجّل الدخول مجدداً.');
    expect(OFFLINE_EXAM_SYNC_MESSAGES.forbidden).toBe('تم رفض الحزمة أو تم إبطالها.');
    expect(OFFLINE_EXAM_SYNC_MESSAGES.conflict).toBe('تعارض في المزامنة؛ لم تُفقد الإجابات المحلية.');
    expect(OFFLINE_EXAM_SYNC_MESSAGES.rate_limited).toBe('تم تقييد المزامنة مؤقتاً؛ أعد المحاولة لاحقاً.');
    expect(OFFLINE_EXAM_SYNC_MESSAGES.network_failure).toBe('لا توجد شبكة؛ بقيت الإجابات مشفرة محلياً للمحاولة اللاحقة.');
    expect(OFFLINE_EXAM_SYNC_MESSAGES.retryable_failure).toBe('تعذر إكمال المزامنة؛ بقيت الإجابات المحلية محفوظة.');
  });
});

// ---------------------------------------------------------------------
// 2) OfflineExamPage — the 2A player
// ---------------------------------------------------------------------
describe('OfflineExamPage', () => {
  it('shows the honest browser state without the bridge (no faked exam)', async () => {
    renderPage();
    expect(await screen.findByTestId('offline-exam-browser')).toBeInTheDocument();
    expect(screen.getByText('هذه الصفحة تعمل داخل تطبيق أندرويد فقط بعد تحميل حزمة أسئلة.')).toBeInTheDocument();
    expect(screen.getByTestId('offline-exam-root')).toBeInTheDocument();
    expect(screen.queryByTestId('offline-exam-list')).not.toBeInTheDocument();
  });

  it('renders a ready payload as shared QuestionRow rows with options', async () => {
    installExamBridge({ getOfflineExamPayload: () => readyPayloadJson() });
    renderPage();
    expect(await screen.findByTestId('offline-exam-list')).toBeInTheDocument();
    expect(screen.getByText('ما هو العرض الكلاسيكي لاحتشاء العضلة القلبية؟')).toBeInTheDocument();
    expect(screen.getByTestId(`offline-exam-row-${QUESTION_ID}`)).toBeInTheDocument();
    expect(screen.getByTestId(`offline-exam-option-${OPTION_A}`)).toHaveTextContent('ألم صدري ضاغط');
    expect(screen.getByTestId(`offline-exam-option-${OPTION_B}`)).toHaveTextContent('طنين في الأذن');
    // Header chrome: answered count + the Arabic expiry window.
    expect(screen.getByText(/مجاب:/)).toBeInTheDocument();
    expect(screen.getByText(/صالحة حتى:/)).toBeInTheDocument();
  });

  it('restores pendingAnswers into the selection map on ready', async () => {
    installExamBridge({
      getOfflineExamPayload: () => readyPayloadJson({ pendingAnswers: [{ questionId: QUESTION_ID, selectedOptionId: OPTION_B }] }),
    });
    renderPage();
    await screen.findByTestId('offline-exam-list');
    expect(screen.getByTestId(`offline-exam-option-${OPTION_B}`)).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByTestId(`offline-exam-option-${OPTION_A}`)).toHaveAttribute('aria-checked', 'false');
  });

  it('selection captures through the bridge with the right ids and a non-negative duration', async () => {
    const captureSpy = vi.fn<(questionId: string, optionId: string, durationSeconds: number) => string>(() => 'recorded');
    installExamBridge({ getOfflineExamPayload: () => readyPayloadJson(), captureOfflineAnswer: captureSpy });
    renderPage();
    await screen.findByTestId('offline-exam-list');
    fireEvent.click(screen.getByTestId(`offline-exam-option-${OPTION_A}`));
    expect(captureSpy).toHaveBeenCalledTimes(1);
    const [questionId, optionId, durationSeconds] = captureSpy.mock.calls[0];
    expect(questionId).toBe(QUESTION_ID);
    expect(optionId).toBe(OPTION_A);
    expect(durationSeconds).toBeGreaterThanOrEqual(0);
    expect(screen.getByTestId(`offline-exam-option-${OPTION_A}`)).toHaveAttribute('aria-checked', 'true');
  });

  it('a deny reverts the optimistic selection and toasts the Arabic message', async () => {
    installExamBridge({
      getOfflineExamPayload: () => readyPayloadJson(),
      captureOfflineAnswer: () => 'denied',
    });
    renderPage();
    await screen.findByTestId('offline-exam-list');
    fireEvent.click(screen.getByTestId(`offline-exam-option-${OPTION_A}`));
    expect(screen.getByTestId(`offline-exam-option-${OPTION_A}`)).toHaveAttribute('aria-checked', 'false');
    expect(toastErrorMock).toHaveBeenCalledWith('تعذر حفظ الإجابة لأن الحزمة لم تعد صالحة.');
  });

  it('submit flow polls the sync status and surfaces the Arabic success message', async () => {
    let syncStatus = 'submitting';
    installExamBridge({
      getOfflineExamPayload: () => readyPayloadJson(),
      submitOfflineExam: () => {
        syncStatus = 'synced';
        return 'submitting';
      },
      getOfflineExamSyncStatus: () => syncStatus,
    });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    // Confirm dialog → final submit.
    fireEvent.click(screen.getByTestId('offline-exam-submit'));
    expect(screen.getByTestId('offline-exam-submit-confirm')).toBeInTheDocument();
    fireEvent.click(screen.getByTestId('offline-exam-submit-final'));

    // The 700ms poll lands on the terminal 'synced' disposition.
    const banner = await screen.findByTestId('offline-exam-result', {}, { timeout: 4000 });
    expect(banner).toHaveTextContent('تمت مزامنة الإجابات بنجاح.');
    expect(toastSuccessMock).toHaveBeenCalledWith('تمت مزامنة الإجابات بنجاح.');
    // The exam stays browsable after submit.
    expect(screen.getByTestId('offline-exam-list')).toBeInTheDocument();
    expect(screen.getByText('ما هو العرض الكلاسيكي لاحتشاء العضلة القلبية؟')).toBeInTheDocument();
  });

  it('a denied payload renders its dedicated Arabic message', async () => {
    installExamBridge({ getOfflineExamPayload: () => '{"phase":"denied","code":"denied_session"}' });
    renderPage();
    const denied = await screen.findByTestId('offline-exam-denied');
    expect(denied).toHaveTextContent('الجلسة غير متاحة؛ لا يمكن فتح محتوى Offline محمي.');
    expect(screen.queryByTestId('offline-exam-list')).not.toBeInTheDocument();
  });

  it('a malformed payload fails closed to the honest error screen', async () => {
    installExamBridge({ getOfflineExamPayload: () => '{not-json' });
    renderPage();
    const denied = await screen.findByTestId('offline-exam-denied');
    expect(denied).toHaveTextContent('تعذر فتح الامتحان دون اتصال.');
    expect(screen.queryByTestId('offline-exam-list')).not.toBeInTheDocument();
    expect(screen.queryByTestId('offline-exam-loading')).not.toBeInTheDocument();
  });
});

// ---------------------------------------------------------------------
// 3) OfflineExamPage — contentVersion 2 (F3): every question type renders,
//     per-type capture state, omitted-image notes, explanation gating.
// ---------------------------------------------------------------------
describe('OfflineExamPage — contentVersion 2 (F3)', () => {
  it('renders every question type: matching board, essay textarea, multi-select checkboxes + full-set hint, images with alt text', async () => {
    const captureSpy = vi.fn(() => 'recorded');
    installExamBridge({ getOfflineExamPayload: () => v2ReadyPayloadJson(), captureOfflineAnswer: captureSpy });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    // Matching — the shared board replaces the options list.
    expect(screen.getByTestId(`offline-exam-matching-${MATCH_QUESTION_ID}`)).toBeInTheDocument();
    expect(screen.getByTestId('offline-exam-matching-prompt-p1')).toHaveTextContent('العضلة الدائرية للفم');
    expect(screen.getByTestId('offline-exam-matching-target-t1')).toHaveTextContent('العصب الوجهي');

    // Essay — the shared row's textarea (no options needed at all).
    expect(screen.getByTestId(`offline-exam-essay-${ESSAY_QUESTION_ID}`)).toBeInTheDocument();
    expect(screen.getByText('اكتب إجابتك:')).toBeInTheDocument();

    // MultipleSelect — checkbox roles + the row's full-set hint.
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_A}`)).toHaveAttribute('role', 'checkbox');
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_B}`)).toHaveAttribute('role', 'checkbox');
    expect(screen.getByText('يمكن اختيار أكثر من إجابة — تُصحَّح بالمطابقة الكاملة.')).toBeInTheDocument();

    // Images — the inlined data: URL grid with its accessibility text.
    const image = screen.getByAltText('مخطط القلب الكهربائي');
    expect(image).toHaveAttribute('src', QUESTION_IMAGE_URL);

    // Paragraph grouping chip rides the row header.
    expect(screen.getByText('فسيولوجيا القلب')).toBeInTheDocument();

    // The omitted-images honesty note — with the per-question count (F3), and
    // the PACKAGE-level incompleteness banner (sum = 2).
    expect(screen.getByTestId(`offline-exam-omitted-images-${OMITTED_QUESTION_ID}`))
      .toHaveTextContent('صور غير متاحة دون اتصال (2)');
    expect(screen.getByTestId('offline-exam-omitted-images-package'))
      .toHaveTextContent('محتوى غير مكتمل: لم تُرفق 2');
    expect(screen.queryByTestId(`offline-exam-omitted-images-${QUESTION_ID}`)).not.toBeInTheDocument();

    // Explanations are NOT rendered before the exam is submitted.
    expect(screen.queryByTestId(`offline-exam-explanation-${QUESTION_ID}`)).not.toBeInTheDocument();
    expect(screen.queryByTestId(`offline-exam-explanation-${ESSAY_QUESTION_ID}`)).not.toBeInTheDocument();
    expect(screen.queryByText('الألم الصدري الضاغط هو العرض الكلاسيكي لاحتشاء العضلة القلبية.')).not.toBeInTheDocument();
  });

  it('MultipleSelect captures the full set in state; the bridge records its first element per toggle', async () => {
    const captureSpy = vi.fn<(questionId: string, optionId: string, durationSeconds: number) => string>(() => 'recorded');
    installExamBridge({ getOfflineExamPayload: () => v2ReadyPayloadJson(), captureOfflineAnswer: captureSpy });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    fireEvent.click(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_A}`));
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_A}`)).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_B}`)).toHaveAttribute('aria-checked', 'false');

    // The second toggle keeps BOTH checkboxes interactive + checked (the set).
    fireEvent.click(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_B}`));
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_A}`)).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_B}`)).toHaveAttribute('aria-checked', 'true');

    // The single-optionId bridge records the FIRST element of the current set.
    expect(captureSpy).toHaveBeenCalledTimes(2);
    expect(captureSpy.mock.calls[0][0]).toBe(MULTI_QUESTION_ID);
    expect(captureSpy.mock.calls[0][1]).toBe(MULTI_OPTION_A);
    expect(captureSpy.mock.calls[1][0]).toBe(MULTI_QUESTION_ID);
    expect(captureSpy.mock.calls[1][1]).toBe(MULTI_OPTION_A); // the set is [A, B]

    // Untoggling the first element shifts the captured id to the new first element.
    fireEvent.click(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_A}`));
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_A}`)).toHaveAttribute('aria-checked', 'false');
    expect(screen.getByTestId(`offline-exam-option-${MULTI_OPTION_B}`)).toHaveAttribute('aria-checked', 'true');
    expect(captureSpy).toHaveBeenCalledTimes(3);
    expect(captureSpy.mock.calls[2][1]).toBe(MULTI_OPTION_B);
  });

  it('Essay capture is the structured local draft — no fake optionId is recorded', async () => {
    const captureSpy = vi.fn(() => 'recorded');
    installExamBridge({ getOfflineExamPayload: () => v2ReadyPayloadJson(), captureOfflineAnswer: captureSpy });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    const essay = screen.getByTestId(`offline-exam-essay-${ESSAY_QUESTION_ID}`) as HTMLTextAreaElement;
    fireEvent.change(essay, { target: { value: 'ارتفاع الضغط الشعري الرئوي يدفع السوائل نحو الحيز البيني.' } });
    expect((screen.getByTestId(`offline-exam-essay-${ESSAY_QUESTION_ID}`) as HTMLTextAreaElement).value)
      .toBe('ارتفاع الضغط الشعري الرئوي يدفع السوائل نحو الحيز البيني.');
    // The draft counts as answered in the progress meter…
    expect(screen.getByRole('progressbar')).toHaveAttribute('aria-valuenow', '1');
    // …but the single-optionId capture method NEVER receives prose.
    expect(captureSpy).not.toHaveBeenCalled();
  });

  it('Matching pairing captures the first selected target and renders the submitted chip', async () => {
    const captureSpy = vi.fn<(questionId: string, optionId: string, durationSeconds: number) => string>(() => 'recorded');
    installExamBridge({ getOfflineExamPayload: () => v2ReadyPayloadJson(), captureOfflineAnswer: captureSpy });
    renderPage();
    await screen.findByTestId('offline-exam-list');

    // Click-then-click pairing (the keyboard-equivalent path of the board).
    fireEvent.click(screen.getByTestId('offline-exam-matching-target-t1'));
    fireEvent.click(screen.getByTestId('offline-exam-matching-pairzone-p1'));

    expect(captureSpy).toHaveBeenCalledTimes(1);
    expect(captureSpy.mock.calls[0][0]).toBe(MATCH_QUESTION_ID);
    expect(captureSpy.mock.calls[0][1]).toBe('t1');
    expect(captureSpy.mock.calls[0][2]).toBeGreaterThanOrEqual(0);
    // The pairing renders + counts as answered.
    expect(screen.getByTestId('offline-exam-matching-submitted-p1')).toHaveTextContent('العصب الوجهي');
    expect(screen.getByRole('progressbar')).toHaveAttribute('aria-valuenow', '1');
    // The board stays interactive for the remaining prompt (no lock after one pair).
    fireEvent.click(screen.getByTestId('offline-exam-matching-target-t2'));
    fireEvent.click(screen.getByTestId('offline-exam-matching-pairzone-p2'));
    expect(screen.getByTestId('offline-exam-matching-submitted-p2')).toHaveTextContent('العصب مثلث التوائم');
    expect(captureSpy).toHaveBeenCalledTimes(2);
    expect(captureSpy.mock.calls[1][1]).toBe('t1'); // the FIRST selected target stays the captured one
  });

  it('reveals the per-question explanation + reference only after the sync settles', async () => {
    let syncStatus = 'submitting';
    installExamBridge({
      getOfflineExamPayload: () => v2ReadyPayloadJson(),
      submitOfflineExam: () => { syncStatus = 'synced'; return 'submitting'; },
      getOfflineExamSyncStatus: () => syncStatus,
    });
    renderPage();
    await screen.findByTestId('offline-exam-list');
    // Before submit — nothing (the explanation never ships pre-submit UI).
    expect(screen.queryByTestId(`offline-exam-explanation-${QUESTION_ID}`)).not.toBeInTheDocument();

    fireEvent.click(screen.getByTestId('offline-exam-submit'));
    fireEvent.click(screen.getByTestId('offline-exam-submit-final'));
    await screen.findByTestId('offline-exam-result', {}, { timeout: 4000 });

    // After the sync settles — every question carries its collapsed explanation.
    const details = screen.getByTestId(`offline-exam-explanation-${QUESTION_ID}`) as HTMLDetailsElement;
    expect(details).toBeInTheDocument();
    expect(details).toHaveTextContent('الألم الصدري الضاغط هو العرض الكلاسيكي لاحتشاء العضلة القلبية.');
    expect(details).toHaveTextContent('المرجع: Guyton — الفصل 9');
    expect(screen.getByTestId(`offline-exam-explanation-${ESSAY_QUESTION_ID}`)).toBeInTheDocument();
    // The exam itself stays browsable.
    expect(screen.getByTestId('offline-exam-list')).toBeInTheDocument();
  });
});
