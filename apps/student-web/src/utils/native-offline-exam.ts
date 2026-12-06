/**
 * Wave 3 (UX 2A) — feature-detected access to the DEDICATED offline-exam bridge
 * `window.CmsOfflineExam`. Unlike `window.CmsNative` (the shell WebView), this
 * interface is injected ONLY into the offline exam player WebView
 * (OfflineExamWebActivity) — a different WebView whose only interface it is.
 * The method names and payload fields are the cross-platform CONTRACT and must
 * stay exact:
 *
 *   getOfflineExamPayload(): string
 *     -> {"phase":"loading"} | {"phase":"denied","code":…}
 *     -> {"phase":"ready","payload":{ packageId, subjectIds, expiresAt,
 *          questions:[{ id, text, textHtml, type, difficulty, year, tags, paragraphTag,
 *                       reference, explanation, explanationHtml,
 *                       matching: { prompts:[{id,text,sortOrder}], targets:[…],
 *                                   allowMultiMap, promptNumbering, targetNumbering } | null,
 *                       options:[{ id, letter, text, textHtml, imageUrl }],
 *                       images:[{ id, imageUrl, altText, caption, sortOrder }],
 *                       omittedImageCount }],
 *          pendingAnswers:[{ questionId, selectedOptionId?, selectedOptionIds?,
 *                            matchingPairs?:[{promptId,targetId}], essayText?,
 *                            orderedOptionIds?:[optionId,…] }] }}
 *   captureOfflineAnswer(questionId, optionId, durationSeconds): string -> recorded|denied|invalid_args
 *   submitOfflineExam(): string                -> submitting
 *   getOfflineExamSyncStatus(): string         -> idle|submitting|<sync disposition lowercase>
 *   captureOfflineStructuredAnswer(questionId, answerJson, durationSeconds): string -> recorded|denied|invalid_args
 *   getOfflineExamSyncAck(): string            -> "" | [{questionId, accepted, reason?}, …]
 *
 * F3 (contentVersion 2) — the decrypted questions are the CAMEL-CASE
 * content-complete contract the server freezes in OfflineHandlers.cs: rich/HTML
 * text, per-option HTML/images, explanations (+HTML), the matching STUDENT
 * surface (prompts/targets — the correct-pairs grading map NEVER ships), the
 * reference/paragraph grouping, and the question images INLINED as data: URLs.
 * Correct answers / option correctness are NEVER in the payload — grading is
 * server-authoritative at sync time.
 *
 * F4 (2026-12) — the two ADDITIVE bridge methods carry the per-type answer
 * contract and the reliable acknowledgments:
 *  - captureOfflineStructuredAnswer delivers EXACTLY ONE answer shape
 *    (single option / option-id SET / وصل pairs / essay text / W1b ordered
 *    sequence) with a stable attemptKey derived natively — a re-capture
 *    replaces the pending draft (latest-wins), never a duplicate;
 *  - getOfflineExamSyncAck returns the per-answer acknowledgments of the LAST
 *    sync in submission order — only Accepted = true entries may be treated as
 *    synced; a rejected entry carries a localized reason and stays pending
 *    client-side. On an older build (no such methods) every helper returns null
 *    and the page keeps its legacy single-option capture + aggregate messages.
 *
 * W1b (owner decision A) — Ordering questions capture the student's EXACT
 * SEQUENCE. The 5th structured shape is {"orderedOptionIds":[…]} — the ids in
 * THE STUDENT'S ORDER, no duplicates, 1..64 items. The old bridge build
 * answers null for it (the wrapper feature-detects the method), so an ordering
 * draft on such a build degrades to page-state only — exactly like an essay
 * draft, never a fake capture. The pendingAnswers restore carries the same
 * sequence back as orderedOptionIds, order preserved end-to-end.
 *
 * Everything is feature-detected exactly like native-packages.ts: in a plain
 * browser (or a player WebView whose bridge lacks a method) every helper
 * returns null and the page keeps its honest fail-closed states — nothing fakes
 * an exam. The native side re-checks the HTTPS origin allowlist per call.
 */

// F3 — the وصل STUDENT surface is the SAME shape every student surface renders
// (type-only import: the wrapper stays in lockstep with the shared QuestionRow
// board contract — prompts/targets, never a pairs grading map).
import type { MatchingNumberingStyle, MatchingStudentPayload } from '@/features/questions/services/matching';

/** Typed shape of the exam bridge — mirrors the Kotlin @JavascriptInterface surface. */
interface CmsOfflineExamBridge {
  getOfflineExamPayload(): string;
  captureOfflineAnswer(questionId: string, optionId: string, durationSeconds: number): string;
  submitOfflineExam(): string;
  getOfflineExamSyncStatus(): string;
  /** F4 — optional on older builds; the wrapper feature-detects it. */
  captureOfflineStructuredAnswer?(questionId: string, answerJson: string, durationSeconds: number): string;
  /** F4 — optional on older builds; the wrapper feature-detects it. */
  getOfflineExamSyncAck?(): string;
}

const OFFLINE_EXAM_BRIDGE_NAME = 'CmsOfflineExam';
const OFFLINE_EXAM_METHODS: Array<keyof CmsOfflineExamBridge> = [
  'getOfflineExamPayload',
  'captureOfflineAnswer',
  'submitOfflineExam',
  'getOfflineExamSyncStatus',
];

// ---- defensive bounds (display-only data; hostile payloads stop here) ----
/** Opaque id bound — UUID-shaped ids are NOT required, just non-blank and capped. */
const MAX_ID_LENGTH = 256;
const MAX_CODE_LENGTH = 256;
const MAX_TEXT_LENGTH = 8_192;
/** F3 — rich-text variant bound: markup inflates the plain text it mirrors. */
const MAX_HTML_LENGTH = 65_536;
const MAX_TYPE_LENGTH = 64;
const MAX_LETTER_LENGTH = 8;
const MAX_TAG_LENGTH = 128;
/** Hard ceilings on the lists the page renders/polls (defensive, display only). */
const MAX_QUESTIONS = 500;
const MAX_OPTIONS_PER_QUESTION = 64;
const MAX_IMAGES_PER_QUESTION = 64;
const MAX_SUBJECTS = 64;
const MAX_PENDING_ANSWERS = 5_000;
/** F4 — the per-type answer payload bounds (the native bridge enforces the same). */
const MAX_STRUCTURED_ITEMS = 64;
const MAX_ESSAY_TEXT_LENGTH = 8_000;
/**
 * F3 — the server inlines question images as data: URLs bounded at 1 MiB raw
 * bytes (~1.4 MB base64); the wrapper's display-side ceiling sits safely above.
 * A data: URL is also the ONLY accepted image scheme: the player WebView has no
 * network, so a remote http(s) reference is hostile/off-contract content.
 */
const MAX_IMAGE_DATA_URL_LENGTH = 2_000_000;
/** F3 — a وصل board needs at least two sides to pair; capped like option lists. */
const MIN_MATCHING_ITEMS = 2;
const MAX_MATCHING_ITEMS = 64;

/** Answer-duration bound — mirrors the native bridge validation (seconds). */
export const OFFLINE_EXAM_MAX_DURATION_SECONDS = 86_400;

/** One decrypted option exactly as the native side reports it (display fields only). */
export interface OfflineExamOptionPayload {
  id: string;
  letter: string;
  text: string;
  /** Rich-text variant — kept for contract parity; the shared row renders the plain text. */
  textHtml?: string;
  /** Inlined offline image (bounded data: URL) — absent when the option carries none. */
  imageUrl?: string;
}

/** One inlined question image/attachment exactly as the native side reports it. */
export interface OfflineExamImagePayload {
  id: string;
  /** Bounded data: URL (the offline package never ships remote references). */
  imageUrl: string;
  altText?: string;
  caption?: string;
  sortOrder: number;
}

/** One decrypted question exactly as the native side reports it (display fields only). */
export interface OfflineExamQuestionPayload {
  id: string;
  text: string;
  /** Rich-text variant — kept for contract parity; the shared row renders the plain text. */
  textHtml?: string;
  type: string;
  difficulty?: string;
  year?: number;
  tags?: string[];
  paragraphTag?: string;
  reference?: string;
  /** Teaching explanation — revealed by the page only AFTER the exam is submitted. */
  explanation?: string;
  explanationHtml?: string;
  /** The وصل STUDENT surface (prompts + targets — a pairs map NEVER ships). */
  matching?: MatchingStudentPayload;
  /** May be EMPTY for Essay (free text) and Matching (the board replaces options). */
  options: OfflineExamOptionPayload[];
  /** Inlined question images, server-sorted by sortOrder. */
  images?: OfflineExamImagePayload[];
  /** How many images the server OMITTED (unfetchable/oversized) for this question. */
  omittedImageCount?: number;
}

/**
 * F4 — the per-type pending answer as the native side reports it. EXACTLY ONE
 * payload shape is present (a legacy pre-F4 capture keeps only
 * selectedOptionId); the page restores its structured draft per shape.
 * W1b — an Ordering capture restores as its ordered id sequence (the student's
 * exact arrangement, order preserved end-to-end).
 */
export interface OfflineExamPendingAnswer {
  questionId: string;
  selectedOptionId?: string;
  selectedOptionIds?: string[];
  matchingPairs?: Array<{ promptId: string; targetId: string }>;
  essayText?: string;
  /** W1b — the Ordering arrangement: option ids in THE STUDENT'S ORDER. */
  orderedOptionIds?: string[];
}

/**
 * F4 — one structured answer capture. EXACTLY ONE shape per capture, matching
 * the question type (the server's exactly-one-shape sync contract). W1b — the
 * 5th shape is the Ordering SEQUENCE: the same items in a different order are
 * a DIFFERENT answer (the server grades element-wise against the expected
 * sequence), so the order is preserved verbatim and duplicates fail closed.
 */
export type OfflineStructuredAnswerPayload =
  | { kind: 'single'; optionId: string }
  | { kind: 'set'; optionIds: string[] }
  | { kind: 'pairs'; pairs: Array<{ promptId: string; targetId: string }> }
  | { kind: 'essay'; text: string }
  | { kind: 'order'; optionIds: string[] };

/**
 * F4 — one per-answer acknowledgment of the last sync (submission order). Only
 * accepted entries may be treated as synced; a rejection carries the localized
 * reason and stays pending client-side.
 */
export interface OfflineExamAnswerAck {
  questionId: string;
  accepted: boolean;
  reason?: string;
}

/** The full exam payload — the `payload` object of the ready phase. */
export interface OfflineExamPayload {
  packageId: string;
  subjectIds: string[];
  expiresAt: string;
  questions: OfflineExamQuestionPayload[];
  pendingAnswers: OfflineExamPendingAnswer[];
}

/** Phase union returned by [getOfflineExamPayload] — null means fail closed. */
export type OfflineExamPayloadResult =
  | { phase: 'loading' }
  | { phase: 'denied'; code: string }
  | { phase: 'ready'; payload: OfflineExamPayload };

function readOfflineExamBridge(): CmsOfflineExamBridge | null {
  const candidate = (globalThis as unknown as Record<string, unknown>)[OFFLINE_EXAM_BRIDGE_NAME];
  if (!candidate || typeof candidate !== 'object') return null;
  const bridge = candidate as unknown as Record<string, unknown>;
  if (OFFLINE_EXAM_METHODS.some((method) => typeof bridge[method] !== 'function')) return null;
  return candidate as unknown as CmsOfflineExamBridge;
}

/**
 * True only inside the exam player WebView AND when the bridge carries the full
 * four-method surface. A plain browser (or an older player) degrades to the
 * honest "Android app only" state via this check.
 */
export function isOfflineExamBridgeActive(): boolean {
  return readOfflineExamBridge() !== null;
}

/** Validates one opaque id: non-blank, trimmed, length-capped. */
function validId(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  const id = value.trim();
  if (!id || id.length > MAX_ID_LENGTH) return null;
  return id;
}

/** Validates a required bounded text field (trimmed, non-empty, capped). */
function requiredText(value: unknown, max: number): string | null {
  if (typeof value !== 'string') return null;
  const text = value.trim();
  if (!text || text.length > max) return null;
  return text;
}

/** Validates an optional bounded text field: undefined when absent or junk. */
function optionalText(value: unknown, max: number): string | undefined {
  if (typeof value !== 'string') return undefined;
  const text = value.trim();
  if (!text || text.length > max) return undefined;
  return text;
}

/** F3 — validates an optional bounded integer metadata field (year, count…). */
function optionalCount(value: unknown, max: number): number | undefined {
  if (typeof value !== 'number' || !Number.isInteger(value)) return undefined;
  if (value < 0 || value > max) return undefined;
  return value;
}

/** F3 — validates an inlined image reference: a bounded data: URL or nothing. */
function validDataUrl(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  const url = value.trim();
  // data: URLs ONLY — the player WebView is offline; a remote reference is
  // off-contract content (the server inlines every image it ships).
  if (!url.startsWith('data:') || url.length > MAX_IMAGE_DATA_URL_LENGTH) return null;
  return url;
}

/** F3 — accepts only the numbering styles the shared board renders. */
function parseMatchingNumbering(value: unknown): MatchingNumberingStyle | undefined {
  if (value === 'digits' || value === 'arabicLetters' || value === 'latinLetters') return value;
  return undefined;
}

/** F3 — one prompt/target item of the وصل board (id + text + sortOrder). */
function parseMatchingItem(raw: unknown): { id: string; text: string; sortOrder: number } | null {
  if (!raw || typeof raw !== 'object') return null;
  const item = raw as Record<string, unknown>;
  const id = validId(item.id);
  const text = requiredText(item.text, MAX_TEXT_LENGTH);
  if (!id || !text) return null;
  return { id, text, sortOrder: optionalCount(item.sortOrder, 1_000_000) ?? 0 };
}

/**
 * F3 — parses the matching STUDENT surface: prompts + targets (each item bounded
 * by the same MAX_TEXT_LENGTH as every displayed text). The frozen contract
 * ships BOTH sides with at least two items each — a board that cannot pair is
 * malformed content. A smuggled `pairs` grading map is NEVER read: only the
 * four student-facing fields are copied into the parsed payload.
 */
function parseMatching(raw: unknown): MatchingStudentPayload | null {
  if (!raw || typeof raw !== 'object') return null;
  const source = raw as Record<string, unknown>;
  if (!Array.isArray(source.prompts) || !Array.isArray(source.targets)) return null;
  if (source.prompts.length < MIN_MATCHING_ITEMS || source.prompts.length > MAX_MATCHING_ITEMS) return null;
  if (source.targets.length < MIN_MATCHING_ITEMS || source.targets.length > MAX_MATCHING_ITEMS) return null;
  const prompts: Array<{ id: string; text: string; sortOrder: number }> = [];
  const targets: Array<{ id: string; text: string; sortOrder: number }> = [];
  for (const promptRaw of source.prompts) {
    const prompt = parseMatchingItem(promptRaw);
    if (!prompt) return null; // malformed item fails the payload
    prompts.push(prompt);
  }
  for (const targetRaw of source.targets) {
    const target = parseMatchingItem(targetRaw);
    if (!target) return null; // malformed item fails the payload
    targets.push(target);
  }
  return {
    prompts,
    targets,
    allowMultiMap: source.allowMultiMap === true,
    promptNumbering: parseMatchingNumbering(source.promptNumbering),
    targetNumbering: parseMatchingNumbering(source.targetNumbering),
  };
}

/**
 * F3 — parses one question of the contentVersion-2 contract:
 *  - Essay: options may be EMPTY (the free-text answer is the content);
 *  - Matching: options may be EMPTY, but a well-formed وصل board (>= 2 prompts
 *    AND >= 2 targets) is REQUIRED — a Matching question without a board is
 *    malformed content and fails the WHOLE payload (fail-closed, like every
 *    other malformed field below);
 *  - every other choice type still requires at least one option;
 *  - question/option images must be bounded data: URLs (an omitted image is
 *    honest metadata — omittedImageCount — while a malformed one is hostile).
 */
function parseQuestion(raw: unknown): OfflineExamQuestionPayload | null {
  if (!raw || typeof raw !== 'object') return null;
  const source = raw as Record<string, unknown>;
  const id = validId(source.id);
  const text = requiredText(source.text, MAX_TEXT_LENGTH);
  const type = requiredText(source.type, MAX_TYPE_LENGTH);
  if (!id || !text || !type) return null;
  // The stored type keeps its exact casing (the shared row matches
  // 'MultipleSelect' verbatim); only the validation below is case-insensitive.
  const normalizedType = type.toLowerCase();
  const isEssay = normalizedType === 'essay';
  const isMatching = normalizedType === 'matching';
  if (!Array.isArray(source.options) || source.options.length > MAX_OPTIONS_PER_QUESTION) return null;
  if (source.options.length === 0 && !isEssay && !isMatching) return null;
  const options: OfflineExamOptionPayload[] = [];
  for (const optionRaw of source.options) {
    if (!optionRaw || typeof optionRaw !== 'object') return null;
    const option = optionRaw as Record<string, unknown>;
    const optionId = validId(option.id);
    const letter = requiredText(option.letter, MAX_LETTER_LENGTH);
    const optionText = requiredText(option.text, MAX_TEXT_LENGTH);
    if (!optionId || !letter || !optionText) return null; // malformed option fails the payload
    const parsedOption: OfflineExamOptionPayload = { id: optionId, letter, text: optionText };
    const optionTextHtml = optionalText(option.textHtml, MAX_HTML_LENGTH);
    if (optionTextHtml != null) parsedOption.textHtml = optionTextHtml;
    if (option.imageUrl != null) {
      // Present-but-malformed image reference (remote scheme / oversized) is
      // off-contract content — fail closed, exactly like a malformed text.
      const imageUrl = validDataUrl(option.imageUrl);
      if (!imageUrl) return null;
      parsedOption.imageUrl = imageUrl;
    }
    options.push(parsedOption);
  }
  // Matching questions REQUIRE their board; every other type ignores the field.
  let matching: MatchingStudentPayload | undefined;
  if (isMatching) {
    const parsedMatching = parseMatching(source.matching);
    if (!parsedMatching) return null; // malformed وصل content fails the payload
    matching = parsedMatching;
  }
  const images: OfflineExamImagePayload[] = [];
  if (Array.isArray(source.images)) {
    if (source.images.length > MAX_IMAGES_PER_QUESTION) return null;
    for (const imageRaw of source.images) {
      if (!imageRaw || typeof imageRaw !== 'object') return null;
      const image = imageRaw as Record<string, unknown>;
      const imageId = validId(image.id);
      const imageUrl = validDataUrl(image.imageUrl);
      if (!imageId || !imageUrl) return null; // malformed image fails the payload
      images.push({
        id: imageId,
        imageUrl,
        altText: optionalText(image.altText, MAX_TEXT_LENGTH),
        caption: optionalText(image.caption, MAX_TEXT_LENGTH),
        sortOrder: optionalCount(image.sortOrder, 1_000_000) ?? 0,
      });
    }
  }
  let tags: string[] | undefined;
  if (Array.isArray(source.tags)) {
    const parsed = source.tags.map((tag) => optionalText(tag, MAX_TAG_LENGTH)).filter((tag): tag is string => tag != null);
    tags = parsed.length > 0 ? parsed : undefined;
  }
  return {
    id,
    text,
    textHtml: optionalText(source.textHtml, MAX_HTML_LENGTH),
    type,
    difficulty: optionalText(source.difficulty, MAX_TYPE_LENGTH),
    year: optionalCount(source.year, 9_999),
    tags,
    paragraphTag: optionalText(source.paragraphTag, MAX_TEXT_LENGTH),
    reference: optionalText(source.reference, MAX_TEXT_LENGTH),
    explanation: optionalText(source.explanation, MAX_TEXT_LENGTH),
    explanationHtml: optionalText(source.explanationHtml, MAX_HTML_LENGTH),
    matching,
    options,
    images,
    omittedImageCount: optionalCount(source.omittedImageCount, 1_000),
  };
}

/**
 * Reads the phase JSON. Returns null outside the player WebView, on a throwing
 * bridge, or on a malformed payload — callers keep their honest fail-closed
 * error screen, never a half-rendered exam.
 */
export function getOfflineExamPayload(): OfflineExamPayloadResult | null {
  const bridge = readOfflineExamBridge();
  if (!bridge) return null;
  try {
    const raw = bridge.getOfflineExamPayload();
    if (typeof raw !== 'string' || raw.length === 0) return null;
    const parsed: unknown = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object') return null;
    const root = parsed as Record<string, unknown>;
    if (root.phase === 'loading') return { phase: 'loading' };
    if (root.phase === 'denied') {
      const code = requiredText(root.code, MAX_CODE_LENGTH);
      return code ? { phase: 'denied', code } : null;
    }
    if (root.phase === 'ready') {
      const payload = parsePayload(root.payload);
      return payload ? { phase: 'ready', payload } : null;
    }
    return null;
  } catch {
    return null;
  }
}

function parsePayload(raw: unknown): OfflineExamPayload | null {
  if (!raw || typeof raw !== 'object') return null;
  const source = raw as Record<string, unknown>;
  const packageId = validId(source.packageId);
  if (!packageId) return null;
  if (typeof source.expiresAt !== 'string' || Number.isNaN(new Date(source.expiresAt).getTime())) return null;
  if (!Array.isArray(source.questions) || source.questions.length === 0 || source.questions.length > MAX_QUESTIONS) return null;
  const questions: OfflineExamQuestionPayload[] = [];
  for (const questionRaw of source.questions) {
    const question = parseQuestion(questionRaw);
    if (!question) return null; // malformed question fails the WHOLE payload
    questions.push(question);
  }
  const subjectIds = Array.isArray(source.subjectIds)
    ? source.subjectIds.map(validId).filter((id): id is string => id !== null).slice(0, MAX_SUBJECTS)
    : [];
  const pendingAnswers: OfflineExamPendingAnswer[] = [];
  if (Array.isArray(source.pendingAnswers)) {
    for (const answerRaw of source.pendingAnswers.slice(0, MAX_PENDING_ANSWERS)) {
      if (!answerRaw || typeof answerRaw !== 'object') continue; // restoration data — a junk entry is dropped
      const answer = answerRaw as Record<string, unknown>;
      const questionId = validId(answer.questionId);
      if (!questionId) continue;
      // F4 — restore whichever per-type shape the pending answer carries (a
      // legacy capture keeps only selectedOptionId; junk fields are dropped).
      const pending: OfflineExamPendingAnswer = { questionId };
      const single = validId(answer.selectedOptionId);
      if (single) pending.selectedOptionId = single;
      if (Array.isArray(answer.selectedOptionIds)) {
        const ids = answer.selectedOptionIds.slice(0, MAX_STRUCTURED_ITEMS)
          .map(validId)
          .filter((id): id is string => id !== null);
        if (ids.length > 0) pending.selectedOptionIds = ids;
      }
      if (Array.isArray(answer.matchingPairs)) {
        const pairs: Array<{ promptId: string; targetId: string }> = [];
        for (const pairRaw of answer.matchingPairs.slice(0, MAX_STRUCTURED_ITEMS)) {
          if (!pairRaw || typeof pairRaw !== 'object') continue; // a junk pair is dropped
          const pair = pairRaw as Record<string, unknown>;
          const promptId = validId(pair.promptId);
          const targetId = validId(pair.targetId);
          if (promptId && targetId) pairs.push({ promptId, targetId });
        }
        if (pairs.length > 0) pending.matchingPairs = pairs;
      }
      const essay = optionalText(answer.essayText, MAX_ESSAY_TEXT_LENGTH);
      if (essay != null) pending.essayText = essay;
      // W1b — an Ordering draft restores as the student's ordered sequence:
      // bounded slice, valid ids only, THE ORDER PRESERVED (junk-tolerant like
      // the set shape — a junk entry drops, the surviving order stays intact).
      if (Array.isArray(answer.orderedOptionIds)) {
        const orderedIds = answer.orderedOptionIds.slice(0, MAX_STRUCTURED_ITEMS)
          .map(validId)
          .filter((id): id is string => id !== null);
        if (orderedIds.length > 0) pending.orderedOptionIds = orderedIds;
      }
      pendingAnswers.push(pending);
    }
  }
  return { packageId, subjectIds, expiresAt: source.expiresAt, questions, pendingAnswers };
}

/**
 * Records one option selection. Trims the ids, validates the duration bound
 * (our own bug fails closed), and returns the native code — or null outside the
 * player WebView / on a call failure / for an unexpected code.
 */
export function captureOfflineAnswer(
  questionId: string,
  optionId: string,
  durationSeconds: number,
): 'recorded' | 'denied' | 'invalid_args' | null {
  const bridge = readOfflineExamBridge();
  if (!bridge) return null;
  const question = questionId.trim();
  const option = optionId.trim();
  if (!question || question.length > MAX_ID_LENGTH || !option || option.length > MAX_ID_LENGTH) return null;
  if (
    typeof durationSeconds !== 'number' ||
    !Number.isFinite(durationSeconds) ||
    durationSeconds < 0 ||
    durationSeconds > OFFLINE_EXAM_MAX_DURATION_SECONDS
  ) {
    return null;
  }
  try {
    const code = bridge.captureOfflineAnswer(question, option, Math.floor(durationSeconds));
    if (code === 'recorded' || code === 'denied' || code === 'invalid_args') return code;
    return null;
  } catch {
    return null;
  }
}

/**
 * F4 — records one STRUCTURED answer draft (exactly one shape, matching the
 * question type). The native side derives the stable attemptKey: a re-capture
 * of the same question REPLACES its pending draft (latest-wins), and the store
 * persists the draft BEFORE any sync — nothing is lost on app death mid-sync.
 * Returns the native code — or null outside the player WebView, on an older
 * bridge build without the method (the caller keeps its honest fallback), or
 * on a call failure.
 */
export function captureOfflineStructuredAnswer(
  questionId: string,
  payload: OfflineStructuredAnswerPayload,
  durationSeconds: number,
): 'recorded' | 'denied' | 'invalid_args' | null {
  const bridge = readOfflineExamBridge();
  if (!bridge || typeof bridge.captureOfflineStructuredAnswer !== 'function') return null;
  const question = questionId.trim();
  if (!question || question.length > MAX_ID_LENGTH) return null;
  if (
    typeof durationSeconds !== 'number' ||
    !Number.isFinite(durationSeconds) ||
    durationSeconds < 0 ||
    durationSeconds > OFFLINE_EXAM_MAX_DURATION_SECONDS
  ) {
    return null;
  }
  // Build + validate the answer JSON exactly as the native parser expects it:
  // EXACTLY ONE shape, every id non-blank + capped, the essay bounded.
  let answerJson: string;
  if (payload.kind === 'single') {
    const optionId = payload.optionId.trim();
    if (!optionId || optionId.length > MAX_ID_LENGTH) return null;
    answerJson = JSON.stringify({ selectedOptionId: optionId });
  } else if (payload.kind === 'set') {
    const optionIds = [...new Set(payload.optionIds.map((id) => id.trim()))].filter((id) => id && id.length <= MAX_ID_LENGTH);
    if (optionIds.length === 0 || optionIds.length > MAX_STRUCTURED_ITEMS) return null;
    answerJson = JSON.stringify({ selectedOptionIds: optionIds });
  } else if (payload.kind === 'pairs') {
    const seenPairs = new Set<string>();
    const pairs: Array<{ promptId: string; targetId: string }> = [];
    for (const pair of payload.pairs) {
      const promptId = pair.promptId.trim();
      const targetId = pair.targetId.trim();
      if (!promptId || promptId.length > MAX_ID_LENGTH || !targetId || targetId.length > MAX_ID_LENGTH) continue;
      // A prompt may legitimately pair with SEVERAL targets (allowMultiMap وصل
      // grading is set equality per prompt) — only an EXACT duplicate pair drops.
      const key = `${promptId}:${targetId}`;
      if (seenPairs.has(key)) continue;
      seenPairs.add(key);
      pairs.push({ promptId, targetId });
    }
    if (pairs.length === 0 || pairs.length > MAX_STRUCTURED_ITEMS) return null;
    answerJson = JSON.stringify({ matchingPairs: pairs });
  } else if (payload.kind === 'order') {
    // W1b — the Ordering SEQUENCE: ids in THE STUDENT'S ORDER. Unlike the set
    // shape, a DUPLICATE id is a violation (each option occupies exactly one
    // slot), so the capture fails closed instead of silently deduping — a
    // deduped sequence would grade against slots the student never chose.
    const seenOptionIds = new Set<string>();
    const orderedOptionIds: string[] = [];
    for (const rawId of payload.optionIds) {
      const optionId = validId(rawId);
      if (!optionId) return null; // junk id — the sequence is invalid, never trimmed
      if (seenOptionIds.has(optionId)) return null; // duplicate — fail closed
      seenOptionIds.add(optionId);
      orderedOptionIds.push(optionId);
    }
    if (orderedOptionIds.length === 0 || orderedOptionIds.length > MAX_STRUCTURED_ITEMS) return null;
    answerJson = JSON.stringify({ orderedOptionIds });
  } else {
    const text = payload.text.trim();
    if (!text || text.length > MAX_ESSAY_TEXT_LENGTH) return null;
    answerJson = JSON.stringify({ essayText: text });
  }
  try {
    const code = bridge.captureOfflineStructuredAnswer(question, answerJson, Math.floor(durationSeconds));
    if (code === 'recorded' || code === 'denied' || code === 'invalid_args') return code;
    return null;
  } catch {
    return null;
  }
}

/**
 * F4 — the per-answer acknowledgments of the LAST sync (submission order):
 * only Accepted = true entries are acknowledged server-side; a rejected entry
 * carries a localized reason and its answer stays pending client-side. Returns
 * null outside the player WebView / on an older bridge build / when the last
 * sync produced no acknowledgments (a network failure, no pending answers).
 */
export function getOfflineExamSyncAck(): OfflineExamAnswerAck[] | null {
  const bridge = readOfflineExamBridge();
  if (!bridge || typeof bridge.getOfflineExamSyncAck !== 'function') return null;
  try {
    const raw = bridge.getOfflineExamSyncAck();
    if (typeof raw !== 'string' || raw.length === 0) return null;
    const parsed: unknown = JSON.parse(raw);
    if (!Array.isArray(parsed) || parsed.length === 0 || parsed.length > MAX_PENDING_ANSWERS) return null;
    const acks: OfflineExamAnswerAck[] = [];
    for (const entryRaw of parsed) {
      if (!entryRaw || typeof entryRaw !== 'object') return null; // a malformed entry fails the whole ack
      const entry = entryRaw as Record<string, unknown>;
      const questionId = validId(entry.questionId);
      if (!questionId || typeof entry.accepted !== 'boolean') return null;
      const reason = optionalText(entry.reason, MAX_TEXT_LENGTH);
      const ack: OfflineExamAnswerAck = { questionId, accepted: entry.accepted };
      if (reason != null && !entry.accepted) ack.reason = reason;
      acks.push(ack);
    }
    return acks;
  } catch {
    return null;
  }
}

/** Enqueues the package sync; 'submitting' or null outside the player / on failure. */
export function submitOfflineExam(): 'submitting' | null {
  const bridge = readOfflineExamBridge();
  if (!bridge) return null;
  try {
    const code = bridge.submitOfflineExam();
    return code === 'submitting' ? 'submitting' : null;
  } catch {
    return null;
  }
}

/** Reads the sync status code ("idle" | "submitting" | dispositions); null outside the player. */
export function getOfflineExamSyncStatus(): string | null {
  const bridge = readOfflineExamBridge();
  if (!bridge) return null;
  try {
    const code = bridge.getOfflineExamSyncStatus();
    return typeof code === 'string' && code.length > 0 ? code : null;
  } catch {
    return null;
  }
}

/**
 * Arabic-first sync result messages — mirrors the native OfflineExamActivity
 * strings one-to-one (keyed by the lowercase disposition names).
 */
export const OFFLINE_EXAM_SYNC_MESSAGES: Record<string, string> = {
  synced: 'تمت مزامنة الإجابات بنجاح.',
  no_pending_answers: 'لا توجد إجابات بانتظار المزامنة.',
  auth_rejected: 'انتهت الجلسة؛ سجّل الدخول مجدداً.',
  forbidden: 'تم رفض الحزمة أو تم إبطالها.',
  conflict: 'تعارض في المزامنة؛ لم تُفقد الإجابات المحلية.',
  rate_limited: 'تم تقييد المزامنة مؤقتاً؛ أعد المحاولة لاحقاً.',
  network_failure: 'لا توجد شبكة؛ بقيت الإجابات مشفرة محلياً للمحاولة اللاحقة.',
  retryable_failure: 'تعذر إكمال المزامنة؛ بقيت الإجابات المحلية محفوظة.',
};
