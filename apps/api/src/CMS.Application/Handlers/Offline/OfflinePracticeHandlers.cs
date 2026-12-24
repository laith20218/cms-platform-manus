using MediatR;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using CMS.Application.Commands.Offline;
using CMS.Application.DTOs.Offline;
using CMS.Domain.Entities;
using CMS.Domain.Enums;
using CMS.Domain.Exceptions;
using CMS.Application.Interfaces;
using System.Text.Json;
using System.Security.Cryptography;

namespace CMS.Application.Handlers.Offline;

/// <summary>
/// Offline PRACTICE package handlers (Owner decision, 2026-12 — offline
/// question-bank learning):
///
///  - <see cref="DownloadOfflinePracticePackageCommand"/> issues a
///    contentVersion 3 PRACTICE package: the full published practice bank of a
///    subject (the online practice-eligible surface), carrying the STUDENT
///    surface (F3 content-complete serializer) PLUS the offline answer key and
///    the explanation inside the SAME AES-256-GCM envelope — the key is what
///    lets the Android bank grade locally with IMMEDIATE feedback. Official
///    exam content never enters a practice package: the question set is the
///    subject's practice bank (usage Both/Practice), and the anchor exam id
///    rides the payload only as the practice-session persistence key.
///
///  - <see cref="SyncOfflinePracticeCommand"/> lands offline practice answers
///    in PRACTICE HISTORY ONLY: PracticeSession + PracticeAnswer upserts (the
///    online practice write path, latest-wins per question when the offline
///    answer is NEWER than the stored one). It never writes ExamSession,
///    AttemptLog, Question attempt counters, Student grade/streak counters, or
///    any official record — the tests in OfflinePracticeSyncTests prove the
///    isolation on a real Postgres schema.
/// </summary>
public sealed class OfflinePracticeHandlers :
    IRequestHandler<DownloadOfflinePracticePackageCommand, OfflinePracticePackageDto>,
    IRequestHandler<SyncOfflinePracticeCommand, SyncOfflinePracticeResultDto>
{
    /// <summary>
    /// contentVersion 3 — the offline PRACTICE contract (v2 = exam package
    /// WITHOUT keys; the manifest/ECDSA canonical serialization is frozen, so
    /// the discriminator is the version, and the payload itself is a typed
    /// envelope object — never a bare array).
    /// </summary>
    internal const int PracticeContentVersion = 3;

    internal static readonly JsonSerializerOptions PackageJsonOptions = new(JsonSerializerDefaults.General)
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        // v3 shape decision: null fields are OMITTED (only the populated answer-key
        // payload ships per type — Gson on Android consumes `?`/orEmpty null-safely,
        // so absence and explicit null are equivalent client-side; omission keeps
        // the envelope smaller and the contract unambiguous).
        DefaultIgnoreCondition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull,
    };

    private readonly IApplicationDbContext _db;
    private readonly IUnitOfWork _unitOfWork;
    private readonly ICacheService _cache;
    private readonly IConfiguration _configuration;
    private readonly IOfflinePackageLifecycleService _packageLifecycle;
    private readonly ISecurityAuditWriter _audit;
    private readonly IPresignedUrlService _presignedUrls;

    public OfflinePracticeHandlers(
        IApplicationDbContext db,
        IUnitOfWork unitOfWork,
        ICacheService cache,
        IConfiguration configuration,
        IOfflinePackageLifecycleService packageLifecycle,
        ISecurityAuditWriter audit,
        IPresignedUrlService presignedUrls)
    {
        _db = db;
        _unitOfWork = unitOfWork;
        _cache = cache;
        _configuration = configuration;
        _packageLifecycle = packageLifecycle;
        _audit = audit;
        _presignedUrls = presignedUrls;
    }

    private void EnsureOfflineIsExplicitlyEnabled()
    {
        var enabled = bool.TryParse(_configuration["Features:OfflineEnabled"], out var featureEnabled) && featureEnabled;
        var aesGcmImplemented = bool.TryParse(_configuration["Features:OfflineAesGcmImplemented"], out var aesEnabled) && aesEnabled;
        var manifestImplemented = bool.TryParse(_configuration["Features:OfflineManifestImplemented"], out var manifestEnabled) && manifestEnabled;
        var keyReleaseImplemented = bool.TryParse(_configuration["Features:OfflineKeyReleaseImplemented"], out var keyReleaseEnabled) && keyReleaseEnabled;
        var packageIssuanceImplemented = bool.TryParse(_configuration["Features:OfflinePackageIssuanceImplemented"], out var issuanceEnabled) && issuanceEnabled;
        if (!enabled || !aesGcmImplemented || !manifestImplemented || !keyReleaseImplemented || !packageIssuanceImplemented)
            throw new ForbiddenException("التنزيل دون اتصال معطّل حتى اعتماد AES-256-GCM وManifest الموقع وإصدار المفتاح الآمن");
    }

    // =====================================================================
    // Issuance — contentVersion 3 practice package
    // =====================================================================

    public async Task<OfflinePracticePackageDto> Handle(DownloadOfflinePracticePackageCommand req, CancellationToken ct)
    {
        EnsureOfflineIsExplicitlyEnabled();
        var trustedClientRequired = bool.TryParse(_configuration["Features:OfflineTrustedClientImplemented"], out var trustedClientEnabled) && trustedClientEnabled;
        if (trustedClientRequired && string.IsNullOrWhiteSpace(req.OfflinePackagePublicKeySpki))
            throw new ForbiddenException("Offline trusted client device key is required before package issuance");

        await BindOfflinePackagePublicKeyAsync(req.StudentId, req.InstallationId, req.OfflinePackagePublicKeySpki, ct);

        var subject = await _db.Subjects.AsNoTracking()
            .FirstOrDefaultAsync(s => s.Id == req.SubjectId, ct)
            ?? throw new NotFoundException("Subject", req.SubjectId);

        // The PRACTICE-eligible bank of the subject — keep in parity with
        // PracticeHandlers.PracticeEligibleQuestions: published, not deleted,
        // and usable in Practice|Both (never exam-only).
        var questions = await _db.Questions.AsNoTracking()
            .Include(q => q.Options)
            .Include(q => q.Images)
            .Include(q => q.Lecture)
            .Where(q => q.SubjectId == req.SubjectId
                && q.Status == ContentStatus.Published
                && q.DeletedAt == null
                && (q.QuestionUsage == QuestionUsage.Practice || q.QuestionUsage == QuestionUsage.Both))
            .OrderBy(q => q.CreatedAt)
            .ToListAsync(ct);
        if (questions.Count == 0)
            throw new DomainException("لا توجد أسئلة منشورة في هذه المادة", "NO_QUESTIONS");

        // The anchor — the same rule as online categorized practice: the
        // published exam whose composition best covers the subject's bank. It
        // is the PracticeSession persistence key at sync time (NOT an official
        // exam reference). A subject with no published exam cannot host offline
        // practice either (online parity — honest, no invented anchor).
        var anchor = await ResolveAnchorAsync(req.SubjectId, questions.Select(q => q.Id).ToList(), ct)
            ?? throw new DomainException("لا يوجد نموذج تدريب منشور لهذه المادة لإنشاء حزمة التدريب", "NO_PRACTICE_ANCHOR_EXAM");

        // Student surface (the F3 serializer) → practice DTOs + answer key.
        var surface = await new OfflineQuestionContentBuilder(_presignedUrls).BuildAsync(questions, ct);
        var practiceQuestions = surface.Select(dto =>
        {
            var q = questions.Single(item => item.Id == dto.Id);
            return new OfflinePracticeQuestionDto(
                dto.Id, dto.Text, dto.TextHtml, dto.Type, dto.Difficulty, dto.Year, dto.Tags,
                dto.ParagraphTag, q.LectureId, q.Lecture?.NameAr,
                dto.Reference, dto.Explanation, dto.ExplanationHtml, dto.Matching,
                dto.Options, dto.Images, dto.OmittedImageCount,
                BuildAnswerKey(q));
        }).ToList();

        var downloadedAt = DateTime.UtcNow;
        var expiresAt = downloadedAt.AddDays(7);
        var payload = new OfflinePracticePayloadDto(
            "practice", PracticeContentVersion, req.SubjectId, anchor.Id, downloadedAt, practiceQuestions);
        var plaintext = JsonSerializer.SerializeToUtf8Bytes(payload, PackageJsonOptions);

        var envelope = await _packageLifecycle.IssueAsync(
            req.StudentId, req.InstallationId, PracticeContentVersion, req.IdempotencyKey,
            new[] { req.SubjectId }, expiresAt, plaintext, req.OfflinePackagePublicKeySpki, ct);

        // Practice metadata cache (the sync's anchor + membership authority).
        // Correct answers are NOT cached here — practice grading at sync runs
        // against the LIVE bank exactly like online practice.
        var practiceMetadata = new OfflinePracticePackageMetadata(
            Kind: "practice",
            PackageId: envelope.Manifest.PackageId,
            StudentId: req.StudentId,
            SubjectId: req.SubjectId,
            AnchorExamModelId: anchor.Id,
            QuestionIds: questions.Select(q => q.Id).ToList());
        await _cache.SetAsync($"offline:{envelope.Manifest.PackageId}", practiceMetadata, TimeSpan.FromDays(7), ct);
        await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflinePackageCreated, SecuritySeverity.Info, "Offline practice package issued", ct: ct);

        return new OfflinePracticePackageDto(
            envelope.Manifest.PackageId, req.SubjectId, subject.NameAr,
            questions.Count, envelope.Manifest.IssuedAt, envelope.Manifest.ExpiresAt,
            envelope.Manifest, envelope.CiphertextBase64Url, envelope.TagBase64Url,
            envelope.WrappedKeyBase64Url, envelope.KeyReleaseToken);
    }

    /// <summary>
    /// The offline answer key of one question — the GRADING key per type (the
    /// values the online server grades with; the Android bank grades locally
    /// with exactly these). Exactly one payload populated per type; Essay ships
    /// the model answer (never a local grade — parity with online practice).
    /// </summary>
    private static OfflineAnswerKeyDto? BuildAnswerKey(Question q)
    {
        var correct = q.Options.Where(o => o.IsCorrect).ToList();
        switch (q.Type)
        {
            case QuestionType.Mcq:
            case QuestionType.TrueFalse:
            {
                var option = correct.FirstOrDefault();
                return option is null ? null : new OfflineAnswerKeyDto(option.Id, null, null, null, null);
            }
            case QuestionType.MultipleSelect:
            case QuestionType.Clinical:
            case QuestionType.ImageBased:
            case QuestionType.Interactive:
            {
                if (correct.Count == 0) return null;
                return new OfflineAnswerKeyDto(null, correct.Select(o => o.Id.ToString()).ToList(), null, null, null);
            }
            case QuestionType.Ordering:
            {
                // Authoring sequence (SortOrder, Id tie-break) — the exact sequence
                // the server grades element-wise against. The payload OPTIONS are
                // display-shuffled by the shared builder; the key references ids,
                // so it stays the authoritative sequence regardless of display.
                var sequence = q.Options
                    .OrderBy(o => o.SortOrder)
                    .ThenBy(o => o.Id)
                    .Select(o => o.Id.ToString())
                    .ToList();
                if (sequence.Count < 2) return null;
                return new OfflineAnswerKeyDto(null, null, sequence, null, null);
            }
            case QuestionType.Matching:
            {
                if (string.IsNullOrWhiteSpace(q.MatchingJson)) return null;
                try
                {
                    var payload = CMS.Domain.ValueObjects.MatchingPayload.Deserialize(q.MatchingJson);
                    if (payload is null || payload.Pairs.Count == 0) return null;
                    return new OfflineAnswerKeyDto(
                        null, null, null,
                        payload.Pairs.Select(pair => new OfflineMatchingPairDto(pair.PromptId, pair.TargetId)).ToList(),
                        null);
                }
                catch (Exception)
                {
                    return null; // malformed payload → no key → the client reports an unsupported question
                }
            }
            case QuestionType.Essay:
            {
                var modelAnswer = q.CorrectAnswer;
                return string.IsNullOrWhiteSpace(modelAnswer)
                    ? null
                    : new OfflineAnswerKeyDto(null, null, null, null, modelAnswer);
            }
            default:
                return null;
        }
    }

    /// <summary>The anchor exam of the subject (the online categorized-practice rule, verbatim semantics).</summary>
    private async Task<Exam?> ResolveAnchorAsync(Guid subjectId, IReadOnlyCollection<Guid> coverageSet, CancellationToken ct)
    {
        var exams = await _db.Exams.AsNoTracking()
            .Include(exam => exam.ExamQuestions)
            .Where(exam => exam.SubjectId == subjectId && exam.Status == ContentStatus.Published && exam.DeletedAt == null)
            .ToListAsync(ct);
        if (exams.Count == 0) return null;
        return exams
            .OrderByDescending(exam => coverageSet.Count > 0
                ? exam.ExamQuestions.Count(item => coverageSet.Contains(item.QuestionId))
                : 0)
            .ThenByDescending(exam => exam.ExamQuestions.Count)
            .ThenBy(exam => exam.CreatedAt)
            .ThenBy(exam => exam.Id)
            .First();
    }

    // =====================================================================
    // Practice-history sync — PRACTICE records only
    // =====================================================================

    public async Task<SyncOfflinePracticeResultDto> Handle(SyncOfflinePracticeCommand req, CancellationToken ct)
    {
        EnsureOfflineIsExplicitlyEnabled();
        var package = await _db.OfflinePackageRecords.AsNoTracking()
            .FirstOrDefaultAsync(record => record.Id == req.PackageId && record.StudentId == req.StudentId, ct);
        if (package is null)
        {
            await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning, "Offline practice sync rejected: package not owned by this student", ct: ct);
            throw new ForbiddenException("الحزمة غير مملوكة لهذا الطالب", "OFFLINE_PACKAGE_NOT_OWNED");
        }
        if (package.Status != "active" || package.RevokedAt.HasValue)
        {
            await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning, $"Offline practice sync rejected: package revoked (source: {package.RevokedBy ?? "unknown"})", ct: ct);
            var revokedByAdmin = package.RevokedBy == OfflinePackageRevocation.Admin;
            throw new ForbiddenException(
                revokedByAdmin
                    ? "أُلغيت هذه الحزمة بواسطة إدارة المنصة — حُذف المحتوى والإجابات المرتبطة بها"
                    : "أُلغيت هذه الحزمة — لا تُقبل إجاباتها",
                "OFFLINE_PACKAGE_REVOKED");
        }
        if (package.ContentVersion != PracticeContentVersion)
        {
            // A v2 exam package must never be synced through the practice path —
            // the two flows are separate by contract (the legacy /offline/sync
            // handles v2 pending answers).
            throw new ForbiddenException("هذه ليست حزمة تدريب", "NOT_A_PRACTICE_PACKAGE");
        }
        if (package.ExpiresAt <= DateTime.UtcNow)
        {
            const string expiredReason = "انتهت صلاحية الحزمة؛ لم تُقبل أي إجابة";
            return new SyncOfflinePracticeResultDto(
                req.Answers.Count, 0, req.Answers.Count,
                req.Answers.Select(answer => new OfflinePracticeAnswerResultDto(answer.QuestionId, false, null, expiredReason)).ToList());
        }

        // Anchor + package membership: cache first (issued with the package),
        // honest re-resolution fallback (same deterministic rule as issuance).
        var metadata = await _cache.GetAsync<OfflinePracticePackageMetadata>($"offline:{req.PackageId}", ct);
        Guid? anchorExamModelId = metadata?.Kind == "practice" ? metadata.AnchorExamModelId : null;
        var packageQuestionIds = metadata?.QuestionIds ?? new List<Guid>();
        var manifestSubject = ManifestSubjectOf(package);
        if (anchorExamModelId is null)
        {
            var fallbackAnchor = await _db.Exams.AsNoTracking()
                .Where(exam => exam.SubjectId == manifestSubject && exam.Status == ContentStatus.Published && exam.DeletedAt == null)
                .OrderByDescending(exam => exam.CreatedAt)
                .Select(exam => (Guid?)exam.Id)
                .FirstOrDefaultAsync(ct);
            anchorExamModelId = fallbackAnchor;
        }
        if (anchorExamModelId is null)
        {
            const string noAnchorReason = "لا يوجد نموذج تدريب منشور لهذه المادة — لم تُقبل أي إجابة";
            return new SyncOfflinePracticeResultDto(
                req.Answers.Count, 0, req.Answers.Count,
                req.Answers.Select(answer => new OfflinePracticeAnswerResultDto(answer.QuestionId, false, null, noAnchorReason)).ToList());
        }

        // Latest-wins per question inside ONE batch (A→B mirrors the online
        // practice "change answer" semantics — the FINAL intent is B).
        var authoritative = new Dictionary<Guid, OfflinePracticeAnswerDto>();
        foreach (var answer in req.Answers)
            authoritative[answer.QuestionId] = answer;

        // The practice session (anchored, idempotent get-or-create — the online rule).
        var session = await _db.PracticeSessions
            .FirstOrDefaultAsync(s => s.StudentId == req.StudentId && s.ExamModelId == anchorExamModelId && s.Status == PracticeSessionStatus.InProgress, ct);
        if (session is null)
        {
            session = new PracticeSession
            {
                StudentId = req.StudentId,
                ExamModelId = anchorExamModelId.Value,
                Status = PracticeSessionStatus.InProgress
            };
            await _db.PracticeSessions.AddAsync(session, ct);
            await _unitOfWork.SaveChangesAsync(ct); // materialize the session id before answer upserts
        }

        var results = new List<OfflinePracticeAnswerResultDto>(req.Answers.Count);
        var anyPersisted = false;

        foreach (var answer in req.Answers)
        {
            // Map every submission slot to a verdict; duplicates mirror the
            // authoritative delivery's verdict for their question.
            var authoritativeAnswer = authoritative[answer.QuestionId];

            if (!ReferenceEquals(answer, authoritativeAnswer))
            {
                results.Add(VerdictFor(answer, authoritativeAnswer, results));
                continue;
            }

            // Membership: the question must be in the package (or — cache
            // evicted — published in the package's subject).
            var membershipOk = packageQuestionIds.Contains(answer.QuestionId);
            if (!membershipOk && packageQuestionIds.Count == 0)
            {
                membershipOk = await _db.Questions.AsNoTracking()
                    .AnyAsync(q => q.Id == answer.QuestionId
                        && q.SubjectId == manifestSubject
                        && q.Status == ContentStatus.Published
                        && q.DeletedAt == null
                        && (q.QuestionUsage == QuestionUsage.Practice || q.QuestionUsage == QuestionUsage.Both), ct);
            }
            if (!membershipOk)
            {
                results.Add(new OfflinePracticeAnswerResultDto(answer.QuestionId, false, null, "السؤال لا ينتمي إلى هذه الحزمة"));
                continue;
            }

            var question = await _db.Questions.AsNoTracking()
                .Include(q => q.Options)
                .FirstOrDefaultAsync(q => q.Id == answer.QuestionId, ct);
            if (question is null)
            {
                results.Add(new OfflinePracticeAnswerResultDto(answer.QuestionId, false, null, "السؤال لم يعد متاحاً"));
                continue;
            }
            if (!IsPracticeEligible(question, manifestSubject))
            {
                results.Add(new OfflinePracticeAnswerResultDto(answer.QuestionId, false, null, "لم يعد السؤال مؤهلاً للتدريب؛ لم تُقبل الإجابة"));
                continue;
            }

            var submitted = (answer.SelectedAnswer ?? string.Empty).Trim();
            if (string.IsNullOrWhiteSpace(submitted))
            {
                results.Add(new OfflinePracticeAnswerResultDto(answer.QuestionId, false, null, "الإجابة مطلوبة"));
                continue;
            }

            bool? isCorrect;
            try
            {
                isCorrect = question.Type switch
                {
                    QuestionType.Essay => null,
                    QuestionType.MultipleSelect => CMS.Application.Handlers.Practice.PracticeHandlers.GradeMultipleSelect(question, submitted),
                    QuestionType.Matching => CMS.Application.Handlers.Practice.PracticeHandlers.GradeMatching(question, submitted),
                    QuestionType.Ordering => CMS.Application.Handlers.Practice.PracticeHandlers.GradeOrdering(question, submitted),
                    _ => CMS.Application.Handlers.Practice.PracticeHandlers.GradeSingleChoice(question, submitted)
                };
            }
            catch (DomainException)
            {
                // e.g. an invalid ordering permutation — a rejected ANSWER, never a 500.
                results.Add(new OfflinePracticeAnswerResultDto(answer.QuestionId, false, null, "شكل الإجابة غير صالح لهذا السؤال"));
                continue;
            }

            // The upsert — NON-DESTRUCTIVE versus a NEWER stored answer: apply
            // the offline answer only when it is not older than what practice
            // already holds; otherwise keep the stored row (ack = superseded).
            var stored = await _db.PracticeAnswers
                .FirstOrDefaultAsync(item => item.PracticeSessionId == session.Id && item.QuestionId == answer.QuestionId, ct);
            var clampedAnsweredAt = answer.AnsweredAt <= DateTime.UtcNow ? answer.AnsweredAt : DateTime.UtcNow;
            if (stored is not null && stored.AnsweredAt > clampedAnsweredAt)
            {
                results.Add(new OfflinePracticeAnswerResultDto(answer.QuestionId, true, stored.IsCorrect, "حُفظت الإجابة الأحدث الموجودة مسبقاً (تجاوزتُ إجابتك القديمة)"));
                continue;
            }

            if (stored is null)
            {
                await _db.PracticeAnswers.AddAsync(new PracticeAnswer
                {
                    PracticeSessionId = session.Id,
                    QuestionId = answer.QuestionId,
                    SelectedAnswer = submitted,
                    IsCorrect = isCorrect,
                    AnsweredAt = clampedAnsweredAt
                }, ct);
                anyPersisted = true;
            }
            else
            {
                stored.SelectedAnswer = submitted;
                stored.IsCorrect = isCorrect;
                stored.AnsweredAt = clampedAnsweredAt;
                anyPersisted = true;
            }
            results.Add(new OfflinePracticeAnswerResultDto(answer.QuestionId, true, isCorrect, null));
        }

        if (anyPersisted || _db.PracticeSessions.Local.Any(s => s.Id == session.Id && s.Id != Guid.Empty))
        {
            session.LastAccessedAt = DateTime.UtcNow;
            await _unitOfWork.SaveChangesAsync(ct);
        }

        var accepted = results.Count(item => item.Accepted);
        return new SyncOfflinePracticeResultDto(req.Answers.Count, accepted, req.Answers.Count - accepted, results);
    }

    private static OfflinePracticeAnswerResultDto VerdictFor(OfflinePracticeAnswerDto duplicate, OfflinePracticeAnswerDto authoritative, List<OfflinePracticeAnswerResultDto> _) =>
        new OfflinePracticeAnswerResultDto(duplicate.QuestionId, false, null, "تجاهلتُ هذه النسخة المكررة من إجابة السؤال (اعتُمدت النسخة الأحدث)");

    private static bool IsPracticeEligible(Question question, Guid subjectId) =>
        question.SubjectId == subjectId
        && question.Status == ContentStatus.Published
        && question.DeletedAt is null
        && (question.QuestionUsage == QuestionUsage.Practice || question.QuestionUsage == QuestionUsage.Both);

    /// <summary>The manifest subject of a package record (practice packages are single-subject by construction).</summary>
    private static Guid ManifestSubjectOf(OfflinePackageRecord package)
    {
        try
        {
            var manifest = JsonSerializer.Deserialize<OfflinePackageManifest>(package.ManifestJson);
            return manifest?.AllowedSubjects is { Count: > 0 } subjects ? subjects[0] : Guid.Empty;
        }
        catch (JsonException)
        {
            return Guid.Empty;
        }
    }

    // The device-key binding rule — identical to the exam-package issuance gate.
    private async Task BindOfflinePackagePublicKeyAsync(Guid studentId, string? installationId, string? publicKeySpki, CancellationToken ct)
    {
        if (string.IsNullOrWhiteSpace(publicKeySpki)) return;
        if (string.IsNullOrWhiteSpace(installationId)) throw new UnauthorizedAccessException("Installation binding is required");
        byte[] encoded;
        try { encoded = Convert.FromBase64String(publicKeySpki); }
        catch (FormatException) { throw new DomainException("Offline device public key is invalid", "OFFLINE_DEVICE_KEY_INVALID"); }
        try
        {
            using var rsa = RSA.Create();
            rsa.ImportSubjectPublicKeyInfo(encoded, out var consumed);
            if (consumed != encoded.Length || rsa.KeySize < 2048)
                throw new CryptographicException("Invalid RSA device key");
        }
        catch (CryptographicException)
        {
            throw new DomainException("Offline device public key is invalid", "OFFLINE_DEVICE_KEY_INVALID");
        }

        var binding = await _db.DeviceBindings.FirstOrDefaultAsync(device =>
            device.StudentId == studentId && device.DeviceFingerprint == installationId && device.IsActive, ct)
            ?? throw new UnauthorizedAccessException("Active device binding is required for offline package key release");
        if (string.IsNullOrWhiteSpace(binding.OfflinePackagePublicKeySpki))
        {
            binding.OfflinePackagePublicKeySpki = publicKeySpki;
            await _unitOfWork.SaveChangesAsync(ct);
            return;
        }
        if (!CryptographicOperations.FixedTimeEquals(
                System.Text.Encoding.UTF8.GetBytes(binding.OfflinePackagePublicKeySpki),
                System.Text.Encoding.UTF8.GetBytes(publicKeySpki)))
            throw new ForbiddenException("Offline device key does not match the active installation binding");
    }
}

/// <summary>The typed practice-package cache entry (the sync's anchor + membership authority).</summary>
internal sealed record OfflinePracticePackageMetadata(
    string Kind,
    Guid PackageId,
    Guid StudentId,
    Guid SubjectId,
    Guid AnchorExamModelId,
    List<Guid> QuestionIds);
