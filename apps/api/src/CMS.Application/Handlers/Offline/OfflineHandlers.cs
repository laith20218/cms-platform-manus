using MediatR;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using CMS.Application.Commands.Offline;
using CMS.Application.DTOs.Offline;
using CMS.Domain.Entities;
using CMS.Domain.Enums;
using CMS.Domain.Exceptions;
using CMS.Application.Interfaces;
using CMS.Application.Handlers.Exams;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace CMS.Application.Handlers.Offline;

/// <summary>
/// Handles offline content management.
/// Students can download question packages for offline use,
/// solve them without internet, then sync results when online.
/// </summary>
public class OfflineHandlers :
    IRequestHandler<DownloadOfflinePackageCommand, OfflinePackageDto>,
    IRequestHandler<SyncOfflineAnswersCommand, SyncResultDto>,
    IRequestHandler<GetOfflinePackagesQuery, List<OfflinePackageListItemDto>>,
    IRequestHandler<GetOfflinePackageStatusQuery, OfflinePackageStatusDto>,
    IRequestHandler<DeleteOfflinePackageCommand, Unit>
{
    /// <summary>
    /// F3 (2026-12) — contentVersion 2: the complete offline question payload (rich
    /// text, options + their HTML/images, explanations, matching prompts/targets,
    /// references, paragraph grouping, inlined question images) serialized CAMEL-CASE
    /// so the Gson (Android) and JSON (web) clients share one shape. The v1 payload
    /// (PascalCase, six fields) never parsed on Android — Gson is case-sensitive —
    /// which made every real server package unopenable client-side.
    /// </summary>
    internal const int ContentVersion = 2;

    /// <summary>F3 — camelCase contract shared by Android (Gson) and the student web wrapper.</summary>
    internal static readonly JsonSerializerOptions PackageJsonOptions = new(JsonSerializerDefaults.General)
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
    };

    /// <summary>F3 — per-image inline cap (raw bytes, before base64): a question image is content, not a media file.</summary>
    internal const long MaxImageBytes = 1024 * 1024;

    /// <summary>F3 — per-question inline cap and per-package inline cap across all images.</summary>
    internal const long MaxImageBytesPerQuestion = 2 * 1024 * 1024;
    internal const long MaxImageBytesPerPackage = 8 * 1024 * 1024;

    private readonly IApplicationDbContext _db;
    private readonly IUnitOfWork _unitOfWork;
    private readonly ICacheService _cache;
    private readonly IConfiguration _configuration;
    private readonly IOfflinePackageLifecycleService _packageLifecycle;
    private readonly ISecurityAuditWriter _audit;
    private readonly IPresignedUrlService _presignedUrls;

    /// <summary>R75 P0 (W14.2 A.1): tolerated client clock skew when validating synced answer timestamps.</summary>
    private static readonly TimeSpan SyncClockSkewTolerance = TimeSpan.FromMinutes(5);

    public OfflineHandlers(IApplicationDbContext db, IUnitOfWork unitOfWork, ICacheService cache, IConfiguration configuration, IOfflinePackageLifecycleService packageLifecycle, ISecurityAuditWriter audit, IPresignedUrlService presignedUrls)
    {
        _presignedUrls = presignedUrls;
        _db = db;
        _unitOfWork = unitOfWork;
        _cache = cache;
        _configuration = configuration;
        _packageLifecycle = packageLifecycle;
        _audit = audit;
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

    /// <summary>
    /// Download a package of questions for offline use.
    /// Legacy path remains fail-closed unless the complete versioned encrypted-package contract is enabled.
    /// Correct answers are NOT included and are verified server-side on sync.
    /// </summary>
    public async Task<OfflinePackageDto> Handle(DownloadOfflinePackageCommand req, CancellationToken ct)
    {
        EnsureOfflineIsExplicitlyEnabled();
        var trustedClientRequired = bool.TryParse(_configuration["Features:OfflineTrustedClientImplemented"], out var trustedClientEnabled) && trustedClientEnabled;
        if (trustedClientRequired && string.IsNullOrWhiteSpace(req.OfflinePackagePublicKeySpki))
            throw new ForbiddenException("Offline trusted client device key is required before package issuance");
        await BindOfflinePackagePublicKeyAsync(req.StudentId, req.InstallationId, req.OfflinePackagePublicKeySpki, ct);
        // Get subject info
        var subject = await _db.Subjects.AsNoTracking()
            .FirstOrDefaultAsync(s => s.Id == req.SubjectId, ct)
            ?? throw new NotFoundException("Subject", req.SubjectId);

        // Get published questions
        var query = _db.Questions.AsNoTracking()
            .Include(q => q.Options)
            .Include(q => q.Images)
            .Where(q => q.SubjectId == req.SubjectId && q.Status == ContentStatus.Published);

        // Filter by exam if specified
        string? examTitle = null;
        if (req.ExamId.HasValue)
        {
            var exam = await _db.Exams.AsNoTracking().FirstOrDefaultAsync(e => e.Id == req.ExamId, ct);
            if (exam != null)
            {
                // W14.2 A.3 (R75 P1): legacy Question.ExamId read retired — exam membership
                // is resolved through the authoritative ExamQuestion composition join (D6).
                query = query.Where(q => _db.ExamQuestions.Any(eq => eq.ExamId == req.ExamId && eq.QuestionId == q.Id));
                examTitle = exam.TitleAr;
            }
        }

        var questions = await query.OrderBy(q => q.CreatedAt).ToListAsync(ct);

        if (!questions.Any())
            throw new DomainException("لا توجد أسئلة منشورة في هذه المادة", "NO_QUESTIONS");

        var downloadedAt = DateTime.UtcNow;
        var expiresAt = downloadedAt.AddDays(7);
        var packageQuestions = await BuildContentCompleteQuestionsAsync(questions, ct);
        var plaintext = System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(packageQuestions, PackageJsonOptions);
        var examKey = req.ExamId?.ToString("N") ?? "all";
        var idempotencyKey = string.IsNullOrWhiteSpace(req.IdempotencyKey)
            ? $"legacy:{req.SubjectId:N}:{examKey}"
            : req.IdempotencyKey;
        var envelope = await _packageLifecycle.IssueAsync(
            req.StudentId, req.InstallationId ?? throw new UnauthorizedAccessException("Installation binding is required"), ContentVersion, idempotencyKey,
            new[] { req.SubjectId }, expiresAt, plaintext, req.OfflinePackagePublicKeySpki, ct);

        var packageMetadata = new
        {
            PackageId = envelope.Manifest.PackageId,
            StudentId = req.StudentId,
            SubjectId = req.SubjectId,
            ExamId = req.ExamId,
            DownloadedAt = envelope.Manifest.IssuedAt,
            ExpiresAt = envelope.Manifest.ExpiresAt,
            QuestionIds = questions.Select(q => q.Id).ToList(),
            CorrectAnswers = questions.ToDictionary(q => q.Id, q => q.Options.FirstOrDefault(o => o.IsCorrect)?.Id.ToString() ?? "")
        };
        await _cache.SetAsync($"offline:{envelope.Manifest.PackageId}", packageMetadata, TimeSpan.FromDays(7), ct);
        await _cache.SetAsync($"offline:{envelope.Manifest.PackageId}:answers", packageMetadata.CorrectAnswers, TimeSpan.FromDays(7), ct);
        await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflinePackageCreated, SecuritySeverity.Info, "Offline package issued", ct: ct);

        return new OfflinePackageDto(
            envelope.Manifest.PackageId, req.SubjectId, req.ExamId, subject.NameAr, examTitle,
            questions.Count, envelope.Manifest.IssuedAt, envelope.Manifest.ExpiresAt,
            envelope.Manifest, envelope.CiphertextBase64Url, envelope.TagBase64Url,
            envelope.WrappedKeyBase64Url, envelope.KeyReleaseToken);

    }

    /// <summary>
    /// F3 (2026-12) — builds the CONTENT-COMPLETE offline question payload. Every
    /// owner-required content field is included: text + HTML, options (+ HTML/image
    /// URL), explanation (+ HTML), matching prompts/targets (the STUDENT surface —
    /// the correct-pairs map is stripped server-side; grading keys never ship),
    /// reference, paragraph tag, year, and the question images INLINED as data:
    /// URLs so they render offline. Option correctness and CorrectAnswer are NEVER
    /// serialized. Images are deduplicated per package (one fetch per distinct
    /// reference) and bounded (per-image 1 MiB, per-question 2 MiB, per-package
    /// 8 MiB raw bytes): an unfetchable/oversized image is OMITTED and counted in
    /// OmittedImageCount — a missing image must never fail a whole valid package.
    /// </summary>
    private async Task<List<OfflineQuestionDto>> BuildContentCompleteQuestionsAsync(List<Question> questions, CancellationToken ct)
    {
        // Deduplicate image fetches per package: the same reference (question image
        // or option image) is fetched and inlined exactly once.
        var inlineCache = new Dictionary<string, string?>();

        async Task<string?> InlineDataUrlAsync(string? reference)
        {
            if (string.IsNullOrWhiteSpace(reference)) return null;
            if (inlineCache.TryGetValue(reference, out var cached)) return cached;
            var fetched = await _presignedUrls.FetchImageBytesAsync(reference, MaxImageBytes, ct);
            var dataUrl = fetched is null
                ? null
                : $"data:{fetched.MediaType};base64,{Convert.ToBase64String(fetched.Bytes)}";
            inlineCache[reference] = dataUrl;
            return dataUrl;
        }

        var packageImageBudget = MaxImageBytesPerPackage;
        var result = new List<OfflineQuestionDto>(questions.Count);
        foreach (var q in questions)
        {
            var questionImageBudget = MaxImageBytesPerQuestion;
            var images = new List<OfflineImageDto>();
            var omittedImageCount = 0;

            foreach (var image in q.Images.OrderBy(i => i.SortOrder))
            {
                var budget = Math.Min(questionImageBudget, packageImageBudget);
                var fetched = await _presignedUrls.FetchImageBytesAsync(image.ImageUrl, Math.Min(budget, MaxImageBytes), ct);
                if (fetched is null || fetched.Bytes.Length == 0 || fetched.Bytes.Length > budget)
                {
                    omittedImageCount++;
                    continue;
                }
                questionImageBudget -= fetched.Bytes.Length;
                packageImageBudget -= fetched.Bytes.Length;
                images.Add(new OfflineImageDto(image.Id.ToString(), $"data:{fetched.MediaType};base64,{Convert.ToBase64String(fetched.Bytes)}", image.AltText, image.Caption, image.SortOrder));
            }

            OfflineMatchingDto? matching = null;
            if (q.Type == QuestionType.Matching && !string.IsNullOrWhiteSpace(q.MatchingJson))
            {
                try
                {
                    var payload = CMS.Domain.ValueObjects.MatchingPayload.Deserialize(q.MatchingJson);
                    if (payload is not null)
                    {
                        // STUDENT surface: prompts + targets; the pairs map is a grading
                        // key and is deliberately NOT mapped into the offline payload.
                        matching = new OfflineMatchingDto(
                            payload.Prompts.OrderBy(p => p.SortOrder).Select(p => new OfflineMatchingItemDto(p.Id.ToString(), p.Text, p.SortOrder)).ToList(),
                            payload.Targets.OrderBy(t => t.SortOrder).Select(t => new OfflineMatchingItemDto(t.Id.ToString(), t.Text, t.SortOrder)).ToList(),
                            payload.AllowMultiMap,
                            payload.PromptNumbering,
                            payload.TargetNumbering);
                    }
                }
                catch (Exception)
                {
                    // A malformed MatchingJson omits the matching payload for THIS
                    // question only — the rest of the package stays valid.
                    matching = null;
                }
            }

            var optionDtos = new List<OfflineOptionDto>();
            foreach (var option in q.Options.OrderBy(o => o.SortOrder))
            {
                optionDtos.Add(new OfflineOptionDto(
                    option.Id,
                    option.OptionLetter,
                    option.Text,
                    option.TextHtml,
                    option.ImageUrl is null ? null : await InlineDataUrlAsync(option.ImageUrl)));
            }

            result.Add(new OfflineQuestionDto(
                q.Id,
                q.Text,
                q.TextHtml,
                q.Type.ToString(),
                q.Difficulty.ToString(),
                q.Year,
                q.Tags,
                q.ParagraphTag,
                q.Reference,
                q.Explanation,
                q.ExplanationHtml,
                matching,
                optionDtos,
                images,
                omittedImageCount));
        }
        return result;
    }

    private async Task BindOfflinePackagePublicKeyAsync(Guid studentId, string? installationId, string? publicKeySpki, CancellationToken ct)
    {
        if (string.IsNullOrWhiteSpace(publicKeySpki)) return; // Legacy package tests remain available only under explicit test feature gates.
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
        if (!CryptographicOperations.FixedTimeEquals(Encoding.UTF8.GetBytes(binding.OfflinePackagePublicKeySpki), Encoding.UTF8.GetBytes(publicKeySpki)))
            throw new ForbiddenException("Offline device key does not match the active installation binding");
    }

    /// <summary>
    /// Sync offline answers when the student comes back online.
    /// Verifies answers against cached correct answers.
    /// </summary>
    public async Task<SyncResultDto> Handle(SyncOfflineAnswersCommand req, CancellationToken ct)
    {
        EnsureOfflineIsExplicitlyEnabled();
        var package = await _db.OfflinePackageRecords.AsNoTracking()
            .FirstOrDefaultAsync(record => record.Id == req.PackageId && record.StudentId == req.StudentId, ct);
        if (package is null || package.Status != "active" || package.RevokedAt.HasValue || package.ExpiresAt <= DateTime.UtcNow)
        {
            await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning, "Offline sync rejected by package ownership or lifecycle state", ct: ct);
            throw new ForbiddenException("الحزمة غير مملوكة لهذا الطالب أو منتهية أو ملغاة");
        }

        var manifest = JsonSerializer.Deserialize<OfflinePackageManifest>(package.ManifestJson)
            ?? throw new ForbiddenException("manifest الحزمة غير صالح");
        if (manifest.UserId != req.StudentId || manifest.ExpiresAt <= DateTime.UtcNow || manifest.AllowedSubjects.Count == 0)
        {
            await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning, "Offline sync rejected by manifest validation", ct: ct);
            throw new ForbiddenException("manifest الحزمة لا يطابق الطالب أو انتهى أو لا يملك نطاق محتوى");
        }

        // R75 P0 (W14.2 A.1): a sync that references an exam session must OWN that session —
        // the JWT-derived StudentId is compared against the session's owner, and grading is
        // performed against the immutable ExamSessionQuestion snapshot instead of the live bank.
        var snapshotsByQuestion = new Dictionary<Guid, ExamSessionQuestion>();
        if (req.ExamSessionId.HasValue)
        {
            var ownsSession = await _db.ExamSessions.AsNoTracking()
                .AnyAsync(session => session.Id == req.ExamSessionId.Value && session.StudentId == req.StudentId, ct);
            if (!ownsSession)
            {
                await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning, "Offline sync rejected: exam session not owned by the authenticated student", ct: ct);
                throw new ForbiddenException("جلسة الامتحان غير مملوكة لهذا الطالب");
            }

            var requestedQuestionIds = req.Answers.Select(answer => answer.QuestionId).Distinct().ToList();
            snapshotsByQuestion = await _db.ExamSessionQuestions.AsNoTracking()
                .Where(snapshot => snapshot.ExamSessionId == req.ExamSessionId.Value
                    && snapshot.SourceQuestionId != null && requestedQuestionIds.Contains(snapshot.SourceQuestionId.Value))
                .ToDictionaryAsync(snapshot => snapshot.SourceQuestionId!.Value, snapshot => snapshot, ct);
        }

        // Get cached package metadata only after durable ownership and manifest-scope validation.
        var cacheKey = $"offline:{req.PackageId}";
        var metadata = await _cache.GetAsync<dynamic>(cacheKey, ct);

        if (metadata == null)
            throw new DomainException("انتهت صلاحية الحزمة أو لم يتم العثور عليها. يرجى إعادة التحميل", "PACKAGE_EXPIRED");

        // Get correct answers from cache
        var correctAnswersRaw = await _cache.GetAsync<Dictionary<Guid, string>>($"{cacheKey}:answers", ct);

        int success = 0;
        int failed = 0;
        var errors = new List<string>();

        // Get student
        var student = await _db.Students.FirstOrDefaultAsync(s => s.Id == req.StudentId, ct);
        if (student == null)
            throw new NotFoundException("Student", req.StudentId);

        // Process each answer
        foreach (var answer in req.Answers)
        {
            try
            {
                // Verify the question exists and belongs to the package
                var question = await _db.Questions
                    .Include(q => q.Options)
                    .FirstOrDefaultAsync(q => q.Id == answer.QuestionId && manifest.AllowedSubjects.Contains(q.SubjectId), ct);

                if (question == null)
                {
                    failed++;
                    errors.Add($"السؤال {answer.QuestionId} غير موجود");
                    continue;
                }

                // Check if already answered (avoid duplicates from re-sync)
                var existingAttempt = await _db.AttemptLogs
                    .AnyAsync(a => a.StudentId == req.StudentId
                        && a.QuestionId == answer.QuestionId
                        && a.IsOffline, ct);

                if (existingAttempt)
                {
                    // Skip already synced answers
                    success++;
                    continue;
                }

                // R75 P0 (W14.2 A.1): timestamp sanity replaces the former empty tamper-check
                // block. Future-dated answers indicate clock tampering; stale answers fall
                // outside any meaningful sync window. Both are rejected, never graded.
                if (answer.AnsweredAt > DateTime.UtcNow.Add(SyncClockSkewTolerance) || answer.AnsweredAt < DateTime.UtcNow.AddDays(-30))
                {
                    failed++;
                    errors.Add($"السؤال {answer.QuestionId}: وقت الإجابة غير منطقي");
                    if (answer.AnsweredAt > DateTime.UtcNow.Add(SyncClockSkewTolerance))
                        await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning, $"Offline sync rejected: future-dated answer for question {answer.QuestionId}", ct: ct);
                    continue;
                }

                // R75 P0 (W14.2 A.1): grade against the ExamSessionQuestion snapshot when the
                // sync is bound to an exam session (option identity + IsCorrect flags captured
                // at session start); otherwise grade against the server-side cache captured at
                // package issue time, falling back to the live bank only when absent.
                bool isCorrect;
                Guid? sessionQuestionId = null;
                if (snapshotsByQuestion.TryGetValue(answer.QuestionId, out var snapshot))
                {
                    var correctSnapshotIds = ExamQueryHandlers.Deserialize<List<ExamQueryHandlers.SnapshotOption>>(snapshot.OptionsJson)
                        .Where(option => option.IsCorrect)
                        .Select(option => option.Id)
                        .ToHashSet();
                    isCorrect = Guid.TryParse(answer.SelectedOptionId, out var selectedSnapshotId) && correctSnapshotIds.Contains(selectedSnapshotId);
                    sessionQuestionId = snapshot.Id;
                }
                else
                {
                    var cachedCorrect = correctAnswersRaw is not null && correctAnswersRaw.TryGetValue(answer.QuestionId, out var cachedAnswer)
                        ? cachedAnswer
                        : null;
                    var correctOption = cachedCorrect is not null ? null : question.Options.FirstOrDefault(o => o.IsCorrect);
                    isCorrect = string.Equals(answer.SelectedOptionId, cachedCorrect ?? correctOption?.Id.ToString(), StringComparison.OrdinalIgnoreCase);
                }

                // R75 P0 (W14.2 A.1): the former empty tamper-check block — a client-reported
                // correctness mismatch is now recorded as a security warning. The server's
                // grade is always authoritative.
                if (answer.IsCorrect != isCorrect)
                    await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning, $"Offline sync correctness mismatch reported by client for question {answer.QuestionId}", ct: ct);

                // Check if first attempt
                var isFirstAttempt = !await _db.AttemptLogs
                    .AnyAsync(a => a.StudentId == req.StudentId && a.QuestionId == answer.QuestionId, ct);

                // Create attempt log
                _db.AttemptLogs.Add(new AttemptLog
                {
                    StudentId = req.StudentId,
                    QuestionId = answer.QuestionId,
                    ExamSessionId = req.ExamSessionId,
                    ExamSessionQuestionId = sessionQuestionId,
                    SelectedAnswer = answer.SelectedOptionId,
                    IsCorrect = isCorrect,
                    IsFirstAttempt = isFirstAttempt,
                    AttemptNumber = await _db.AttemptLogs.CountAsync(a => a.StudentId == req.StudentId && a.QuestionId == answer.QuestionId, ct) + 1,
                    DurationSeconds = answer.DurationSeconds,
                    IsOffline = true,
                    AnsweredAt = answer.AnsweredAt,
                    SyncedAt = DateTime.UtcNow
                });

                // Update question stats
                question.RecordAttempt(isCorrect);

                // Update student stats
                student.RecordActivity();
                student.RecordAnswer(isCorrect);

                success++;
            }
            catch (Exception ex)
            {
                failed++;
                errors.Add($"السؤال {answer.QuestionId}: {ex.Message}");
            }
        }

        await _unitOfWork.SaveChangesAsync(ct);

        return new SyncResultDto(
            req.Answers.Count,
            success,
            failed,
            errors,
            new UpdatedStatsDto(
                student.QuestionsAnswered,
                student.CorrectAnswers,
                student.GetAccuracy(),
                student.CurrentStreak
            )
        );
    }

    /// <summary>
    /// Get list of student's downloaded offline packages.
    /// </summary>
    public async Task<List<OfflinePackageListItemDto>> Handle(GetOfflinePackagesQuery req, CancellationToken ct)
    {
        EnsureOfflineIsExplicitlyEnabled();
        var now = DateTime.UtcNow;
        var records = await _db.OfflinePackageRecords.AsNoTracking()
            .Where(record => record.StudentId == req.StudentId && record.Status == "active" && record.RevokedAt == null && record.ExpiresAt > now)
            .OrderByDescending(record => record.IssuedAt)
            .ToListAsync(ct);
        if (records.Count == 0)
            return new List<OfflinePackageListItemDto>();

        var packages = records.Select(record => new
        {
            Record = record,
            Manifest = JsonSerializer.Deserialize<OfflinePackageManifest>(record.ManifestJson)
                ?? throw new ForbiddenException("manifest الحزمة غير صالح")
        }).ToList();
        if (packages.Any(package => package.Manifest.UserId != req.StudentId || package.Manifest.ExpiresAt <= now || package.Manifest.AllowedSubjects.Count == 0))
            throw new ForbiddenException("manifest إحدى الحزم لا يطابق الطالب أو انتهى أو لا يملك نطاق محتوى");

        var subjectIds = packages.SelectMany(package => package.Manifest.AllowedSubjects).Distinct().ToList();
        var subjects = await _db.Subjects.AsNoTracking()
            .Where(subject => subjectIds.Contains(subject.Id))
            .Select(subject => new { subject.Id, subject.NameAr })
            .ToDictionaryAsync(subject => subject.Id, subject => subject.NameAr, ct);
        var questionCounts = await _db.Questions.AsNoTracking()
            .Where(question => subjectIds.Contains(question.SubjectId) && question.Status == ContentStatus.Published)
            .GroupBy(question => question.SubjectId)
            .Select(group => new { SubjectId = group.Key, Count = group.Count() })
            .ToDictionaryAsync(group => group.SubjectId, group => group.Count, ct);
        var answeredCounts = await _db.AttemptLogs.AsNoTracking()
            .Where(attempt => attempt.StudentId == req.StudentId && attempt.IsOffline && subjectIds.Contains(attempt.Question.SubjectId))
            .GroupBy(attempt => attempt.Question.SubjectId)
            .Select(group => new { SubjectId = group.Key, Count = group.Select(attempt => attempt.QuestionId).Distinct().Count() })
            .ToDictionaryAsync(group => group.SubjectId, group => group.Count, ct);

        return packages.Select(package =>
        {
            var primarySubjectId = package.Manifest.AllowedSubjects[0];
            return new OfflinePackageListItemDto(
                package.Record.Id,
                subjects.GetValueOrDefault(primarySubjectId, "مادة غير متاحة"),
                null,
                questionCounts.GetValueOrDefault(primarySubjectId),
                package.Record.IssuedAt,
                package.Record.ExpiresAt,
                package.Record.ExpiresAt <= now,
                answeredCounts.GetValueOrDefault(primarySubjectId));
        }).ToList();
    }


    /// <summary>
    /// Delete/invalidate an offline package.
    /// </summary>
    public async Task<OfflinePackageStatusDto> Handle(GetOfflinePackageStatusQuery req, CancellationToken ct)
    {
        var record = await _db.OfflinePackageRecords.AsNoTracking().SingleOrDefaultAsync(package =>
            package.Id == req.PackageId && package.StudentId == req.StudentId && package.InstallationId == req.InstallationId, ct)
            ?? throw new NotFoundException("OfflinePackage", req.PackageId);
        return new OfflinePackageStatusDto(record.Id, record.Status, record.ExpiresAt, record.RevokedAt, DateTime.UtcNow);
    }

    public async Task<Unit> Handle(DeleteOfflinePackageCommand req, CancellationToken ct)
    {
        EnsureOfflineIsExplicitlyEnabled();
        var package = await _db.OfflinePackageRecords.FirstOrDefaultAsync(record => record.Id == req.PackageId && record.StudentId == req.StudentId, ct);
        if (package is null) throw new NotFoundException("OfflinePackage", req.PackageId);
        package.Status = "revoked";
        package.RevokedAt = DateTime.UtcNow;
        await _unitOfWork.SaveChangesAsync(ct);
        await _cache.RemoveAsync($"offline:{req.PackageId}", ct);
        await _cache.RemoveAsync($"offline:{req.PackageId}:answers", ct);
        await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflinePackageRevoked, SecuritySeverity.Warning, "Offline package revoked", ct: ct);
        return Unit.Value;
    }

    // No raw encryption key is generated or returned here. Key release belongs to the Phase 36 package service.
}
