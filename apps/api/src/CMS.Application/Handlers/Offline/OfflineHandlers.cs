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
            // F8 (recon fix, 2026-12): exam references are validated strictly — an
            // unknown, unpublished/deleted, or subject-mismatched exam is REJECTED.
            // The previous code silently skipped the exam filter when the exam row
            // was missing, quietly widening the download to the WHOLE subject.
            var exam = await _db.Exams.AsNoTracking()
                .FirstOrDefaultAsync(e => e.Id == req.ExamId && e.Status == ContentStatus.Published && e.DeletedAt == null, ct)
                ?? throw new NotFoundException("Exam", req.ExamId.Value);
            if (exam.SubjectId != req.SubjectId)
                throw new DomainException("الاختبار المحدد لا ينتمي إلى هذه المادة", "EXAM_SUBJECT_MISMATCH");
            // W14.2 A.3 (R75 P1): legacy Question.ExamId read retired — exam membership
            // is resolved through the authoritative ExamQuestion composition join (D6).
            query = query.Where(q => _db.ExamQuestions.Any(eq => eq.ExamId == req.ExamId && eq.QuestionId == q.Id));
            examTitle = exam.TitleAr;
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
    /// reference — the fetch cache serves question AND option images) and bounded
    /// (per-image 1 MiB, per-question 2 MiB, per-package 8 MiB raw bytes, debited
    /// by EVERY embed — question images AND option images): an unfetchable or
    /// oversized image of either kind is OMITTED and counted in OmittedImageCount
    /// (the count covers option images too — an omission is never silent), and the
    /// package never fails because of a missing image. The CLIENT surfaces the
    /// per-question count and the package-level aggregate (the sum) honestly, so
    /// a package with omissions is never presented as content-complete.
    /// </summary>
    private async Task<List<OfflineQuestionDto>> BuildContentCompleteQuestionsAsync(List<Question> questions, CancellationToken ct)
    {
        // Deduplicate image fetches per package: the same reference (question image
        // or option image) is fetched once; every EMBED still debits the budgets.
        var inlineCache = new Dictionary<string, string?>();

        var packageImageBudget = MaxImageBytesPerPackage;

        async Task<string?> InlineDataUrlAsync(string? reference, long budget)
        {
            if (string.IsNullOrWhiteSpace(reference)) return null;
            if (inlineCache.TryGetValue(reference, out var cached)) return cached;
            var fetchCap = Math.Min(budget, MaxImageBytes);
            var fetched = await _presignedUrls.FetchImageBytesAsync(reference, fetchCap, ct);
            var dataUrl = fetched is null
                ? null
                : $"data:{fetched.MediaType};base64,{Convert.ToBase64String(fetched.Bytes)}";
            // Only FULL-cap fetch results are cacheable: a null produced by a
            // budget-shrunk cap is a budget artifact, not a property of the
            // reference — a later embed with a fresh budget must re-fetch.
            if (fetchCap == MaxImageBytes)
            {
                inlineCache[reference] = dataUrl;
            }
            return dataUrl;
        }

        var result = new List<OfflineQuestionDto>(questions.Count);
        foreach (var q in questions)
        {
            var questionImageBudget = MaxImageBytesPerQuestion;
            var images = new List<OfflineImageDto>();
            var omittedImageCount = 0;

            foreach (var image in q.Images.OrderBy(i => i.SortOrder))
            {
                var budget = Math.Min(questionImageBudget, packageImageBudget);
                var dataUrl = await InlineDataUrlAsync(image.ImageUrl, budget);
                // A cached fetch is bounded by MaxImageBytes at fetch time; the
                // EMBED must still fit the remaining per-question/package budget.
                if (!TryEmbedInlineImage(dataUrl, budget, images, image, ref questionImageBudget, ref packageImageBudget))
                {
                    omittedImageCount++;
                }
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
            // Decision A (2026-12, review finding C2) — an Ordering question's payload
            // options are serialized in the DETERMINISTIC DISPLAY SHUFFLE (seeded by
            // the question id), and the payload letters are re-derived from the DISPLAY
            // index: the bank order and the bank letters ARE the answer key, and the
            // decrypted payload is readable inside the exam WebView — shipping them
            // verbatim would leak the correct sequence exactly like shipping
            // IsCorrect would for MCQ (the Matching pairs map is stripped for the same
            // reason). The shuffle is a pure function of the question id, so the same
            // question always presents the same order, and knowing it reveals nothing
            // about the authoring order. Every other type keeps the bank order/letters.
            var isOrdering = q.Type == QuestionType.Ordering;
            var orderedOptions = isOrdering
                ? CMS.Application.Common.OrderingSemantics.ShuffledForDisplay(q.Id.ToString(), q.Options, option => option.Id)
                : q.Options.OrderBy(o => o.SortOrder).ToList();
            var displayIndex = 0;
            foreach (var option in orderedOptions)
            {
                var optionLetter = isOrdering
                    ? CMS.Application.Common.OrderingSemantics.DisplayLetter(displayIndex++)
                    : option.OptionLetter;
                // F3 — option images ride the SAME bounded inline pipeline as question
                // images: budgeted per question/package (every embed debits), fetched
                // once per reference, and an unfetchable/oversized/blank option image
                // is COUNTED in OmittedImageCount — never a silent null (a null value
                // means "no image intended" and stays uncounted, as before).
                string? optionImageUrl = null;
                if (option.ImageUrl is not null && string.IsNullOrWhiteSpace(option.ImageUrl))
                {
                    omittedImageCount++; // a whitespace-only reference is broken content, counted
                }
                else if (!string.IsNullOrWhiteSpace(option.ImageUrl))
                {
                    var budget = Math.Min(questionImageBudget, packageImageBudget);
                    var dataUrl = await InlineDataUrlAsync(option.ImageUrl, budget);
                    if (dataUrl is null || !TryMeasureInlineBytes(dataUrl, out var rawBytes) || rawBytes <= 0 || rawBytes > budget)
                    {
                        omittedImageCount++;
                    }
                    else
                    {
                        questionImageBudget -= rawBytes;
                        packageImageBudget -= rawBytes;
                        optionImageUrl = dataUrl;
                    }
                }
                optionDtos.Add(new OfflineOptionDto(
                    option.Id,
                    optionLetter,
                    option.Text,
                    option.TextHtml,
                    optionImageUrl));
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

    /// <summary>F3 — embeds one inline question image into the payload when it fits the remaining budgets; false → omit + count.</summary>
    private static bool TryEmbedInlineImage(
        string? dataUrl,
        long budget,
        List<OfflineImageDto> images,
        QuestionImage image,
        ref long questionImageBudget,
        ref long packageImageBudget)
    {
        if (dataUrl is null || !TryMeasureInlineBytes(dataUrl, out var rawBytes) || rawBytes <= 0 || rawBytes > budget)
            return false;
        questionImageBudget -= rawBytes;
        packageImageBudget -= rawBytes;
        images.Add(new OfflineImageDto(image.Id.ToString(), dataUrl, image.AltText, image.Caption, image.SortOrder));
        return true;
    }

    /// <summary>F3 — measures the raw byte count of a data: URL (the pre-base64 payload length).</summary>
    private static bool TryMeasureInlineBytes(string dataUrl, out long rawBytes)
    {
        rawBytes = 0;
        if (string.IsNullOrWhiteSpace(dataUrl)) return false;
        var comma = dataUrl.IndexOf(',', StringComparison.Ordinal);
        if (comma < 0 || !dataUrl.StartsWith("data:", StringComparison.Ordinal)) return false;
        var base64 = dataUrl[(comma + 1)..];
        // Base64 decodes to ~3 bytes per 4 characters (padding-tolerant).
        rawBytes = base64.Length / 4 * 3 - (base64.EndsWith("==", StringComparison.Ordinal) ? 2 : base64.EndsWith("=", StringComparison.Ordinal) ? 1 : 0);
        return rawBytes >= 0;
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
    /// F4 (2026-12) — per-answer contract: every answer is acknowledged
    /// individually ([SyncResultDto.AnswerResults], submission order preserved);
    /// HTTP 2xx no longer means "everything synced" — only Accepted = true answers
    /// are persisted and acknowledged, every rejection carries a localized reason.
    /// Grading is server-authoritative and per-type: single-option Guid equality
    /// (Mcq/TrueFalse), exact SET equality (MultipleSelect/Ordering/…), Matching
    /// bijection via [CMS.Domain.ValueObjects.MatchingPayload.Grade], Essay
    /// recorded-but-ungraded (the D13 practice precedent — it counts toward
    /// QuestionsAnswered, never toward CorrectAnswers, and never a fake
    /// correctness). AttemptKey deliveries are idempotent (a repeated key is the
    /// SAME attempt — no duplicate AttemptLog; a NEW key is a NEW attempt — an
    /// intentional retake is never deduplicated; inside ONE request the LAST
    /// delivery of a key wins — A→B is graded once, with B).
    /// </summary>
    public async Task<SyncResultDto> Handle(SyncOfflineAnswersCommand req, CancellationToken ct)
    {
        EnsureOfflineIsExplicitlyEnabled();
        var package = await _db.OfflinePackageRecords.AsNoTracking()
            .FirstOrDefaultAsync(record => record.Id == req.PackageId && record.StudentId == req.StudentId, ct);
        if (package is null)
        {
            await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning, "Offline sync rejected: package not owned by this student", ct: ct);
            // Offline follow-up (Owner decision): the two aggregate 403 causes are now
            // MACHINE-DISTINGUISHABLE — a revoked package never hides behind an
            // ownership message, and the revocation SOURCE travels in the message.
            throw new ForbiddenException("الحزمة غير مملوكة لهذا الطالب", "OFFLINE_PACKAGE_NOT_OWNED");
        }
        if (package.Status != "active" || package.RevokedAt.HasValue)
        {
            var revokedByAdmin = package.RevokedBy == OfflinePackageRevocation.Admin;
            await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning,
                $"Offline sync rejected: package revoked (source: {package.RevokedBy ?? "unknown"})", ct: ct);
            throw new ForbiddenException(
                revokedByAdmin
                    ? "أُلغيت هذه الحزمة بواسطة إدارة المنصة — حُذف المحتوى والإجابات المرتبطة بها"
                    : "أُلغيت هذه الحزمة — لا تُقبل إجاباتها",
                "OFFLINE_PACKAGE_REVOKED");
        }

        var manifest = JsonSerializer.Deserialize<OfflinePackageManifest>(package.ManifestJson)
            ?? throw new ForbiddenException("manifest الحزمة غير صالح");
        if (manifest.UserId != req.StudentId || manifest.AllowedSubjects is null || manifest.AllowedSubjects.Count == 0)
        {
            await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning, "Offline sync rejected by manifest validation", ct: ct);
            throw new ForbiddenException("manifest الحزمة لا يطابق الطالب أو لا يملك نطاق محتوى");
        }

        // F4 — an OWNED, still-active, never-revoked package whose offline window
        // has LAPSED answers every submitted answer with an explicit per-answer
        // rejection instead of an opaque aggregate 403: the client keeps every
        // answer pending with the honest reason. (A revoked / not-active /
        // foreign package stays the 403 security posture above.)
        if (package.ExpiresAt <= DateTime.UtcNow || manifest.ExpiresAt <= DateTime.UtcNow)
        {
            await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning, "Offline sync rejected: package or manifest window expired", ct: ct);
            const string expiredReason = "انتهت صلاحية الحزمة؛ لم تُقبل أي إجابة";
            return new SyncResultDto(
                req.Answers.Count,
                0,
                req.Answers.Count,
                req.Answers.Select(answer => $"السؤال {answer.QuestionId}: {expiredReason}").ToList(),
                null,
                req.Answers.Select(answer => new OfflineAnswerResultDto(answer.QuestionId, false, expiredReason)).ToList());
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
        // F4 — one ack slot per submitted answer, INDEX-ADDRESSED in submission
        // order: an in-batch A→B redelivery of the same AttemptKey resolves its
        // earlier ack from the authoritative (last) delivery's verdict, after the loop.
        var answerResults = new OfflineAnswerResultDto?[req.Answers.Count];

        // F4 — A→B latest-wins: when the same AttemptKey is delivered more than
        // once inside ONE request, only the LAST delivery is authoritative — the
        // attempt is graded exactly once, with B (the client's final draft). The
        // earlier deliveries are the SAME attempt (idempotent duplicates) and are
        // acknowledged with the final verdict, never graded separately.
        var authoritativeIndexByAttemptKey = new Dictionary<string, int>(StringComparer.Ordinal);
        for (var i = 0; i < req.Answers.Count; i++)
        {
            var scanKey = NormalizeAttemptKey(req.Answers[i].AttemptKey);
            if (scanKey is not null)
                authoritativeIndexByAttemptKey[scanKey] = i; // the LAST occurrence wins
        }
        // duplicateIndex → authoritativeIndex: the in-batch earlier redeliveries
        // whose acks mirror the authoritative verdict once it is known.
        var mirroredAckByIndex = new Dictionary<int, int>();

        // Get student
        var student = await _db.Students.FirstOrDefaultAsync(s => s.Id == req.StudentId, ct);
        if (student == null)
            throw new NotFoundException("Student", req.StudentId);

        // Local: record the per-answer acknowledgment at its submission-order slot
        // (aggregate counts + reason list + the per-answer entry). Only
        // Accepted = true answers are persisted; every rejection carries its reason.
        void Acknowledge(int ackIndex, bool accepted, string? reason = null)
        {
            var ackAnswer = req.Answers[ackIndex];
            if (accepted)
            {
                success++;
            }
            else
            {
                failed++;
                errors.Add(reason!.Contains(ackAnswer.QuestionId.ToString(), StringComparison.Ordinal)
                    ? reason
                    : $"السؤال {ackAnswer.QuestionId}: {reason}");
            }
            answerResults[ackIndex] = new OfflineAnswerResultDto(ackAnswer.QuestionId, accepted, reason);
        }

        // Process each answer — one Acknowledgment per answer, in submission order.
        for (var index = 0; index < req.Answers.Count; index++)
        {
            var answer = req.Answers[index];
            AttemptLog? pendingLog = null;

            // Local: record a per-answer rejection (aggregate counts + reason list +
            // the per-answer acknowledgment entry).
            void Reject(string reason) => Acknowledge(index, false, reason);

            try
            {
                // Verify the question exists and belongs to the package
                var question = await _db.Questions
                    .Include(q => q.Options)
                    .FirstOrDefaultAsync(q => q.Id == answer.QuestionId && manifest.AllowedSubjects.Contains(q.SubjectId), ct);

                if (question == null)
                {
                    Reject($"السؤال {answer.QuestionId} غير موجود");
                    continue;
                }

                // F4 — AttemptKey idempotency: the same key is the SAME attempt. A
                // redelivery (client retry after a lost response) acks without a
                // second AttemptLog. A NEW key is a NEW attempt (an intentional
                // retake) and is never deduplicated.
                var attemptKey = NormalizeAttemptKey(answer.AttemptKey);
                if (attemptKey is not null
                    && authoritativeIndexByAttemptKey.TryGetValue(attemptKey, out var authoritativeIndex)
                    && authoritativeIndex != index)
                {
                    // An in-batch EARLIER redelivery of the same key: the LAST
                    // delivery (B) below is authoritative — mirror its verdict onto
                    // this duplicate after the loop; same attempt, never re-graded.
                    mirroredAckByIndex[index] = authoritativeIndex;
                    continue;
                }
                if (attemptKey is not null)
                {
                    if (await _db.AttemptLogs.AsNoTracking().AnyAsync(a => a.StudentId == req.StudentId && a.AttemptKey == attemptKey, ct))
                    {
                        // Already persisted server-side — acknowledged, not re-graded.
                        Acknowledge(index, true);
                        continue;
                    }
                }
                else
                {
                    // Pre-F4 client compat: the legacy per-question offline dedup.
                    // Skip already synced answers (an F4 keyed answer never lands here).
                    var existingAttempt = await _db.AttemptLogs
                        .AnyAsync(a => a.StudentId == req.StudentId
                            && a.QuestionId == answer.QuestionId
                            && a.IsOffline, ct);

                    if (existingAttempt)
                    {
                        Acknowledge(index, true);
                        continue;
                    }
                }

                // R75 P0 (W14.2 A.1): timestamp sanity replaces the former empty tamper-check
                // block. Future-dated answers indicate clock tampering; stale answers fall
                // outside any meaningful sync window. Both are rejected, never graded.
                if (answer.AnsweredAt > DateTime.UtcNow.Add(SyncClockSkewTolerance) || answer.AnsweredAt < DateTime.UtcNow.AddDays(-30))
                {
                    if (answer.AnsweredAt > DateTime.UtcNow.Add(SyncClockSkewTolerance))
                        await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning, $"Offline sync rejected: future-dated answer for question {answer.QuestionId}", ct: ct);
                    Reject("وقت الإجابة غير منطقي");
                    continue;
                }

                // F4 — per-type validation + grading. EXACTLY ONE answer shape may be
                // present and it must match the question type (correctness-shape
                // contract); a violated shape is REJECTED with a reason, never graded
                // on a guessed interpretation.
                var grade = GradeAnswer(answer, question, snapshotsByQuestion.TryGetValue(answer.QuestionId, out var snapshot) ? snapshot : null, correctAnswersRaw);
                if (grade.Reason is not null)
                {
                    Reject(grade.Reason);
                    continue;
                }

                // R75 P0 (W14.2 A.1): the former empty tamper-check block — a client-reported
                // correctness mismatch is now recorded as a security warning. The server's
                // grade is always authoritative. (An ungraded essay has nothing to compare.)
                if (grade.IsCorrect.HasValue && answer.IsCorrect != grade.IsCorrect.Value)
                    await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning, $"Offline sync correctness mismatch reported by client for question {answer.QuestionId}", ct: ct);

                // Check if first attempt
                var isFirstAttempt = !await _db.AttemptLogs
                    .AnyAsync(a => a.StudentId == req.StudentId && a.QuestionId == answer.QuestionId, ct);

                // Create attempt log
                pendingLog = new AttemptLog
                {
                    StudentId = req.StudentId,
                    QuestionId = answer.QuestionId,
                    ExamSessionId = req.ExamSessionId,
                    ExamSessionQuestionId = grade.SessionQuestionId,
                    SelectedAnswer = grade.StoredAnswer,
                    IsCorrect = grade.IsCorrect ?? false,
                    IsFirstAttempt = isFirstAttempt,
                    AttemptNumber = await _db.AttemptLogs.CountAsync(a => a.StudentId == req.StudentId && a.QuestionId == answer.QuestionId, ct) + 1,
                    DurationSeconds = answer.DurationSeconds,
                    IsOffline = true,
                    AnsweredAt = answer.AnsweredAt,
                    SyncedAt = DateTime.UtcNow,
                    AttemptKey = attemptKey,
                    GradedAt = grade.IsCorrect.HasValue ? DateTime.UtcNow : null
                };
                _db.AttemptLogs.Add(pendingLog);

                // Update question stats — an UNGRADED essay never fakes an incorrect
                // attempt into the aggregate (the D13 practice precedent); it still
                // counts as ANSWERED (QuestionsAnswered), never correct/incorrect.
                if (grade.IsCorrect.HasValue)
                {
                    question.RecordAttempt(grade.IsCorrect.Value);
                    student.RecordAnswer(grade.IsCorrect.Value);
                }
                else
                {
                    student.RecordUngradedAnswer();
                }
                student.RecordActivity();

                Acknowledge(index, true);
            }
            catch (Exception ex)
            {
                // A rejected answer must never half-commit at the final SaveChanges:
                // drop anything already staged for it (defensive — RecordAttempt/RecordAnswer
                // are pure counter bumps) and acknowledge the rejection.
                if (pendingLog is not null)
                    _db.AttemptLogs.Remove(pendingLog);
                Reject($"السؤال {answer.QuestionId}: {ex.Message}");
            }
        }

        // F4 — resolve the in-batch A→B duplicates now that the authoritative (last)
        // delivery of each attempt key has its verdict: every earlier redelivery of
        // the SAME key acks the SAME verdict — one attempt, one grade, honest acks.
        foreach (var (duplicateIndex, authoritativeIndex) in mirroredAckByIndex)
        {
            var authoritative = answerResults[authoritativeIndex];
            if (authoritative is null)
                Acknowledge(duplicateIndex, false, "الإجابة لم تُعالج"); // unreachable — every processed answer acks
            else
                Acknowledge(duplicateIndex, authoritative.Accepted, authoritative.Accepted ? null : authoritative.Reason);
        }

        // Defensive — every answer acks on every path above; the per-answer contract
        // (one OfflineAnswerResultDto per submitted answer, in submission order)
        // must never leak a missing entry.
        var acknowledgments = new List<OfflineAnswerResultDto>(req.Answers.Count);
        for (var i = 0; i < answerResults.Length; i++)
            acknowledgments.Add(answerResults[i] ?? new OfflineAnswerResultDto(req.Answers[i].QuestionId, false, "الإجابة لم تُعالج"));

        try
        {
            await _unitOfWork.SaveChangesAsync(ct);
        }
        catch (Microsoft.EntityFrameworkCore.DbUpdateException ex)
        {
            // F4 idempotency is enforced by the partial UNIQUE index
            // ix_attempt_logs_student_id_attempt_key (WHERE attempt_key IS NOT
            // NULL): a CONCURRENT duplicate delivery of the same (student,
            // attempt_key) races past the check-then-act dedup above and is
            // rejected HERE by the database itself. The single SaveChanges is
            // the batch's atomic transaction — nothing is committed, nothing is
            // double-graded, and the client (which treats every non-2xx as a
            // retryable transport failure, keeping its answers pending) retries;
            // the retry's AnyAsync dedup then acks the already-persisted attempt
            // WITHOUT re-grading it. "Never grade twice" holds under concurrency.
            throw new DomainException(
                "تعارض مزامنة متزامنة: سُجّلت هذه المحاولة بالفعل من طلب آخر؛ أعد المحاولة وستُعتمد دون تصحيح مزدوج",
                ex,
                "OFFLINE_SYNC_CONCURRENT_DUPLICATE");
        }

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
            ),
            acknowledgments);
    }

    /// <summary>F4 — the graded shape of one synced answer; Reason != null means rejected before grading.</summary>
    private sealed record OfflineGrade(bool? IsCorrect, string StoredAnswer, Guid? SessionQuestionId, string? Reason = null);

    /// <summary>F4 caps the essay payload and the attempt key (defensive server bound).</summary>
    internal const int MaxEssayTextLength = 8_000;
    internal const int MaxAttemptKeyLength = 256;

    private static string? NormalizeAttemptKey(string? value)
    {
        if (string.IsNullOrWhiteSpace(value)) return null;
        var trimmed = value.Trim();
        return trimmed.Length > MaxAttemptKeyLength ? null : trimmed;
    }

    /// <summary>
    /// F4 — validates the answer shape against the question type and grades it
    /// server-authoritatively:
    ///  - Mcq/TrueFalse (+ unknown legacy types, compat): a single option id, Guid
    ///    equality against the session snapshot, the package cache, or the live bank;
    ///  - Ordering (Decision A, 2026-12): an ORDERED option-id SEQUENCE, graded
    ///    element-wise against the expected sequence — the same items in a
    ///    different order grade differently; invalid permutations reject;
    ///  - MultipleSelect/Clinical/ImageBased/Interactive: an option-id SET,
    ///    exact set equality (set semantics — order never matters);
    ///  - Matching: prompt→target pairs, graded by [MatchingPayload.Grade] against
    ///    the snapshot's MatchingJson (session-bound) or the live bank payload;
    ///  - Essay: recorded but NEVER auto-graded (IsCorrect = null — the D13 practice
    ///    precedent; it counts as answered, never as correct/incorrect).
    /// A shape/type violation or an out-of-scope id REJECTS the answer (Reason).
    /// </summary>
    private OfflineGrade GradeAnswer(OfflineAnswerDto answer, Question question, ExamSessionQuestion? snapshot, Dictionary<Guid, string>? cachedCorrect)
    {
        var hasSingle = !string.IsNullOrWhiteSpace(answer.SelectedOptionId);
        var hasSet = answer.SelectedOptionIds is { Count: > 0 };
        var hasPairs = answer.MatchingPairs is { Count: > 0 };
        var hasEssay = !string.IsNullOrWhiteSpace(answer.EssayText);
        var hasOrdered = answer.OrderedOptionIds is { Count: > 0 };
        var presentShapes = (hasSingle ? 1 : 0) + (hasSet ? 1 : 0) + (hasPairs ? 1 : 0) + (hasEssay ? 1 : 0) + (hasOrdered ? 1 : 0);
        if (presentShapes == 0)
            return new OfflineGrade(null, "", null, "الإجابة لا تحمل أي قيمة");
        if (presentShapes > 1)
            return new OfflineGrade(null, "", null, "الإجابة تحمل أكثر من شكل واحد");

        switch (question.Type)
        {
            case QuestionType.Essay:
            {
                if (!hasEssay)
                    return new OfflineGrade(null, "", null, "شكل الإجابة لا يطابق نوع السؤال التحريري");
                var essay = answer.EssayText!.Trim();
                if (essay.Length > MaxEssayTextLength)
                    return new OfflineGrade(null, "", null, "نص الإجابة التحريرية أطول من الحد المسموح");
                // Recorded-but-ungraded — the server never fakes a correctness for prose.
                return new OfflineGrade(null, essay, snapshot?.Id, null);
            }
            case QuestionType.Matching:
            {
                if (!hasPairs)
                    return new OfflineGrade(null, "", null, "سؤال الوصل يقبل أزواج العناصر فقط");
                var matchingJson = snapshot?.MatchingJson ?? question.MatchingJson;
                if (string.IsNullOrWhiteSpace(matchingJson))
                    return new OfflineGrade(null, "", null, "سؤال الوصل بلا حمولة مطابقة");
                CMS.Domain.ValueObjects.MatchingPayload payload;
                try { payload = CMS.Domain.ValueObjects.MatchingPayload.Deserialize(matchingJson); }
                catch (DomainException) { return new OfflineGrade(null, "", null, "حمولة سؤال الوصل غير صالحة"); }
                var promptIds = payload.Prompts.Select(item => item.Id).ToHashSet();
                var targetIds = payload.Targets.Select(item => item.Id).ToHashSet();
                var submitted = new List<CMS.Domain.ValueObjects.MatchingPair>(answer.MatchingPairs!.Count);
                foreach (var pair in answer.MatchingPairs!)
                {
                    if (!promptIds.Contains(pair.PromptId) || !targetIds.Contains(pair.TargetId))
                        return new OfflineGrade(null, "", null, "الإجابة لا تنتمي إلى عناصر سؤال الوصل");
                    submitted.Add(new CMS.Domain.ValueObjects.MatchingPair(pair.PromptId, pair.TargetId));
                }
                var stored = JsonSerializer.Serialize(submitted.Select(pair => new { promptId = pair.PromptId, targetId = pair.TargetId }), PackageJsonOptions);
                return new OfflineGrade(payload.Grade(submitted).IsCorrect, stored, snapshot?.Id, null);
            }
            case QuestionType.Ordering:
            {
                // Decision A (2026-12) — the Ordering SEQUENCE answer. The student's
                // exact arrangement is graded element-wise against the
                // server-authoritative expected sequence (the snapshot's bank order
                // when session-bound, else the live bank's SortOrder). A valid
                // permutation in the wrong order grades INCORRECT (persisted); a
                // missing/duplicated/unknown/extra element REJECTS the answer; and a
                // legacy set-shaped answer (a pre-Decision-A client captured
                // Ordering as a checkbox SET) is rejected with an explicit reason —
                // never re-interpreted as an ordered answer.
                if (!hasOrdered)
                {
                    return new OfflineGrade(null, "", null, hasSet
                        ? "إجابة سؤال الترتيب يجب أن تحمل ترتيب الخيارات؛ حدّث التطبيق وأعد ترتيب الخيارات ثم أجب من جديد"
                        : "سؤال الترتيب يقبل تسلسل الخيارات فقط");
                }
                var ordered = new List<Guid>(answer.OrderedOptionIds!.Count);
                foreach (var raw in answer.OrderedOptionIds!)
                {
                    if (!Guid.TryParse(raw, out var id))
                        return new OfflineGrade(null, "", null, "معرّف الخيار غير صالح");
                    ordered.Add(id);
                }
                var snapshotOptions = snapshot is not null
                    ? ExamQueryHandlers.Deserialize<List<ExamQueryHandlers.SnapshotOption>>(snapshot.OptionsJson)
                    : question.Options.Select(option => new ExamQueryHandlers.SnapshotOption(
                        option.Id, option.OptionLetter, option.Text, option.TextHtml, option.ImageUrl,
                        option.SortOrder, option.IsCorrect, option.SortOrder)).ToList();
                var available = snapshotOptions.Select(option => option.Id).ToList();
                var expected = snapshotOptions
                    .OrderBy(option => option.BankSortOrder)
                    .ThenBy(option => option.Id)
                    .Select(option => option.Id)
                    .ToList();
                if (ordered.Any(id => !available.Contains(id)))
                    return new OfflineGrade(null, "", null, "الإجابة لا تنتمي إلى خيارات السؤال");
                if (ordered.Count != available.Count || ordered.Distinct().Count() != ordered.Count)
                    return new OfflineGrade(null, "", null, "تسلسل الإجابة ناقص أو مكرر");
                var isCorrect = CMS.Application.Common.OrderingSemantics.MatchesExpectedSequence(ordered, expected);
                return new OfflineGrade(isCorrect, CMS.Application.Common.OrderingSemantics.SerializeOrderedIds(ordered, PackageJsonOptions), snapshot?.Id, null);
            }
            case QuestionType.MultipleSelect:
            case QuestionType.Clinical:
            case QuestionType.ImageBased:
            case QuestionType.Interactive:
            {
                if (!hasSet)
                    return new OfflineGrade(null, "", null, "هذا النوع من الأسئلة يقبل مجموعة خيارات فقط");
                var selected = new HashSet<Guid>();
                foreach (var raw in answer.SelectedOptionIds!)
                {
                    if (!Guid.TryParse(raw, out var id))
                        return new OfflineGrade(null, "", null, "معرّف الخيار غير صالح");
                    selected.Add(id);
                }
                var available = snapshot is not null
                    ? ExamQueryHandlers.Deserialize<List<ExamQueryHandlers.SnapshotOption>>(snapshot.OptionsJson)
                        .Select(option => option.Id).ToHashSet()
                    : question.Options.Select(option => option.Id).ToHashSet();
                if (selected.Count == 0 || selected.Any(id => !available.Contains(id)))
                    return new OfflineGrade(null, "", null, "الإجابة لا تنتمي إلى خيارات السؤال");
                var correctSet = snapshot is not null
                    ? ExamQueryHandlers.Deserialize<List<ExamQueryHandlers.SnapshotOption>>(snapshot.OptionsJson)
                        .Where(option => option.IsCorrect).Select(option => option.Id).ToHashSet()
                    : question.Options.Where(option => option.IsCorrect).Select(option => option.Id).ToHashSet();
                var isCorrect = correctSet.SetEquals(selected);
                return new OfflineGrade(isCorrect, JsonSerializer.Serialize(selected.OrderBy(id => id).Select(id => id.ToString()).ToList(), PackageJsonOptions), snapshot?.Id, null);
            }
            default:
            {
                // Mcq / TrueFalse (+ any unknown/legacy type name, single-option compat).
                if (!hasSingle)
                    return new OfflineGrade(null, "", null, "هذا النوع من الأسئلة يقابل خياراً واحداً فقط");
                if (!Guid.TryParse(answer.SelectedOptionId, out var selectedId))
                    return new OfflineGrade(null, "", null, "معرّف الخيار غير صالح");
                var available = snapshot is not null
                    ? ExamQueryHandlers.Deserialize<List<ExamQueryHandlers.SnapshotOption>>(snapshot.OptionsJson)
                        .Select(option => option.Id).ToHashSet()
                    : question.Options.Select(option => option.Id).ToHashSet();
                if (!available.Contains(selectedId))
                    return new OfflineGrade(null, "", null, "الإجابة لا تنتمي إلى خيارات السؤال");
                bool isCorrect;
                if (snapshot is not null)
                {
                    var correctSnapshotIds = ExamQueryHandlers.Deserialize<List<ExamQueryHandlers.SnapshotOption>>(snapshot.OptionsJson)
                        .Where(option => option.IsCorrect)
                        .Select(option => option.Id)
                        .ToHashSet();
                    isCorrect = correctSnapshotIds.Contains(selectedId);
                }
                else
                {
                    var cachedCorrect2 = cachedCorrect is not null && cachedCorrect.TryGetValue(answer.QuestionId, out var cachedAnswer)
                        ? cachedAnswer
                        : null;
                    var correctOption = cachedCorrect2 is not null ? null : question.Options.FirstOrDefault(o => o.IsCorrect);
                    isCorrect = string.Equals(answer.SelectedOptionId, cachedCorrect2 ?? correctOption?.Id.ToString(), StringComparison.OrdinalIgnoreCase);
                }
                return new OfflineGrade(isCorrect, answer.SelectedOptionId, snapshot?.Id, null);
            }
        }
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

        // One corrupted/foreign manifest must fail CLOSED FOR THAT ROW ONLY — the
        // row cannot be validated, so it is excluded from the listing (never
        // surfaced as usable) instead of 403-ing the student's ENTIRE package list.
        // The client's local encrypted store remains the display authority; this
        // endpoint is the informational overlay.
        var packages = records
            .Select(record => (Record: record, Manifest: TryDeserializeManifest(record.ManifestJson)))
            .Where(package => package.Manifest is not null
                && package.Manifest.UserId == req.StudentId
                && package.Manifest.ExpiresAt > now
                && package.Manifest.AllowedSubjects is not null
                && package.Manifest.AllowedSubjects.Count > 0)
            .Select(package => new { package.Record, Manifest = package.Manifest! })
            .ToList();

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
        // Offline follow-up (Owner decision): the authoritative revocation contract —
        // status ("active"/"revoked"; expiry is derivable from ExpiresAt) plus the
        // revocation SOURCE ("student" ordinary revocation vs "admin" the
        // administrator-originated exception). This is the surface the Android
        // revocation refresher reads; an admin source is the ONLY verdict a client
        // may treat as an immediate lock+delete without student confirmation.
        return new OfflinePackageStatusDto(record.Id, record.Status, record.ExpiresAt, record.RevokedAt, DateTime.UtcNow, record.RevokedBy);
    }

    public async Task<Unit> Handle(DeleteOfflinePackageCommand req, CancellationToken ct)
    {
        EnsureOfflineIsExplicitlyEnabled();
        var package = await _db.OfflinePackageRecords.FirstOrDefaultAsync(record => record.Id == req.PackageId && record.StudentId == req.StudentId, ct);
        if (package is null) throw new NotFoundException("OfflinePackage", req.PackageId);
        package.Status = "revoked";
        package.RevokedAt = DateTime.UtcNow;
        // Offline follow-up (Owner decision): a student self-service deletion is an
        // ORDINARY revocation — clients run the student-confirmation flow for it.
        package.RevokedBy = OfflinePackageRevocation.Student;
        await _unitOfWork.SaveChangesAsync(ct);
        await _cache.RemoveAsync($"offline:{req.PackageId}", ct);
        await _cache.RemoveAsync($"offline:{req.PackageId}:answers", ct);
        await _audit.LogSecurityEventAsync(req.StudentId, null, SecurityEventType.OfflinePackageRevoked, SecuritySeverity.Warning, "Offline package revoked by student", ct: ct);
        return Unit.Value;
    }

    // No raw encryption key is generated or returned here. Key release belongs to the Phase 36 package service.

    /// <summary>
    /// Per-row manifest parse for the listing: malformed JSON yields null so the row
    /// is EXCLUDED (fail-closed for that row only) instead of failing the whole list.
    /// </summary>
    private static OfflinePackageManifest? TryDeserializeManifest(string? manifestJson)
    {
        if (string.IsNullOrWhiteSpace(manifestJson)) return null;
        try { return JsonSerializer.Deserialize<OfflinePackageManifest>(manifestJson); }
        catch (JsonException) { return null; }
    }
}
