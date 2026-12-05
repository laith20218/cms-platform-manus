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

public record OfflineAnswerDto(Guid QuestionId, string SelectedOptionId, int DurationSeconds, DateTime AnsweredAt, bool IsCorrect);

public record SyncResultDto(int TotalSynced, int SuccessCount, int FailedCount, List<string> Errors, UpdatedStatsDto? UpdatedStats);

public record UpdatedStatsDto(int QuestionsAnswered, int CorrectAnswers, double Accuracy, int CurrentStreak);

public record OfflinePackageListItemDto(Guid PackageId, string SubjectName, string? ExamTitle, int QuestionsCount, DateTime DownloadedAt, DateTime ExpiresAt, bool IsExpired, int QuestionsAnswered);

/// <summary>Minimal server-confirmed package state for local revocation enforcement; contains no encrypted payload or key material.</summary>
public record OfflinePackageStatusDto(Guid PackageId, string Status, DateTime ExpiresAt, DateTime? RevokedAt, DateTime ConfirmedAt);
