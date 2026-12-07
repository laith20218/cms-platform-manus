namespace CMS.Application.DTOs.Offline;

/// <summary>Encrypted offline package envelope. Plaintext questions and raw AES keys are never returned.</summary>
public record OfflinePackageDto(
    Guid PackageId,
    Guid SubjectId,
    Guid? ExamId,
    string SubjectName,
    string? ExamTitle,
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
/// F3 (2026-12) — the COMPLETE offline question content, contentVersion 2. The v1
/// payload carried only id/text/type/difficulty/tags/options; the owner decision
/// requires the offline package to be content-complete: rich/HTML text, options
/// with stable IDs (+ their HTML/image), explanations (plain + HTML), the matching
/// prompts/targets (the STUDENT surface — the correct-pairs map is a grading key
/// and is STRIPPED before serialization), references, paragraph grouping, and the
/// question images/attachments INLINED as data: URLs (bounded, deduplicated) so
/// they render with no network. Correct answers / option correctness are NEVER
/// included — grading stays server-authoritative at sync time.
/// </summary>
public record OfflineQuestionDto(
    Guid Id,
    string Text,
    string? TextHtml,
    string Type,
    string Difficulty,
    int? Year,
    List<string> Tags,
    string? ParagraphTag,
    string? Reference,
    string Explanation,
    string? ExplanationHtml,
    OfflineMatchingDto? Matching,
    List<OfflineOptionDto> Options,
    List<OfflineImageDto> Images,
    /// <summary>Question AND option images omitted (unfetchable/over-cap) — never silent; the client surfaces the sum as package incompleteness.</summary>
    int OmittedImageCount
);

public record OfflineOptionDto(Guid Id, string Letter, string Text, string? TextHtml, string? ImageUrl);

/// <summary>A question image/attachment, inlined as a data: URL when it fit the caps.</summary>
public record OfflineImageDto(string Id, string ImageUrl, string? AltText, string? Caption, int SortOrder);

/// <summary>The matching STUDENT surface: prompts + targets, never the pairs (grading key).</summary>
public record OfflineMatchingDto(
    List<OfflineMatchingItemDto> Prompts,
    List<OfflineMatchingItemDto> Targets,
    bool AllowMultiMap,
    string? PromptNumbering,
    string? TargetNumbering
);

public record OfflineMatchingItemDto(string Id, string Text, int SortOrder);

public record SyncOfflineAnswersDto(Guid PackageId, Guid? ExamSessionId, List<OfflineAnswerDto> Answers);

/// <summary>One submitted prompt→target pair of a Matching (وصل) offline answer.</summary>
public record OfflineMatchingPairDto(Guid PromptId, Guid TargetId);

/// <summary>
/// F4 (2026-12) — one synced offline answer. The legacy single-option field
/// ([SelectedOptionId]) stays for Mcq/TrueFalse compat; the per-type payloads are
/// optional-but-validated: EXACTLY ONE answer shape must be present per answer
/// (single id / option-id set / matching pairs / essay text / ordered option ids)
/// and it must match the question type — otherwise the answer is REJECTED with a
/// per-answer reason (never graded on a guessed shape). [AttemptKey] is the
/// client-generated stable identity of ONE attempt of ONE question
/// ("$attemptId:$questionId"): a repeated key is the SAME attempt (idempotent
/// redelivery — no duplicate AttemptLog), a new key (an intentional retake) is a
/// NEW attempt identity, never deduplicated.
/// Decision A (2026-12) — [OrderedOptionIds] is the SEQUENCE answer of an Ordering
/// question: the student's exact arrangement, transmitted UNCHANGED (order
/// preserved, duplicates rejected) and graded element-wise against the
/// server-authoritative expected sequence. A legacy set-shaped answer
/// ([SelectedOptionIds]) for an Ordering question is rejected with an explicit
/// reason (never re-interpreted as ordered).
/// </summary>
public record OfflineAnswerDto(
    Guid QuestionId,
    string SelectedOptionId,
    int DurationSeconds,
    DateTime AnsweredAt,
    bool IsCorrect,
    string? AttemptKey = null,
    List<string>? SelectedOptionIds = null,
    List<OfflineMatchingPairDto>? MatchingPairs = null,
    string? EssayText = null,
    List<string>? OrderedOptionIds = null);

/// <summary>
/// F4 — the per-answer acknowledgment. HTTP 2xx ≠ everything synced: only
/// Accepted = true answers are acknowledged (persisted server-side); a rejected
/// answer carries a localized [Reason] and stays pending client-side.
/// </summary>
public record OfflineAnswerResultDto(Guid QuestionId, bool Accepted, string? Reason = null);

/// <summary>
/// F4 — the aggregate stays for legacy clients, but the honest contract is
/// [AnswerResults]: one entry per submitted answer, IN SUBMISSION ORDER, so a
/// client can map acknowledgments back to its pending answers even when several
/// attempts of the same question ride in one batch.
/// </summary>
public record SyncResultDto(
    int TotalSynced,
    int SuccessCount,
    int FailedCount,
    List<string> Errors,
    UpdatedStatsDto? UpdatedStats,
    List<OfflineAnswerResultDto>? AnswerResults = null);

public record UpdatedStatsDto(int QuestionsAnswered, int CorrectAnswers, double Accuracy, int CurrentStreak);

public record OfflinePackageListItemDto(Guid PackageId, string SubjectName, string? ExamTitle, int QuestionsCount, DateTime DownloadedAt, DateTime ExpiresAt, bool IsExpired, int QuestionsAnswered);

/// <summary>Minimal server-confirmed package state for local revocation enforcement; contains no encrypted payload or key material.</summary>
/// <summary>
/// Offline follow-up (Owner decision): the revocation contract — <see cref="Status"/>
/// is the stored lifecycle ("active"/"revoked"; expiry derivable from <see cref="ExpiresAt"/>),
/// and <see cref="RevocationSource"/> names WHO revoked ("student" ordinary /
/// "admin" administrator-originated; null until revoked). Only a server-confirmed
/// "admin" source authorizes the client-side immediate lock+delete path.
/// </summary>
public record OfflinePackageStatusDto(
    Guid PackageId,
    string Status,
    DateTime ExpiresAt,
    DateTime? RevokedAt,
    DateTime ConfirmedAt,
    string? RevocationSource = null);
