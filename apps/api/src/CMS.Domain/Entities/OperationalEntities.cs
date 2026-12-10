using System.Net;
using CMS.Domain.Common;
using CMS.Domain.Enums;
using CMS.Domain.Exceptions;

namespace CMS.Domain.Entities;

/// <summary>
/// A single answer submitted by a student, either from a direct question flow or an exam session.
/// </summary>
public class AttemptLog : BaseEntity
{
    public Guid StudentId { get; set; }
    public Guid QuestionId { get; set; }
    public Guid? ExamSessionId { get; set; }
    public Guid? ExamSessionQuestionId { get; set; }
    public string? SelectedAnswer { get; set; }
    public bool IsCorrect { get; set; }
    public bool IsFirstAttempt { get; set; }
    public int AttemptNumber { get; set; }
    public int? DurationSeconds { get; set; }
    public bool IsOffline { get; set; }
    public DateTime AnsweredAt { get; set; } = DateTime.UtcNow;
    public DateTime? SyncedAt { get; set; }

    /// <summary>
    /// F4 (2026-12) — the client-generated stable identity of ONE attempt of ONE
    /// question ("$attemptId:$questionId"), delivered with offline syncs. A repeated
    /// AttemptKey is the SAME attempt: idempotent redelivery acks without creating a
    /// duplicate log. A NEW key (an intentional retake) is a NEW attempt identity and
    /// is never deduplicated against a prior completed attempt. NULL on every legacy
    /// row and on pre-F4 clients (which keep the legacy per-question dedup).
    /// </summary>
    public string? AttemptKey { get; set; }

    /// <summary>
    /// F4 — WHEN the server assigned its grade; NULL = recorded-but-ungraded (an
    /// Essay answer — the D13 practice precedent: it counts as answered, never as
    /// correct/incorrect, and no correctness is faked into [IsCorrect]). Graded
    /// answer types always carry a value.
    /// </summary>
    public DateTime? GradedAt { get; set; }

    public Student Student { get; set; } = null!;
    public Question Question { get; set; } = null!;
    public ExamSession? ExamSession { get; set; }
    public ExamSessionQuestion? ExamSessionQuestion { get; set; }
}

/// <summary>
/// A student's in-progress or completed attempt for an exam.
/// </summary>
public class ExamSession : BaseEntity
{
    public Guid StudentId { get; set; }
    public Guid ExamId { get; set; }
    public DateTime StartedAt { get; set; } = DateTime.UtcNow;
    public DateTime ExpiresAt { get; set; }
    public DateTime? CompletedAt { get; set; }
    public DateTime? SubmittedAt { get; set; }
    public DateTime? TimedOutAt { get; set; }
    public DateTime? CancelledAt { get; set; }
    public DateTime? AnalyticsRecordedAt { get; set; }
    public int? DurationSeconds { get; set; }
    public int DurationMinutesSnapshot { get; set; }
    public decimal PassingScoreSnapshot { get; set; }
    public bool ShowResultsImmediatelySnapshot { get; set; }
    public bool AllowReviewSnapshot { get; set; }
    public bool ShowCorrectAnswersSnapshot { get; set; }
    public bool ShowExplanationsSnapshot { get; set; }
    public int CurrentQuestionOrder { get; set; }
    public string? StartIdempotencyKey { get; set; }
    public int TotalQuestions { get; set; }
    public int AnsweredQuestions { get; set; }
    public int CorrectAnswers { get; set; }
    public double? Score { get; set; }
    public bool? Passed { get; set; }
    public ExamSessionStatus Status { get; set; } = ExamSessionStatus.InProgress;
    public bool IsFirstAttempt { get; set; }

    /// <summary>Push 11.5.2 (N8): column exists on production since the lost
    /// Phase53ExamAttemptPolicy migration but was never mapped. Registered here so the
    /// EF model snapshot matches production 1:1. Dead column — no code reads/writes it.</summary>
    public bool CountsAgainstLimit { get; set; } = true;

    public Student Student { get; set; } = null!;
    public Exam Exam { get; set; } = null!;
    public ICollection<ExamSessionQuestion> SessionQuestions { get; set; } = new List<ExamSessionQuestion>();
    public ICollection<AttemptLog> AttemptLogs { get; set; } = new List<AttemptLog>();
}

/// <summary>
/// Metadata and security state for a library asset stored outside the application database.
/// </summary>
public class LibraryFile : AuditableEntity
{
    public Guid SubjectId { get; set; }
    public Guid? LectureId { get; set; }
    public LibraryFileType Type { get; set; }
    /// <summary>Institutional content category (منهاج/محاضرة/تلخيص/أفكار ذهبية). NULL on legacy rows.</summary>
    public LibraryFileCategory? Category { get; set; }
    public string Title { get; set; } = string.Empty;

    /// <summary>Wave 20.3 (owner decision 1) — the student-facing six-digit public code
    /// ("000000"–"999999", zero-padded). Auto-assigned at row creation, unique per table,
    /// always rendered next to the title, searchable by name OR code. NULL only on rows
    /// that predate the backfill migration (the migration fills every existing row).</summary>
    public string? PublicCode { get; private set; }

    /// <summary>W20.3 — assigns the (collision-checked) generated code once, at creation.</summary>
    public void AssignPublicCode(string code) => PublicCode = code;

    public string? Description { get; set; }
    public string FileUrl { get; set; } = string.Empty;
    public long FileSize { get; set; }
    public string? FileFormat { get; set; }
    public int? DurationSeconds { get; set; }
    public int? PagesCount { get; set; }
    public string? ThumbnailUrl { get; set; }
    public string? YoutubeVideoId { get; set; }
    public List<string> Tags { get; set; } = new();
    public int ViewsCount { get; set; }
    public int FavoritesCount { get; set; }
    public ContentStatus Status { get; set; } = ContentStatus.Draft;
    public VirusScanStatus VirusScanStatus { get; set; } = VirusScanStatus.Pending;

    // ===== Wave 13 (F3) — HTML player pipeline =====

    /// <summary>
    /// Trusted-content flag for text/html files (Q1 ruling): when true, the sanitizer
    /// uses the script-PRESERVING policy (our own team-built interactive lessons, G-1)
    /// and the injected CSP carries script-src 'unsafe-inline'. When false (default —
    /// including every legacy row), the strict policy strips all scripts and the CSP
    /// has no script-src at all. Virus scanning runs for BOTH paths.
    /// </summary>
    public bool EnableScripts { get; set; }

    /// <summary>HTML sanitize→CSP pipeline state. NULL for non-HTML files and legacy rows
    /// (mirrors <see cref="PdfProcessingStatus"/>; the admin list renders the badge).</summary>
    public ContentProcessingStatus? ContentProcessingStatus { get; set; }

    // ===== Push 10.3 — rich media metadata + transcoding lifecycle =====
    // Title and Description already exist on the entity; the new metadata surface is
    // Difficulty, plus the HLS pipeline columns (FileUrl remains the source-object key).

    /// <summary>Learning difficulty for catalog filtering. Defaults to Easy; shared with the
    /// question domain's scale (Easy=0, Medium=1, Hard=2).</summary>
    public Difficulty Difficulty { get; set; } = Difficulty.Easy;

    /// <summary>FFmpeg pipeline state. NULL for non-video files / legacy rows.</summary>
    public ProcessingStatus? ProcessingStatus { get; set; }

    /// <summary>Object-storage key of the generated HLS master playlist
    /// ({FileUrl}/hls/master.m3u8). NULL until the pipeline reaches Ready — playback
    /// keeps using FileUrl until a later push switches the player to HLS.</summary>
    public string? HlsKey { get; set; }

    /// <summary>Push 10.7 — admin-selected transcoding target (Auto = source-driven
    /// ladder; a concrete rung encodes exactly one rendition). Non-video files carry
    /// the column too (Auto) but the pipeline never reads it for them.</summary>
    public TargetQuality TargetQuality { get; set; } = TargetQuality.Auto;

    // ===== Wave 11.9 — Ghostscript PDF pre-processing pipeline =====

    /// <summary>Ghostscript font re-embedding state. NULL for non-PDF files / legacy rows
    /// (mirrors <see cref="ProcessingStatus"/>; the admin UI polls this column).</summary>
    public PdfProcessingStatus? PdfProcessingStatus { get; set; }

    /// <summary>English technical failure details from the pipeline (Ghostscript stderr
    /// tail / storage errors) — surfaced in the admin error modal only while
    /// <see cref="PdfProcessingStatus"/> is Failed. NULL otherwise.</summary>
    public string? ProcessingError { get; set; }

    // ===== PR-5 — provider-neutral object-retention lifecycle =====
    // Active → Archived/Tombstoned → Quarantine | Retention Pending → Restorable or
    // Final Deletion. NULL on the column means Active (legacy rows predate the
    // lifecycle). A normal archive/delete never physically removes the stored object;
    // the separate final-deletion operation (purge) is the only path that does.

    /// <summary>Retention lifecycle state. NULL = Active (legacy rows).</summary>
    public LibraryRetentionState? RetentionState { get; private set; }

    /// <summary>When the row entered quarantine (actor in QuarantinedBy, reason in QuarantineReason).</summary>
    public DateTime? QuarantinedAt { get; private set; }

    public Guid? QuarantinedBy { get; private set; }

    /// <summary>Required, admin-supplied reason (≤ 500 chars). Never exposed to students.</summary>
    public string? QuarantineReason { get; private set; }

    /// <summary>PR-5 — pulls the asset from circulation on suspicion (malware, legal
    /// hold, content review). The row is NOT tombstoned and the stored object is NOT
    /// touched; students stop seeing the file (status → Archived) and an admin can
    /// restore it without data loss. Only Active (non-tombstoned) rows qualify.</summary>
    public void Quarantine(Guid quarantinedBy, string reason)
    {
        if (string.IsNullOrWhiteSpace(reason))
            throw new DomainException("سبب العزل مطلوب لعزل ملف المكتبة");
        if (DeletedAt.HasValue)
            throw new DomainException("لا يمكن عزل ملف محذوف — الملف قيد الاحتجاز بالفعل");
        if (RetentionState == LibraryRetentionState.Quarantined)
            throw new DomainException("الملف معزول بالفعل");
        if (RetentionState == LibraryRetentionState.RetentionPending)
            throw new DomainException("لا يمكن عزل ملف قيد الاحتجاز — استعلم حالته أولاً");

        RetentionState = LibraryRetentionState.Quarantined;
        Status = ContentStatus.Archived; // hidden from students while quarantined
        QuarantinedAt = DateTime.UtcNow;
        QuarantinedBy = quarantinedBy;
        QuarantineReason = reason.Trim().Length > 500 ? reason.Trim()[..500] : reason.Trim();
        UpdatedAt = DateTime.UtcNow;
    }

    /// <summary>PR-5 — lifts quarantine back to circulation. The file returns as Draft
    /// (a deliberate republish gate: the quarantine reason is reviewed first).</summary>
    public void RestoreFromQuarantine()
    {
        if (RetentionState != LibraryRetentionState.Quarantined)
            throw new DomainException("الملف ليس معزولاً — لا يوجد عزل لإلغائه");
        if (DeletedAt.HasValue)
            throw new DomainException("الملف محذوف ومعزول معاً — استعده من قائمة الاحتجاز لإزالة الحالتين معاً");

        RetentionState = null; // Active
        QuarantinedAt = null;
        QuarantinedBy = null;
        QuarantineReason = null;
        Status = ContentStatus.Draft;
        UpdatedAt = DateTime.UtcNow;
    }

    /// <summary>PR-5 — restores a soft-deleted (tombstoned) row. The tombstone clears
    /// and the file returns as Draft (republish is a deliberate, separate step). Also
    /// lifts quarantine when both states stacked on the row.</summary>
    public void RestoreFromTombstone()
    {
        if (DeletedAt.HasValue)
        {
            DeletedAt = null;
            DeletedBy = null;
            QuarantinedAt = null;
            QuarantinedBy = null;
            QuarantineReason = null;
            RetentionState = null; // Active
            Status = ContentStatus.Draft;
            UpdatedAt = DateTime.UtcNow;
            return;
        }
        if (RetentionState == LibraryRetentionState.Quarantined)
        {
            RestoreFromQuarantine();
            return;
        }
        throw new DomainException("الملف ليس محذوفاً — لا يوجد ما يُستعاد");
    }

    /// <summary>PR-5 — marks the row tombstoned with the retention-pending state. Used
    /// by the normal (soft) delete path; the stored object is never touched here. A
    /// quarantined row keeps its quarantine fields (still purge-eligible, restorable).</summary>
    public void Tombstone(Guid deletedBy)
    {
        if (DeletedAt.HasValue)
            throw new DomainException("الملف محذوف بالفعل");

        DeletedAt = DateTime.UtcNow;
        DeletedBy = deletedBy;
        Status = ContentStatus.Deleted;
        if (RetentionState != LibraryRetentionState.Quarantined)
            RetentionState = LibraryRetentionState.RetentionPending;
        UpdatedAt = DateTime.UtcNow;
    }

    public Subject Subject { get; set; } = null!;
    public Lecture? Lecture { get; set; }
    public ICollection<LibraryView> Views { get; set; } = new List<LibraryView>();
    public ICollection<Favorite> Favorites { get; set; } = new List<Favorite>();
}

/// <summary>
/// A student's progress record for a library asset.
/// </summary>
public class LibraryView : BaseEntity
{
    public Guid StudentId { get; set; }
    public Guid FileId { get; set; }
    public int? DurationSeconds { get; set; }
    public int? PagesViewed { get; set; }
    public decimal? CompletionPercentage { get; set; }
    public DateTime ViewedAt { get; set; } = DateTime.UtcNow;

    public Student Student { get; set; } = null!;
    public LibraryFile File { get; set; } = null!;
}

/// <summary>
/// An explicit acknowledgement by a student that a lecture has been completed.
/// One durable record exists for each student and lecture pair.
/// </summary>
public class LectureCompletion : BaseEntity
{
    public Guid StudentId { get; set; }
    public Guid LectureId { get; set; }
    public DateTime CompletedAt { get; set; } = DateTime.UtcNow;

    public Student Student { get; set; } = null!;
    public Lecture Lecture { get; set; } = null!;
}

/// <summary>
/// A device trusted for a student account. A single active binding enforces the device-control policy.
/// </summary>
public class DeviceBinding : BaseEntity
{
    public Guid StudentId { get; set; }
    public string DeviceFingerprint { get; set; } = string.Empty;
    public string? DeviceName { get; set; }
    public string? DeviceType { get; set; }
    public string? Os { get; set; }
    public string? Browser { get; set; }
    /// <summary>Base64-encoded SubjectPublicKeyInfo for the Android Keystore key bound to this installation. Never stores private key material.</summary>
    public string? OfflinePackagePublicKeySpki { get; set; }
    public string? UserAgent { get; set; }
    public IPAddress? IpAddress { get; set; }
    public bool IsActive { get; set; }
    public DateTime BoundAt { get; set; } = DateTime.UtcNow;
    public DateTime LastUsed { get; set; } = DateTime.UtcNow;

    public Student Student { get; set; } = null!;
}

/// <summary>
/// A student bookmark for a question, library asset, or course episode. At least one target
/// identifier is required by application logic (enforced by ck_favorites_exactly_one_target).
/// Push 11.3: CourseEpisodeId extends the polymorphic target set — a whole EPISODE can be
/// favorited from the player's star button. Timeline clips remain a separate concept
/// (MediaBookmark points INSIDE a video timeline; Favorite marks a whole asset).
/// </summary>
public class Favorite : BaseEntity
{
    public Guid StudentId { get; set; }
    public Guid? QuestionId { get; set; }
    public Guid? LibraryFileId { get; set; }

    /// <summary>Push 11.3 — whole-episode favorite (player star button). Mutually exclusive
    /// with QuestionId/LibraryFileId via the ternary CHECK constraint.</summary>
    public Guid? CourseEpisodeId { get; set; }

    public Student Student { get; set; } = null!;
    public Question? Question { get; set; }
    public LibraryFile? LibraryFile { get; set; }
    public CourseEpisode? CourseEpisode { get; set; }
}

/// <summary>
/// W15.0 — a student-owned NAMED list of questions ("custom favorites list", e.g.
/// «Anatomy - Hard"). Deliberately SEPARATE from the flat polymorphic Favorite bucket:
/// the favorites table's filtered unique indexes forbid the same question appearing
/// twice for one student, while list membership is (list, question)-scoped. The header
/// follows the AuditableEntity pattern (soft-delete capable); CreatedBy carries the
/// owning student's id.
/// </summary>
public class FavoriteList : AuditableEntity
{
    public Guid StudentId { get; private set; }

    /// <summary>Display name — required, clamped to 100 characters by the handler.</summary>
    public string Name { get; private set; } = string.Empty;

    public string? Description { get; private set; }

    /// <summary>Optional color chip (e.g. "#e11d48"). Pure presentation metadata.</summary>
    public string? Color { get; private set; }

    public Student Student { get; private set; } = null!;
    public ICollection<FavoriteListItem> Items { get; private set; } = new List<FavoriteListItem>();

    public static FavoriteList Create(Guid studentId, string name, string? description, string? color)
    {
        if (studentId == Guid.Empty)
            throw new DomainException("StudentId is required");
        if (string.IsNullOrWhiteSpace(name))
            throw new DomainException("اسم القائمة مطلوب", "FAVORITE_LIST_NAME_REQUIRED");

        return new FavoriteList
        {
            StudentId = studentId,
            Name = name.Trim(),
            Description = string.IsNullOrWhiteSpace(description) ? null : description.Trim(),
            Color = string.IsNullOrWhiteSpace(color) ? null : color.Trim(),
            CreatedBy = studentId
        };
    }

    /// <summary>
    /// Offline lists sync (Owner decision 2026-12): creates the row with the
    /// CLIENT's stable list id (generated offline, applied verbatim on sync)
    /// so offline-created lists keep one identity across the offline/online
    /// boundary. The id must be a client-generated GUID — ownership is still
    /// enforced on every later op, and a colliding id is handled honestly by
    /// the sync handler (idempotent ack / revive / reject), never a silent
    /// overwrite.
    /// </summary>
    public static FavoriteList CreateWithId(Guid id, Guid studentId, string name, string? description, string? color)
    {
        var list = Create(studentId, name, description, color);
        if (id != Guid.Empty)
            list.Id = id;
        return list;
    }

    /// <summary>
    /// Partial update (rename / re-color): null fields stay unchanged; a name must stay
    /// non-empty. Empty strings clear Description/Color back to null.
    /// </summary>
    public void Update(string? name, string? description, string? color)
    {
        if (name is not null)
        {
            if (string.IsNullOrWhiteSpace(name))
                throw new DomainException("اسم القائمة مطلوب", "FAVORITE_LIST_NAME_REQUIRED");
            Name = name.Trim();
        }
        if (description is not null)
            Description = description.Trim();
        if (color is not null)
            Color = color.Trim();
        UpdatedAt = DateTime.UtcNow;
    }
}

/// <summary>
/// W15.0 — one question's membership in a student's FavoriteList. Join-row semantics
/// follow the ExamCourseItem precedent: both FKs CASCADE (a membership row is
/// meaningless without its list OR its question), and (FavoriteListId, QuestionId) is
/// unique. CreatedAt (from BaseEntity) doubles as the "added at" timestamp for
/// recently-added-first ordering inside a list.
/// </summary>
public class FavoriteListItem : BaseEntity
{
    public Guid FavoriteListId { get; private set; }
    public Guid QuestionId { get; private set; }

    public FavoriteList List { get; private set; } = null!;
    public Question Question { get; private set; } = null!;

    public static FavoriteListItem Create(Guid favoriteListId, Guid questionId)
    {
        if (favoriteListId == Guid.Empty)
            throw new DomainException("FavoriteListId is required");
        if (questionId == Guid.Empty)
            throw new DomainException("QuestionId is required");

        return new FavoriteListItem { FavoriteListId = favoriteListId, QuestionId = questionId };
    }
}

/// <summary>
/// A student-reported issue against a question.
/// </summary>
public class ErrorReport : BaseEntity
{
    public Guid StudentId { get; set; }
    public Guid QuestionId { get; set; }
    public ErrorReportReason ReasonType { get; set; }
    /// <summary>
    /// Wave 14.1 (D12): report classification so question reports can be triaged
    /// (typo / wrong answer / bad image / other). Defaults to Other; legacy rows
    /// are backfilled to Other by the W14.1 migration (meaning preserved).
    /// NOTE: QuestionId itself predates this wave — it is the required FK added
    /// with Phase59, left untouched here (spec delta disclosed in WIP_STATUS).
    /// </summary>
    public ReportType ReportType { get; set; } = ReportType.Other;
    public string? Description { get; set; }
    public string? ScreenshotUrl { get; set; }
    public ErrorReportStatus Status { get; set; } = ErrorReportStatus.Pending;
    public Guid? AssignedTo { get; set; }      // P1-09: admin assigned to review
    public Guid? ReviewedBy { get; set; }       // P1-09: admin who started review
    public DateTime? ReviewedAt { get; set; }    // P1-09: when review started
    public Guid? ResolvedBy { get; set; }
    public DateTime? ResolvedAt { get; set; }
    public string? ResolutionNotes { get; set; }

    public Student Student { get; set; } = null!;
    public Question Question { get; set; } = null!;
    public Admin? Resolver { get; set; }
    public Admin? Assignee { get; set; }
    public Admin? Reviewer { get; set; }
}

/// <summary>
/// A notification created by an administrator for an eligible target audience.
/// </summary>
public class Notification : BaseEntity
{
    public NotificationType Type { get; set; }
    public string Title { get; set; } = string.Empty;
    public string Body { get; set; } = string.Empty;
    public string? Icon { get; set; }
    public string? ActionUrl { get; set; }
    public string? ActionLabel { get; set; }
    public TargetType TargetType { get; set; }
    public Guid? TargetId { get; set; }
    public DateTime? ScheduledAt { get; set; }
    public DateTime? SentAt { get; set; }
    public DateTime? ExpiresAt { get; set; }  // P1-10: optional expiry
    public string Status { get; set; } = "draft";
    public Guid SentBy { get; set; }

    public Admin Sender { get; set; } = null!;
    public ICollection<NotificationDelivery> Deliveries { get; set; } = new List<NotificationDelivery>();
}

/// <summary>
/// Delivery status for a notification sent to a particular student.
/// </summary>
public class NotificationDelivery : BaseEntity
{
    public Guid NotificationId { get; set; }
    public Guid StudentId { get; set; }
    public NotificationChannel Channel { get; set; }
    public DeliveryStatus Status { get; set; } = DeliveryStatus.Pending;
    public DateTime? SentAt { get; set; }
    public DateTime? DeliveredAt { get; set; }
    public DateTime? ReadAt { get; set; }
    public DateTime? ClickedAt { get; set; }
    public string? FailureReason { get; set; }

    public Notification Notification { get; set; } = null!;
    public Student Student { get; set; } = null!;
}

/// <summary>
/// An auditable security event associated with a student and/or administrator.
/// </summary>
public class SecurityLog : BaseEntity
{
    public Guid? StudentId { get; set; }
    public Guid? AdminId { get; set; }
    public SecurityEventType EventType { get; set; }
    public SecuritySeverity Severity { get; set; }
    public string Description { get; set; } = string.Empty;
    public IPAddress? IpAddress { get; set; }
    public string? UserAgent { get; set; }
    public string? DeviceFingerprint { get; set; }
    public string CorrelationId { get; set; } = string.Empty;

    public Student? Student { get; set; }
    public Admin? Admin { get; set; }
}

/// <summary>Durable ownership and lifecycle record for an encrypted offline package.</summary>
public class OfflinePackageRecord : BaseEntity
{
    public OfflinePackageRecord() { }
    public OfflinePackageRecord(Guid packageId) => Id = packageId;

    public Guid StudentId { get; set; }
    public string InstallationId { get; set; } = string.Empty;
    public int ContentVersion { get; set; }
    public string IdempotencyHash { get; set; } = string.Empty;
    public string ManifestJson { get; set; } = string.Empty;
    public string CiphertextBase64Url { get; set; } = string.Empty;
    public string TagBase64Url { get; set; } = string.Empty;
    public string WrappedKeyBase64Url { get; set; } = string.Empty;
    public string KeyReleaseToken { get; set; } = string.Empty;
    public DateTime IssuedAt { get; set; }
    public DateTime ExpiresAt { get; set; }
    public DateTime? RevokedAt { get; set; }
    public string Status { get; set; } = "active";

    /// <summary>
    /// Offline follow-up (Owner decision): WHO revoked this package —
    /// <see cref="OfflinePackageRevocation.Student"/> ("student", student self-service
    /// deletion) or <see cref="OfflinePackageRevocation.Admin"/> ("admin", an
    /// administrator-originated revocation through the admin panel). Null until the
    /// package is revoked. The distinction is authoritative on the wire: clients use it
    /// to separate the student-confirmation flow from the immediate admin-revocation
    /// deletion path. Expiry is NOT a revocation (derive it client-side from ExpiresAt).
    /// </summary>
    public string? RevokedBy { get; set; }

    public Student Student { get; set; } = null!;
}

/// <summary>
/// Offline follow-up (Owner decision): revocation sources for
/// <see cref="OfflinePackageRecord.RevokedBy"/>. Only these two values ever exist.
/// </summary>
public static class OfflinePackageRevocation
{
    /// <summary>Student self-service deletion of their own package.</summary>
    public const string Student = "student";

    /// <summary>Administrator-originated revocation through the admin panel.</summary>
    public const string Admin = "admin";
}

/// <summary>Durable audit record for offline package issuance, key release and revocation.</summary>
public class OfflineKeyReleaseLog : BaseEntity
{
    public Guid PackageId { get; set; }
    public Guid StudentId { get; set; }
    public string InstallationId { get; set; } = string.Empty;
    public string Action { get; set; } = string.Empty;
    public bool Succeeded { get; set; }
    public string? Reason { get; set; }
    public DateTime OccurredAt { get; set; } = DateTime.UtcNow;

    public Student Student { get; set; } = null!;
    public OfflinePackageRecord Package { get; set; } = null!;
}
