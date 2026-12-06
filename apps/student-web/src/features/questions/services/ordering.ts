/**
 * W1b (owner decision A) — the Ordering question contracts shared by every
 * student surface, mirroring the matching.ts discipline: the shared
 * QuestionRow board, the offline exam player (OfflineExamPage), the online
 * exam run (ExamPage), practice (PracticePage) and the exam review
 * (ExamReviewPage).
 *
 * The owner decision: "The student's selected sequence is meaningful. Capture
 * and preserve the exact order, persist and restore it, transmit it unchanged
 * through the client/server flow, and grade it against the expected sequence.
 * The same items in a different order must be graded differently."
 *
 * Wire shapes (the frozen contract):
 *  - offline bridge capture: {"orderedOptionIds":["<optionUuid>", …]} — the
 *    ids in THE STUDENT'S ORDER, no duplicates, 1..64 items;
 *  - online exam/practice answers: the SAME string field multi-select uses
 *    (answer / selectedAnswer), carrying the JSON array string of option ids
 *    in the student's order (the server grades element-wise);
 *  - the server-side expected sequence is the question's options in AUTHORING
 *    order (the payload order) — which is exactly why an UNANSWERED ordering
 *    question must never be displayed in the payload order.
 */

/** True for the Ordering question type (case-insensitive, like isMatchingType). */
export const isOrderingType = (type: string | null | undefined) =>
  (type ?? '').toLowerCase() === 'ordering';

/**
 * FNV-1a 32-bit string hash — the deterministic shuffle's ranking key. Purely
 * arithmetic: same input → same output on every run, platform and remount (NO
 * Math.random anywhere in the ordering surface). The exact algorithm, so the
 * native side / tests can mirror it if ever needed:
 *
 *   hash = 0x811c9dc5                     // 2166136261, the FNV offset basis
 *   for each UTF-16 code unit `unit` of the input:
 *     hash = hash XOR unit
 *     hash = Math.imul(hash, 0x01000193)  // 16777619, the FNV prime
 *   return hash >>> 0                     // force unsigned 32-bit
 */
function fnv1aHash(text: string): number {
  let hash = 0x811c9dc5;
  for (let index = 0; index < text.length; index++) {
    hash ^= text.charCodeAt(index);
    hash = Math.imul(hash, 0x01000193);
  }
  return hash >>> 0;
}

/**
 * The DETERMINISTIC display shuffle for an UNANSWERED Ordering question.
 * The server's expected sequence is the options in AUTHORING order (the
 * payload order), so displaying that order would display the answer. Instead
 * every option is ranked by hash(`${seed}:${optionId}`) (FNV-1a above) and
 * the list is sorted by that key — a pure function of (seed, option ids),
 * stable across remounts/restarts, no randomness. Ties (identical hashes —
 * astronomically unlikely, but possible) break by payload index so the sort
 * is total and the output is always a permutation of the input.
 *
 * Callers seed with `${questionId}:${scopeId}` where scopeId is the offline
 * packageId / exam sessionId / practice sessionId — the shuffle is stable per
 * question per run-context, and differs across contexts. Once the student has
 * ANY captured arrangement (or a restored pending answer) the caller renders
 * THAT arrangement instead.
 */
export function deterministicOrderShuffle(optionIds: string[], seed: string): string[] {
  return optionIds
    .map((id, index) => ({ id, index, key: fnv1aHash(`${seed}:${id}`) }))
    .sort((a, b) => (a.key !== b.key ? a.key - b.key : a.index - b.index))
    .map((entry) => entry.id);
}

/**
 * Parses a recorded Ordering sequence (the online wire field): a JSON array
 * string of option ids. The order is preserved verbatim; anything else yields
 * [] — the honest state for a malformed record, never a crash (the same
 * discipline as parseMatchingAnswer / parseSelectedAnswer).
 */
export function parseOrderedAnswer(raw: string | null | undefined): string[] {
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    if (Array.isArray(parsed) && parsed.length > 0 && parsed.every((item) => typeof item === 'string')) return parsed;
  } catch {
    // Not a JSON array — treat as no recorded sequence.
  }
  return [];
}
