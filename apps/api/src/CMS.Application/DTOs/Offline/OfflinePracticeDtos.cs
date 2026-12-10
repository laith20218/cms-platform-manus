using System.Text.Json.Serialization;

namespace CMS.Application.DTOs.Offline;

// ============================================================================
// Offline PRACTICE packages (Owner decision, 2026-12 "offline question-bank
// learning"): contentVersion 3. The v2 contract shipped the student surface
// WITHOUT grading keys (grading stayed server-side at sync). The owner
// decision for the offline PRACTICE bank requires IMMEDIATE offline feedback:
// the student must see correctness + the explanation while offline, retry, and
// change answers. Therefore v3 ships the answer key + explanation INSIDE the
// same AES-256-GCM envelope (encrypted at rest, signed manifest, entitlement
// and revocation gates unchanged) and, on sync, records PRACTICE history only
// — never an official ExamSession/AttemptLog/grade write (verified by tests).
// ============================================================================

/// <summary>Encrypted offline PRACTICE package envelope — identical transport shape to the v2 exam package; only the plaintext payload differs (see <see cref="OfflinePracticePayloadDto"/>).</summary>
public record OfflinePracticePackageDto(
    Guid PackageId,
    Guid SubjectId,
    string SubjectName,
    int QuestionsCount,
    DateTime DownloadedAt,
    DateTime ExpiresAt,
    object Manifest,
    string CiphertextBase64Url,
    string TagBase64Url,
    string WrappedKeyBase64Url,
    string KeyReleaseToken
);

/// <summary>
/// The contentVersion 3 PLAINTEXT payload (what travels inside the AES-GCM
/// envelope): a typed envelope object, NOT a bare array like v2 — the client
/// discriminates v2/v3 by manifest.contentVersion and never parses one as the
/// other. `kind` is the explicit discriminator; `anchorExamModelId` is the
/// published exam the offline practice session anchors to at sync (the same
/// anchor rule as online categorized practice); the questions carry the full
/// academic metadata the offline bank needs for parity with online discovery
/// (year, tags, paragraph tag, lecture id + title, difficulty) plus the
/// answer key.
/// </summary>
public record OfflinePracticePayloadDto(
    [property: JsonPropertyName("kind")] string Kind,
    [property: JsonPropertyName("schemaVersion")] int SchemaVersion,
    [property: JsonPropertyName("subjectId")] Guid SubjectId,
    [property: JsonPropertyName("anchorExamModelId")] Guid AnchorExamModelId,
    [property: JsonPropertyName("issuedAt")] DateTime IssuedAt,
    [property: JsonPropertyName("questions")] List<OfflinePracticeQuestionDto> Questions
);

/// <summary>
/// One practice-bank question. Superset of the v2 <see cref="OfflineQuestionDto"/>
/// student surface PLUS the offline answer key. The key is the GRADING key the
/// online server uses (option correctness, matching pairs, ordering sequence,
/// essay model answer) — the offline client grades locally with exactly these
/// values; the server RE-GRADES authoritatively at sync.
/// </summary>
public record OfflinePracticeQuestionDto(
    Guid Id,
    string Text,
    string? TextHtml,
    string Type,
    string Difficulty,
    int? Year,
    List<string> Tags,
    string? ParagraphTag,
    /// <summary>Academic parity: the question's lecture reference (null = bank-wide).</summary>
    Guid? LectureId,
    /// <summary>Lecture title snapshot for the offline categorized lens (lecture → paragraphTag tree).</summary>
    string? LectureTitle,
    string? Reference,
    string Explanation,
    string? ExplanationHtml,
    OfflineMatchingDto? Matching,
    List<OfflineOptionDto> Options,
    List<OfflineImageDto> Images,
    int OmittedImageCount,
    /// <summary>The offline grading key (Owner decision: immediate offline feedback).</summary>
    OfflineAnswerKeyDto? AnswerKey
);

/// <summary>
/// The offline answer key of ONE question, per grading model. EXACTLY ONE of
/// the payloads is populated, matching the question type:
///  - Mcq / TrueFalse → <see cref="CorrectOptionId"/> (single id);
///  - MultipleSelect / Clinical / ImageBased / Interactive → <see cref="CorrectOptionIds"/> (SET equality);
///  - Ordering → <see cref="CorrectOrderOptionIds"/> (SEQUENCE, element-wise);
///  - Matching → <see cref="CorrectPairs"/> (the full correct map; multi-map payloads carry one pair per (prompt,target));
///  - Essay → <see cref="EssayModelAnswer"/> (no local grade — self-comparison, isCorrect = null).
/// The online surface ships NONE of these; the offline PRACTICE contract ships
/// them inside the encrypted envelope only.
/// </summary>
public record OfflineAnswerKeyDto(
    [property: JsonPropertyName("correctOptionId")] Guid? CorrectOptionId,
    [property: JsonPropertyName("correctOptionIds")] List<string>? CorrectOptionIds,
    [property: JsonPropertyName("correctOrderOptionIds")] List<string>? CorrectOrderOptionIds,
    [property: JsonPropertyName("correctPairs")] List<OfflineMatchingPairDto>? CorrectPairs,
    [property: JsonPropertyName("essayModelAnswer")] string? EssayModelAnswer
);

// ============================================================================
// Offline practice-history sync (PRACTICE records only — the owner decision
// forbids any official exam/grade effect; tests prove it).
// ============================================================================

/// <summary>Batch sync request of offline PRACTICE answers. The answer wire format is EXACTLY the online practice `SelectedAnswer` string contract (single id | JSON id array | JSON pairs array | essay text | ordered JSON array) so server grading reuses the same rules.</summary>
public record SyncOfflinePracticeDto(
    Guid PackageId,
    List<OfflinePracticeAnswerDto> Answers
);

/// <summary>One offline practice answer: the question, the final selected answer (online wire format), when answered, how long the student worked, and a client-stable attempt key for idempotency diagnostics.</summary>
public record OfflinePracticeAnswerDto(
    Guid QuestionId,
    string SelectedAnswer,
    DateTime AnsweredAt,
    int DurationSeconds,
    string? AttemptKey
);

/// <summary>Per-answer ack: submission order preserved so the client maps verdicts back by position.</summary>
public record OfflinePracticeAnswerResultDto(
    Guid QuestionId,
    bool Accepted,
    /// <summary>The SERVER's authoritative grade for the accepted answer (null = essay, recorded ungraded).</summary>
    bool? IsCorrect,
    /// <summary>Localized rejection reason (not in package / expired / superseded by a newer answer / …). Rejected answers stay pending client-side.</summary>
    string? Reason
);

/// <summary>Honest aggregate: 2xx ≠ everything synced.</summary>
public record SyncOfflinePracticeResultDto(
    int TotalSubmitted,
    int Accepted,
    int Rejected,
    List<OfflinePracticeAnswerResultDto> Results
);
