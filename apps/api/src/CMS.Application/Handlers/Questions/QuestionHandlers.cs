using MediatR;
using Microsoft.EntityFrameworkCore;
using CMS.Application.Commands.Questions;
using CMS.Application.Common;
using CMS.Application.DTOs.Questions;
using CMS.Domain.Entities;
using CMS.Domain.Enums;
using CMS.Domain.Exceptions;
using CMS.Application.Interfaces;

namespace CMS.Application.Handlers.Questions;

/// <summary>
/// Handles all question queries (read operations).
/// </summary>
public class QuestionQueryHandlers :
    IRequestHandler<GetQuestionsQuery, PagedResult<QuestionListItemDto>>,
    IRequestHandler<GetQuestionByIdQuery, QuestionDto>,
    IRequestHandler<GetQuestionsByLectureQuery, List<QuestionListItemDto>>,
    IRequestHandler<GetRandomQuestionsQuery, List<QuestionPreviewDto>>
{
    private readonly IApplicationDbContext _db;
    private readonly IEntitlementService _entitlements;
    // W14.5 (Phase A): resolves stored image references (object keys / b2:// URIs) into
    // presigned B2 URLs during DTO mapping. Optional so existing unit-test construction
    // sites stay valid; DI always injects the registered singleton in production.
    private readonly IPresignedUrlService? _presigner;

    public QuestionQueryHandlers(IApplicationDbContext db, IEntitlementService entitlements, IPresignedUrlService? presigner = null)
    {
        _db = db;
        _entitlements = entitlements;
        _presigner = presigner;
    }

    public async Task<PagedResult<QuestionListItemDto>> Handle(GetQuestionsQuery req, CancellationToken ct)
    {
        if (!req.StudentId.HasValue || !req.SubjectId.HasValue
            || !await _entitlements.CanAccessSubjectContentAsync(
                req.StudentId.Value,
                req.SubjectId.Value,
                SubscriptionContentScope.QuestionsExams,
                ct))
            throw new ForbiddenException("لا تملك صلاحية الوصول إلى هذه المادة");

        var query = _db.Questions.AsNoTracking()
            .Where(q => q.Status == ContentStatus.Published);

        if (req.SubjectId.HasValue) query = query.Where(q => q.SubjectId == req.SubjectId);
        if (req.LectureId.HasValue) query = query.Where(q => q.LectureId == req.LectureId);
        // W14.2 A.3 (R75 P1): legacy Question.ExamId read retired — exams are composed via
        // the ExamQuestion join (D6 bank picking). W14.5 (Phase B): the dormant column
        // itself is now DROPPED (migration 20261117120000_DropQuestionExamId).
        if (req.ExamId.HasValue)
            query = query.Where(q => _db.ExamQuestions.Any(eq => eq.ExamId == req.ExamId && eq.QuestionId == q.Id));
        // W14.2 E.1 (D3): usage filter — "practice" also admits Both, "exam" also admits Both.
        if (!string.IsNullOrWhiteSpace(req.Usage) && Enum.TryParse<QuestionUsage>(req.Usage, true, out var usage))
            query = query.Where(q => q.QuestionUsage == usage || q.QuestionUsage == QuestionUsage.Both);
        if (!string.IsNullOrEmpty(req.Difficulty) && Enum.TryParse<Difficulty>(req.Difficulty, true, out var diff))
            query = query.Where(q => q.Difficulty == diff);
        if (!string.IsNullOrEmpty(req.Search))
            query = query.Where(q => q.Text.Contains(req.Search));

        query = req.Sort.ToLower() switch
        {
            "difficulty" => req.Order == "asc" ? query.OrderBy(q => q.Difficulty) : query.OrderByDescending(q => q.Difficulty),
            "views" => query.OrderByDescending(q => q.ViewsCount),
            _ => req.Order == "asc" ? query.OrderBy(q => q.CreatedAt) : query.OrderByDescending(q => q.CreatedAt)
        };

        var total = await query.CountAsync(ct);
        var questions = await query
            .Skip((req.Page - 1) * req.PageSize)
            .Take(req.PageSize)
            .Include(q => q.Lecture)
            .ToListAsync(ct);

        // Batch favorite lookup — one query for the whole page, never per item.
        var favoriteIds = req.StudentId.HasValue
            ? (await _db.Favorites.AsNoTracking()
                .Where(f => f.StudentId == req.StudentId.Value
                    && f.QuestionId.HasValue
                    && questions.Select(q => q.Id).Contains(f.QuestionId.Value))
                .Select(f => f.QuestionId!.Value)
                .ToListAsync(ct))
                .ToHashSet()
            : new HashSet<Guid>();

        var items = questions.Select(q => MapToListItem(q, favoriteIds.Contains(q.Id))).ToList();

        // Load user answers if studentId provided
        if (req.StudentId.HasValue)
        {
            var questionIds = questions.Select(q => q.Id).ToList();
            var attempts = await _db.AttemptLogs
                .Where(a => a.StudentId == req.StudentId && questionIds.Contains(a.QuestionId))
                .OrderBy(a => a.CreatedAt)
                .ToListAsync(ct);
            var userAnswers = attempts
                .GroupBy(a => a.QuestionId)
                .ToDictionary(g => g.Key, g => g.First());

            // W14.5: patch by INDEX — the previous loop mutated `items` while
            // foreach-enumerating it (items[items.IndexOf(item)] = updated), so any
            // attempt on a NON-last page item threw InvalidOperationException
            // ("Collection was modified") and failed the whole request with 500
            // (preview incident: GET /api/v1/questions, Render TraceId
            // 92e3f23da14549aeb6106ec394012661). In-place replacement semantics are
            // preserved; the O(n^2) IndexOf scan is gone as a side effect.
            for (var index = 0; index < items.Count; index++)
            {
                if (!userAnswers.TryGetValue(items[index].Id, out var answer)) continue;
                items[index] = items[index] with
                {
                    UserAnswer = new QuestionUserAnswerDto(
                        answer.SelectedAnswer, answer.IsCorrect, answer.IsFirstAttempt, answer.AnsweredAt
                    )
                };
            }
        }

        return new PagedResult<QuestionListItemDto>(items, total, req.Page, req.PageSize, (int)Math.Ceiling(total / (double)req.PageSize));
    }

    public async Task<QuestionDto> Handle(GetQuestionByIdQuery req, CancellationToken ct)
    {
        if (!req.StudentId.HasValue || !await _entitlements.CanAccessQuestionAsync(req.StudentId.Value, req.Id, "read", ct))
            throw new ForbiddenException("لا تملك صلاحية الوصول إلى هذا السؤال");

        var question = await _db.Questions.AsNoTracking()
            .Include(q => q.Options.OrderBy(o => o.SortOrder))
            .Include(q => q.Images)
            .Include(q => q.Lecture)
            .FirstOrDefaultAsync(q => q.Id == req.Id && q.Status == ContentStatus.Published, ct)
            ?? throw new NotFoundException("Question", req.Id);

        var isFavorite = req.StudentId.HasValue && await _db.Favorites.AsNoTracking()
            .AnyAsync(f => f.StudentId == req.StudentId.Value && f.QuestionId == req.Id, ct);

        var dto = MapToDto(question, isFavorite);

        // Load user answer if student
        if (req.StudentId.HasValue)
        {
            var answer = await _db.AttemptLogs
                .Where(a => a.StudentId == req.StudentId && a.QuestionId == req.Id)
                .OrderBy(a => a.CreatedAt)
                .FirstOrDefaultAsync(ct);

            if (answer != null)
            {
                dto = dto with
                {
                    UserAnswer = new QuestionUserAnswerDto(answer.SelectedAnswer, answer.IsCorrect, answer.IsFirstAttempt, answer.AnsweredAt),
                    // Only show correct answer + explanation if already answered
                    Options = question.Options.Select(o => new QuestionOptionDto(o.Id, o.OptionLetter, o.Text, o.ImageUrl)).ToList(),
                };
            }
        }

        // W14.5 (Phase A): apply AFTER every other shaping step so both the initial
        // mapping and the already-answered re-mapping resolve image references.
        dto = await WithPresignedImagesAsync(dto, ct);

        return dto;
    }

    public async Task<List<QuestionListItemDto>> Handle(GetQuestionsByLectureQuery req, CancellationToken ct)
    {
        var subjectId = await _db.Lectures.AsNoTracking()
            .Where(lecture => lecture.Id == req.LectureId && lecture.Status == "active" && lecture.DeletedAt == null)
            .Select(lecture => (Guid?)lecture.SubjectId)
            .FirstOrDefaultAsync(ct);
        if (!req.StudentId.HasValue || !subjectId.HasValue
            || !await _entitlements.CanAccessSubjectContentAsync(
                req.StudentId.Value,
                subjectId.Value,
                SubscriptionContentScope.QuestionsExams,
                ct))
            throw new ForbiddenException("لا تملك صلاحية الوصول إلى أسئلة هذه المحاضرة");

        var questions = await _db.Questions.AsNoTracking()
            .Where(q => q.LectureId == req.LectureId && q.SubjectId == subjectId.Value && q.Status == ContentStatus.Published)
            .OrderBy(q => q.CreatedAt)
            .Include(q => q.Lecture)
            .ToListAsync(ct);

        // Batch favorite lookup — one query for the whole lecture, never per item.
        var favoriteIds = req.StudentId.HasValue
            ? (await _db.Favorites.AsNoTracking()
                .Where(f => f.StudentId == req.StudentId.Value
                    && f.QuestionId.HasValue
                    && questions.Select(q => q.Id).Contains(f.QuestionId.Value))
                .Select(f => f.QuestionId!.Value)
                .ToListAsync(ct))
                .ToHashSet()
            : new HashSet<Guid>();

        return questions.Select(q => MapToListItem(q, favoriteIds.Contains(q.Id))).ToList();
    }

    // ===== Wave 16.2 (C3-1) — random bank draw =====

    /// <summary>
    /// Random-N draw over the subject's practice-eligible bank. The student view is the
    /// preview contract (options/images, no correctness flags); the draw order is the
    /// presentation order of the training run.
    /// </summary>
    public async Task<List<QuestionPreviewDto>> Handle(GetRandomQuestionsQuery req, CancellationToken ct)
    {
        if (!await _entitlements.CanAccessSubjectContentAsync(
                req.StudentId, req.SubjectId, SubscriptionContentScope.QuestionsExams, ct))
            throw new ForbiddenException("لا تملك صلاحية الوصول إلى هذه المادة");
        if (req.Count is < 1 or > 100)
            throw new DomainException("عدد الأسئلة المطلوب يجب أن يكون بين 1 و 100", "INVALID_RANDOM_COUNT");

        // Base pool: the subject's practice-eligible bank (mirrors PracticeEligibleQuestions
        // — published, not deleted, usable in practice). Exam-only questions stay out of
        // training draws on purpose.
        var query = _db.Questions.AsNoTracking()
            .Where(q => q.SubjectId == req.SubjectId
                && q.Status == ContentStatus.Published
                && q.DeletedAt == null
                && (q.QuestionUsage == QuestionUsage.Practice || q.QuestionUsage == QuestionUsage.Both));

        // C3-1 optional narrowings.
        if (req.LectureIds is { Count: > 0 })
            query = query.Where(q => q.LectureId != null && req.LectureIds.Contains(q.LectureId.Value));
        if (req.ParagraphTags is { Count: > 0 })
            query = query.Where(q => q.ParagraphTag != null && req.ParagraphTags.Contains(q.ParagraphTag));
        if (req.SemesterCourseId.HasValue)
            query = query.Where(q => q.SemesterCourseId == req.SemesterCourseId);

        // The draw itself. EF.Functions.Random() has no InMemory translation (the unit-test
        // harness runs InMemory), so the draw follows the W14 exam-shuffle idiom instead:
        // materialize the light id projection, shuffle client-side, take Count, then
        // hydrate the winners. Distinct by construction — an id cannot be drawn twice.
        var ids = await query.Select(q => q.Id).ToListAsync(ct);
        var drawn = ids.OrderBy(_ => Guid.NewGuid()).Take(req.Count).ToList();
        if (drawn.Count == 0) return new List<QuestionPreviewDto>();

        var questions = await _db.Questions.AsNoTracking()
            .Include(q => q.Options)
            .Include(q => q.Images)
            .Where(q => drawn.Contains(q.Id))
            .ToListAsync(ct);

        // Preserve the draw order — the training run renders in the drawn sequence.
        var byId = questions.ToDictionary(q => q.Id);
        return drawn.Select(id => MapToPreview(byId[id])).ToList();
    }

    // ===== Mappers =====
    private static QuestionListItemDto MapToListItem(Question q, bool isFavorite) => new(
        q.Id, q.Text.Length > 150 ? q.Text[..150] + "..." : q.Text,
        q.Type.ToString(), q.Difficulty.ToString(),
        q.Tags, q.Lecture?.NameAr, q.Year, null, isFavorite,
        q.QuestionUsage.ToString() // W14.2 E.1 (D3)
    );

    private static QuestionDto MapToDto(Question q, bool isFavorite) => new(
        q.Id, q.Text, q.TextHtml, q.Type.ToString(), q.Difficulty.ToString(),
        q.Tags, q.Lecture?.NameAr, q.Year, q.Reference, q.ParagraphTag,
        q.Options.OrderBy(o => o.SortOrder).Select(o => new QuestionOptionDto(o.Id, o.OptionLetter, o.Text, o.ImageUrl)).ToList(),
        q.Images.Select(img => new QuestionImageDto(img.Id, img.ImageUrl, img.AltText, img.Caption)).ToList(),
        null, isFavorite, new QuestionStatsDto(q.AttemptsCount, q.GetCorrectRate()),
        q.SemesterCourseId, // Wave 16.2 (C3-3)
        // W20.5 — the student matching surface (prompts + targets only; the pairs
        // stay server-side until the answer reveal). Full `Matching` stays null here.
        MatchingItems: q.GetMatchingPayload() is { } studentMatching ? MatchingMapper.ToStudentDto(studentMatching) : null
    );

    /// <summary>Wave 16.2 (C3-1): student-view mapper for the random draw — same shape as
    /// the admin preview endpoint (no correctness flags, no explanation). Decision A
    /// (2026-12): an Ordering question's options ship in the DETERMINISTIC DISPLAY
    /// SHUFFLE with display-index letters — the bank order/letters are the answer key
    /// and must never ride a student payload.</summary>
    private static QuestionPreviewDto MapToPreview(Question q) => new(
        q.Id, q.Text, q.Type.ToString(), q.Difficulty.ToString(), q.Tags,
        MapPreviewOptions(q),
        q.Images.OrderBy(i => i.SortOrder)
            .Select(i => new PreviewImageDto(i.ImageUrl, i.AltText, i.SortOrder)).ToList());

    private static List<PreviewOptionDto> MapPreviewOptions(Question q)
    {
        if (q.Type == QuestionType.Ordering)
        {
            var shuffled = CMS.Application.Common.OrderingSemantics.ShuffledForDisplay(q.Id.ToString(), q.Options, option => option.Id);
            return shuffled.Select((option, index) => new PreviewOptionDto(
                option.Id, CMS.Application.Common.OrderingSemantics.DisplayLetter(index), option.Text, option.ImageUrl)).ToList();
        }
        return q.Options.OrderBy(o => o.SortOrder)
            .Select(o => new PreviewOptionDto(o.Id, o.OptionLetter, o.Text, o.ImageUrl)).ToList();
    }

    /// <summary>
    /// W14.5 (Phase A) — resolves every question-image and option-image reference
    /// through the B2 presigned URL service: absolute http(s) URLs pass through
    /// unchanged (the existing public-URL production contract), bare object keys and
    /// b2:// URIs are replaced with freshly generated presigned URLs. A null service
    /// (direct construction in unit tests) skips resolution entirely; resolution
    /// failures degrade to the stored value and never fail the read.
    /// </summary>
    private async Task<QuestionDto> WithPresignedImagesAsync(QuestionDto dto, CancellationToken ct)
    {
        if (_presigner is null) return dto;

        var options = new List<QuestionOptionDto>(dto.Options.Count);
        foreach (var option in dto.Options)
            options.Add(option with { ImageUrl = await _presigner.ResolveImageUrlAsync(option.ImageUrl, ct) });

        var images = new List<QuestionImageDto>(dto.Images.Count);
        foreach (var image in dto.Images)
            images.Add(image with { ImageUrl = await _presigner.ResolveImageUrlAsync(image.ImageUrl, ct) ?? image.ImageUrl });

        return dto with { Options = options, Images = images };
    }
}

/// <summary>
/// Handles question create/update/delete/publish/archive commands.
/// </summary>
public class QuestionCommandHandlers :
    IRequestHandler<CreateQuestionCommand, QuestionDto>,
    IRequestHandler<UpdateQuestionCommand, QuestionDto>,
    IRequestHandler<DeleteQuestionCommand, Unit>,
    IRequestHandler<PublishQuestionCommand, Unit>,
    IRequestHandler<ArchiveQuestionCommand, Unit>,
    IRequestHandler<AnswerQuestionCommand, AnswerResultDto>,
    IRequestHandler<ReportQuestionCommand, Unit>,
    IRequestHandler<ImportQuestionsCommand, ImportResultDto>
{
    private readonly IApplicationDbContext _db;
    private readonly IUnitOfWork _unitOfWork;
    private readonly IEntitlementService _entitlements;
    // Push 2 / Track 2: activity-monitor writer (best-effort — never fails the business op).
    private readonly IAdminActivityWriter _activity;

    public QuestionCommandHandlers(IApplicationDbContext db, IUnitOfWork unitOfWork, IEntitlementService entitlements, IAdminActivityWriter activity)
    {
        _db = db;
        _unitOfWork = unitOfWork;
        _entitlements = entitlements;
        _activity = activity;
    }

    public async Task<QuestionDto> Handle(CreateQuestionCommand req, CancellationToken ct)
    {
        var type = Enum.Parse<QuestionType>(req.Type, true);
        var difficulty = Enum.Parse<Difficulty>(req.Difficulty, true);

        // W20.5 — the وصل payload is only legal on Matching rows; a payload on any
        // other type is an authoring error surfaced loudly, never silently stored.
        if (type != QuestionType.Matching && req.Matching is not null)
            throw new DomainException("حمولة الوصل تُخزَّن على أسئلة الوصل فقط");

        var question = Question.Create(req.Text, type, req.SubjectId, req.LectureId, difficulty, req.Tags, req.CreatedBy);
        question.UpdateExplanation(req.Explanation);
        if (req.Reference != null) question.SetReference(req.Reference);
        if (req.ParagraphTag != null) question.SetParagraphTag(req.ParagraphTag);
        if (req.Year.HasValue) typeof(Question).GetProperty("Year")?.SetValue(question, req.Year);

        // Wave 16.2 (C3-3): optional exam-course ("دورة") anchor — existence-checked so a
        // typo id cannot silently park the question outside every course scope.
        if (req.SemesterCourseId.HasValue)
        {
            var courseExists = await _db.ExamCourses.AsNoTracking()
                .AnyAsync(course => course.Id == req.SemesterCourseId.Value, ct);
            if (!courseExists)
                throw new NotFoundException("ExamCourse", req.SemesterCourseId.Value);
            question.SetSemesterCourse(req.SemesterCourseId);
        }

        if (type == QuestionType.Essay)
        {
            question.SetCorrectAnswer(req.CorrectAnswer ?? string.Empty);
        }
        else if (type == QuestionType.Matching)
        {
            // W20.5 — Matching questions carry the payload instead of options;
            // SetMatchingPayload runs the full invariant validation (equal counts,
            // bijective pairs).
            if (req.Matching is null)
                throw new DomainException("سؤال الوصل يتطلب حمولة العناصر والأزواج");
            question.SetMatchingPayload(MatchingMapper.ToDomain(req.Matching));
        }
        else
        {
            for (var i = 0; i < req.Options.Count; i++)
            {
                var opt = req.Options[i];
                question.AddOption(opt.Text, opt.IsCorrect, ((char)('A' + i)).ToString());
            }
        }

        await _db.Questions.AddAsync(question, ct);
        await _unitOfWork.SaveChangesAsync(ct);

        // Push 2 / Track 2: activity log (best-effort, after the business commit).
        await _activity.LogAsync(req.CreatedBy, AdminActivityActionType.CreateQuestion, question.Id.ToString(),
            new { questionId = question.Id, type = req.Type, subjectId = req.SubjectId }, req.SessionId, ct);

        return new QuestionDto(
            question.Id, question.Text, question.TextHtml, question.Type.ToString(),
            question.Difficulty.ToString(), question.Tags, null, req.Year, req.Reference, question.ParagraphTag,
            question.Options.OrderBy(o => o.SortOrder).Select(o => new QuestionOptionDto(o.Id, o.OptionLetter, o.Text, o.ImageUrl)).ToList(),
            new List<QuestionImageDto>(), null, false, new QuestionStatsDto(0, 0),
            question.SemesterCourseId, // Wave 16.2 (C3-3)
            question.GetMatchingPayload() is { } createdMatching ? MatchingMapper.ToDto(createdMatching) : null // W20.5
        );
    }

    public async Task<QuestionDto> Handle(UpdateQuestionCommand req, CancellationToken ct)
    {
        var question = await _db.Questions
            .Include(q => q.Options)
            .FirstOrDefaultAsync(q => q.Id == req.Id, ct)
            ?? throw new NotFoundException("Question", req.Id);

        // W20.5 — same guard as create: the وصل payload never rides a non-Matching row.
        if (question.Type != QuestionType.Matching && req.Matching is not null)
            throw new DomainException("حمولة الوصل تُخزَّن على أسئلة الوصل فقط");

        // Update basic info via reflection
        typeof(Question).GetProperty("Text")?.SetValue(question, req.Text);
        typeof(Question).GetProperty("Difficulty")?.SetValue(question, Enum.Parse<Difficulty>(req.Difficulty, true));
        question.UpdateExplanation(req.Explanation);
        if (req.Reference != null) question.SetReference(req.Reference);
        typeof(Question).GetProperty("Tags")?.SetValue(question, req.Tags);
        // Push 2 / Track 1: year + paragraph tag are now editable after creation.
        if (req.Year.HasValue) typeof(Question).GetProperty("Year")?.SetValue(question, req.Year);
        if (req.ParagraphTag != null) question.SetParagraphTag(req.ParagraphTag);

        // Wave 16.2 (C3-3): the exam-course ("دورة") anchor is editable after creation —
        // set when provided (mirrors the Year/ParagraphTag update semantics), with the
        // same existence check as create.
        if (req.SemesterCourseId.HasValue)
        {
            var courseExists = await _db.ExamCourses.AsNoTracking()
                .AnyAsync(course => course.Id == req.SemesterCourseId.Value, ct);
            if (!courseExists)
                throw new NotFoundException("ExamCourse", req.SemesterCourseId.Value);
            question.SetSemesterCourse(req.SemesterCourseId);
        }

        if (question.Type == QuestionType.Essay)
        {
            if (!string.IsNullOrWhiteSpace(req.CorrectAnswer)) question.SetCorrectAnswer(req.CorrectAnswer);
        }
        else if (question.Type == QuestionType.Matching)
        {
            // W20.5 — a provided payload REPLACES the stored one (full revalidation);
            // null keeps the stored payload (text/explanation-only edits).
            if (req.Matching is not null) question.SetMatchingPayload(MatchingMapper.ToDomain(req.Matching));
        }
        else
        {
            _db.QuestionOptions.RemoveRange(question.Options);
            question.Options.Clear();
            for (var i = 0; i < req.Options.Count; i++)
            {
                var opt = req.Options[i];
                question.AddOption(opt.Text, opt.IsCorrect, ((char)('A' + i)).ToString());
            }
        }

        await _unitOfWork.SaveChangesAsync(ct);

        return new QuestionDto(
            question.Id, question.Text, question.TextHtml, question.Type.ToString(),
            question.Difficulty.ToString(), question.Tags, null, question.Year, question.Reference, question.ParagraphTag,
            question.Options.OrderBy(o => o.SortOrder).Select(o => new QuestionOptionDto(o.Id, o.OptionLetter, o.Text, o.ImageUrl)).ToList(),
            new List<QuestionImageDto>(), null, false, new QuestionStatsDto(question.AttemptsCount, question.GetCorrectRate()),
            question.SemesterCourseId, // Wave 16.2 (C3-3)
            question.GetMatchingPayload() is { } updatedMatching ? MatchingMapper.ToDto(updatedMatching) : null // W20.5
        );
    }

    public async Task<Unit> Handle(DeleteQuestionCommand req, CancellationToken ct)
    {
        var question = await _db.Questions.FirstOrDefaultAsync(q => q.Id == req.Id, ct)
            ?? throw new NotFoundException("Question", req.Id);
        question.SoftDelete(req.DeletedBy);
        await _unitOfWork.SaveChangesAsync(ct);
        return Unit.Value;
    }

    public async Task<Unit> Handle(PublishQuestionCommand req, CancellationToken ct)
    {
        var question = await _db.Questions
            .Include(q => q.Options)
            .FirstOrDefaultAsync(q => q.Id == req.Id, ct)
            ?? throw new NotFoundException("Question", req.Id);
        question.Publish();
        await _unitOfWork.SaveChangesAsync(ct);
        return Unit.Value;
    }

    public async Task<Unit> Handle(ArchiveQuestionCommand req, CancellationToken ct)
    {
        var question = await _db.Questions.FirstOrDefaultAsync(q => q.Id == req.Id, ct)
            ?? throw new NotFoundException("Question", req.Id);
        question.Archive();
        await _unitOfWork.SaveChangesAsync(ct);
        return Unit.Value;
    }

    /// <summary>
    /// Handles answering a question - records attempt, updates stats, returns feedback.
    /// </summary>
    public async Task<AnswerResultDto> Handle(AnswerQuestionCommand req, CancellationToken ct)
    {
        if (!await _entitlements.CanAccessQuestionAsync(req.StudentId, req.QuestionId, "answer", ct))
            throw new ForbiddenException("لا تملك صلاحية الإجابة عن هذا السؤال");

        var question = await _db.Questions
            .Include(q => q.Options)
            .FirstOrDefaultAsync(q => q.Id == req.QuestionId && q.Status == ContentStatus.Published, ct)
            ?? throw new NotFoundException("Question", req.QuestionId);

        // Check if first attempt
        var isFirstAttempt = !await _db.AttemptLogs.AnyAsync(a => a.StudentId == req.StudentId && a.QuestionId == req.QuestionId, ct);

        // Essay answers are compared only after whitespace/case normalization. They are not AI-graded.
        var correctOptions = question.Options.Where(o => o.IsCorrect).ToList();
        var correctOption = correctOptions.FirstOrDefault();
        var submittedAnswer = question.Type == QuestionType.Essay
            ? req.AnswerText?.Trim()
            : req.SelectedOptionId;
        if (question.Type == QuestionType.Matching)
        {
            // W20.5 — the matching answer rides SelectedOptionId as a JSON array of
            // {promptId, targetId} pairs; per-pair correctness + overall come from
            // the domain grader (all-or-nothing, the MultipleSelect precedent).
            var matchingPayload = question.GetMatchingPayload()
                ?? throw new DomainException("سؤال الوصل بلا حمولة مطابقة");
            submittedAnswer = req.SelectedOptionId?.Trim();
            if (string.IsNullOrWhiteSpace(submittedAnswer))
                throw new DomainException("الإجابة مطلوبة");
            var grade = matchingPayload.Grade(MatchingMapper.ParseSubmittedPairs(submittedAnswer));
            var matchingResult = MatchingMapper.ToResultDto(grade, matchingPayload);
            return await RecordMatchingAttemptAsync(question, req, submittedAnswer, grade.IsCorrect, matchingResult, isFirstAttempt, ct);
        }
        if (string.IsNullOrWhiteSpace(submittedAnswer))
            throw new DomainException(question.Type == QuestionType.Essay ? "An answer is required" : "An option is required");
        bool isCorrect;
        if (question.Type == QuestionType.Essay)
        {
            isCorrect = string.Equals(NormalizeAnswer(submittedAnswer), NormalizeAnswer(question.CorrectAnswer), StringComparison.Ordinal);
        }
        else if (question.Type == QuestionType.MultipleSelect)
        {
            // Multi-select practice answers mirror the exam-engine contract: a JSON array of
            // option ids (comma-separated ids are accepted as a legacy fallback). The submitted
            // set must match the correct set exactly — no missing, no extra, no duplicates.
            var expectedIds = correctOptions.Select(o => o.Id).ToHashSet();
            var selectedIds = ParseSelectedOptionIds(submittedAnswer);
            isCorrect = selectedIds.Count > 0 && selectedIds.ToHashSet().SetEquals(expectedIds);
        }
        else if (question.Type == QuestionType.Ordering)
        {
            // Decision A (2026-12) — the Ordering SEQUENCE answer: a JSON array of
            // option ids in the student's arrangement. An invalid permutation rejects
            // (never graded on a guessed shape); a valid arrangement grades by exact
            // element-wise order against the authoring sequence — the same items in a
            // different order grade differently.
            var expectedSequence = question.Options.OrderBy(o => o.SortOrder).ThenBy(o => o.Id).Select(o => o.Id).ToList();
            var orderedIds = CMS.Application.Common.OrderingSemantics.ParseOrderedIds(submittedAnswer);
            if (!CMS.Application.Common.OrderingSemantics.IsValidPermutation(orderedIds, expectedSequence))
                throw new DomainException("الإجابة لا تنتمي إلى خيارات سؤال الترتيب");
            isCorrect = CMS.Application.Common.OrderingSemantics.MatchesExpectedSequence(orderedIds, expectedSequence);
        }
        else
        {
            isCorrect = submittedAnswer == correctOption?.Id.ToString();
        }

        // Record attempt
        var attempt = new AttemptLog
        {
            StudentId = req.StudentId,
            QuestionId = req.QuestionId,
            SelectedAnswer = submittedAnswer,
            IsCorrect = isCorrect,
            IsFirstAttempt = isFirstAttempt,
            AttemptNumber = await _db.AttemptLogs.CountAsync(a => a.StudentId == req.StudentId && a.QuestionId == req.QuestionId, ct) + 1,
            DurationSeconds = req.DurationSeconds,
            IsOffline = req.IsOffline
        };
        await _db.AttemptLogs.AddAsync(attempt, ct);

        // Update question stats
        question.RecordAttempt(isCorrect);

        // Update student stats
        var student = await _db.Students.FirstOrDefaultAsync(s => s.Id == req.StudentId, ct);
        if (student != null)
        {
            student.RecordActivity();
            student.RecordAnswer(isCorrect);
        }

        await _unitOfWork.SaveChangesAsync(ct);

        // Build response
        string correctOptionIdDisplay;
        string correctOptionLetterDisplay;
        if (question.Type == QuestionType.Ordering)
        {
            // Decision A (2026-12) — the reveal is the authoring SEQUENCE (post-answer,
            // the key may ship): ids and letters in SortOrder order.
            var orderedReveal = question.Options.OrderBy(o => o.SortOrder).ThenBy(o => o.Id).ToList();
            correctOptionIdDisplay = string.Join(",", orderedReveal.Select(o => o.Id));
            correctOptionLetterDisplay = string.Join(" ← ", orderedReveal.Select(o => o.OptionLetter));
        }
        else if (question.Type == QuestionType.MultipleSelect)
        {
            correctOptionIdDisplay = string.Join(",", correctOptions.Select(o => o.Id));
            correctOptionLetterDisplay = string.Join(",", correctOptions.Select(o => o.OptionLetter));
        }
        else
        {
            correctOptionIdDisplay = correctOption?.Id.ToString() ?? "";
            correctOptionLetterDisplay = correctOption?.OptionLetter ?? "";
        }
        return new AnswerResultDto(
            IsCorrect: isCorrect,
            CorrectOptionId: correctOptionIdDisplay,
            CorrectOptionLetter: correctOptionLetterDisplay,
            Explanation: question.Explanation,
            ExplanationHtml: question.ExplanationHtml,
            Reference: question.Reference,
            IsFirstAttempt: isFirstAttempt,
            NewAchievements: new List<AchievementDto>(), // TODO: Check achievements
            UpdatedStats: student != null ? new UpdatedStatsDto(
                student.QuestionsAnswered,
                student.CorrectAnswers,
                student.GetAccuracy(),
                student.CurrentStreak
            ) : null,
            CorrectAnswerText: question.Type == QuestionType.Essay ? question.CorrectAnswer : null
        );
    }

    /// <summary>
    /// W20.5 — records a graded matching attempt and returns the matching-shaped result
    /// (per-pair correctness + the correct map). Shares the attempt/stats bookkeeping
    /// with the choice-type path.
    /// </summary>
    private async Task<AnswerResultDto> RecordMatchingAttemptAsync(
        Question question,
        AnswerQuestionCommand req,
        string submittedAnswer,
        bool isCorrect,
        MatchingResultDto matchingResult,
        bool isFirstAttempt,
        CancellationToken ct)
    {
        var attempt = new AttemptLog
        {
            StudentId = req.StudentId,
            QuestionId = req.QuestionId,
            SelectedAnswer = submittedAnswer,
            IsCorrect = isCorrect,
            IsFirstAttempt = isFirstAttempt,
            AttemptNumber = await _db.AttemptLogs.CountAsync(a => a.StudentId == req.StudentId && a.QuestionId == req.QuestionId, ct) + 1,
            DurationSeconds = req.DurationSeconds,
            IsOffline = req.IsOffline
        };
        await _db.AttemptLogs.AddAsync(attempt, ct);

        question.RecordAttempt(isCorrect);

        var student = await _db.Students.FirstOrDefaultAsync(s => s.Id == req.StudentId, ct);
        if (student != null)
        {
            student.RecordActivity();
            student.RecordAnswer(isCorrect);
        }

        await _unitOfWork.SaveChangesAsync(ct);

        return new AnswerResultDto(
            IsCorrect: isCorrect,
            CorrectOptionId: "",
            CorrectOptionLetter: "",
            Explanation: question.Explanation,
            ExplanationHtml: question.ExplanationHtml,
            Reference: question.Reference,
            IsFirstAttempt: isFirstAttempt,
            NewAchievements: new List<AchievementDto>(),
            UpdatedStats: student != null ? new UpdatedStatsDto(
                student.QuestionsAnswered,
                student.CorrectAnswers,
                student.GetAccuracy(),
                student.CurrentStreak
            ) : null,
            CorrectAnswerText: null,
            MatchingResult: matchingResult
        );
    }

    private static string NormalizeAnswer(string value) => string.Join(' ', value.Trim().Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries)).ToUpperInvariant();

    /// <summary>
    /// Parses a multi-select answer payload. Identical semantics to the exam engine:
    /// a JSON array of option ids, with a comma-separated list accepted as a legacy fallback.
    /// </summary>
    private static IReadOnlyCollection<Guid> ParseSelectedOptionIds(string answer)
    {
        try
        {
            using var document = System.Text.Json.JsonDocument.Parse(answer);
            if (document.RootElement.ValueKind == System.Text.Json.JsonValueKind.Array)
            {
                return document.RootElement.EnumerateArray()
                    .Where(element => Guid.TryParse(element.GetString(), out _))
                    .Select(element => Guid.Parse(element.GetString()!))
                    .Distinct()
                    .ToList();
            }
        }
        catch (System.Text.Json.JsonException)
        {
            // Existing client contracts submit one GUID directly; parse it below.
        }
        return answer.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
            .Select(value => Guid.TryParse(value, out var id) ? id : Guid.Empty)
            .Where(id => id != Guid.Empty)
            .Distinct()
            .ToList();
    }

    public async Task<Unit> Handle(ReportQuestionCommand req, CancellationToken ct)
    {
        var question = await _db.Questions.FirstOrDefaultAsync(q => q.Id == req.QuestionId, ct)
            ?? throw new NotFoundException("Question", req.QuestionId);

        if (!Enum.TryParse<ErrorReportReason>(req.ReasonType, true, out var reasonType))
            throw new DomainException("سبب التقرير غير صالح", "INVALID_REPORT_REASON");

        // W14.2 B.4 (D12): optional triage classification; unknown values → Other
        // (never a 400 — the legacy free-form contract keeps working unchanged).
        var reportType = string.IsNullOrWhiteSpace(req.ReportType)
            ? ReportType.Other
            : Enum.TryParse<ReportType>(req.ReportType, true, out var parsedReportType)
                ? parsedReportType
                : ReportType.Other;

        var report = new ErrorReport
        {
            StudentId = req.StudentId,
            QuestionId = req.QuestionId,
            ReasonType = reasonType,
            ReportType = reportType,
            Description = req.Description,
            ScreenshotUrl = req.ScreenshotUrl,
            Status = ErrorReportStatus.Pending
        };

        await _db.ErrorReports.AddAsync(report, ct);
        question.IncrementReports();
        await _unitOfWork.SaveChangesAsync(ct);
        return Unit.Value;
    }

    /// <summary>
    /// Bulk import questions from Excel/CSV data.
    /// W22.3 (R-04): per-row validation raises <see cref="BusinessRuleViolationException"/>
    /// — the project-standard domain exception — instead of a bare <see cref="Exception"/>.
    /// The per-row catch still folds each row's message into the ImportResultDto errors
    /// list (a 200 with an honest per-row Arabic report); but if the catch is ever
    /// narrowed/removed, the middleware maps the domain exception to a 400
    /// ProblemDetails carrying the Arabic message — never an opaque 500.
    /// </summary>
    public async Task<ImportResultDto> Handle(ImportQuestionsCommand req, CancellationToken ct)
    {
        int success = 0, failed = 0;
        var errors = new List<string>();

        for (int i = 0; i < req.Questions.Count; i++)
        {
            var row = req.Questions[i];
            try
            {
                if (string.IsNullOrWhiteSpace(row.Text)) throw new BusinessRuleViolationException("نص السؤال مطلوب");
                if (string.IsNullOrWhiteSpace(row.CorrectOption)) throw new BusinessRuleViolationException("الإجابة الصحيحة مطلوبة");
                if (!Enum.TryParse<Difficulty>(row.Difficulty, true, out var diff)) diff = Difficulty.Medium;

                var tags = row.Tags?.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).ToList() ?? new();

                var question = Question.Create(row.Text, QuestionType.Mcq, req.SubjectId, req.LectureId, diff, tags, req.CreatedBy);
                question.UpdateExplanation(row.Explanation);
                if (row.Reference != null) question.SetReference(row.Reference);
                if (row.Year.HasValue) typeof(Question).GetProperty("Year")?.SetValue(question, row.Year);

                // Add options
                var correctLetter = row.CorrectOption.ToUpper().Trim();
                question.AddOption(row.OptionA, correctLetter == "A");
                if (!string.IsNullOrWhiteSpace(row.OptionB)) question.AddOption(row.OptionB, correctLetter == "B");
                if (!string.IsNullOrWhiteSpace(row.OptionC)) question.AddOption(row.OptionC, correctLetter == "C");
                if (!string.IsNullOrWhiteSpace(row.OptionD)) question.AddOption(row.OptionD, correctLetter == "D");

                await _db.Questions.AddAsync(question, ct);
                success++;
            }
            catch (Exception ex)
            {
                failed++;
                errors.Add($"السطر {i + 1}: {ex.Message}");
            }
        }

        await _unitOfWork.SaveChangesAsync(ct);
        return new ImportResultDto(req.Questions.Count, success, failed, errors);
    }
}
