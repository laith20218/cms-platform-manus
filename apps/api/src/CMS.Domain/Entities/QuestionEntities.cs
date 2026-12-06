using CMS.Domain.Common;
using CMS.Domain.Enums;
using CMS.Domain.Exceptions;

namespace CMS.Domain.Entities;

/// <summary>
/// Question entity - core content of the platform.
/// Supports MCQ currently, extensible to other types.
/// </summary>
public class Question : AuditableEntity
{
    public QuestionType Type { get; private set; }
    /// <summary>
    /// Wave 14.1 (D3): where this question may be used — practice drills, official
    /// exams, or both. Separated from Type (MCQ/TF/Essay) so a question can be
    /// exam-locked without changing its shape. Defaults to Both; legacy rows are
    /// backfilled to Both by the W14.1 migration (zero behavior change).
    /// </summary>
    public QuestionUsage QuestionUsage { get; private set; } = QuestionUsage.Both;
    public Guid SubjectId { get; private set; }
    public Guid? LectureId { get; private set; }
    /// <summary>
    /// Wave 16.2 (C3-3): FK of the exam-course ("دورة") anchor this question is scoped to.
    /// NULL = bank-wide (subject-wide) question. The Owner decision names the concept
    /// "SemesterCourse"; in THIS schema the semester-scoped course entity is ExamCourse
    /// (W14.1 D1 — Year + Semester + Subject bundle), so the FK targets exam_courses.
    /// </summary>
    public Guid? SemesterCourseId { get; private set; }
    // W14.5 (Phase B): the legacy Question.ExamId column is DROPPED (migration
    // 20261117120000_DropQuestionExamId). Exams have been composed exclusively via
    // the ExamQuestion join since W14.2 (R75 P1) — the column sat dormant since then.

    // Content
    public string Text { get; private set; } = string.Empty;
    public string? TextHtml { get; private set; }
    public string CorrectAnswer { get; private set; } = string.Empty;
    public string Explanation { get; private set; } = string.Empty;
    public string? ExplanationHtml { get; private set; }
    /// <summary>
    /// Wave 20.5 (owner decision 3) — the Matching (وصل) payload: two sets of
    /// items (prompts + targets) with stable ids + the correct pairs map, serialized
    /// as JSON. NULL on every non-Matching row (and Matching rows not yet authored).
    /// Snapshot verbatim onto ExamSessionQuestion.MatchingJson by the exam engine.
    /// </summary>
    public string? MatchingJson { get; private set; }

    // Metadata
    public List<string> Tags { get; private set; } = new();
    public Difficulty Difficulty { get; private set; }
    public int? Year { get; private set; }
    public string? Reference { get; private set; }
    /// <summary>
    /// Push 2 / Track 1: institutional paragraph tag (وسم الفقرة) — locates the question inside
    /// the official curriculum document (e.g. "الفصل الأول"). Nullable: legacy rows stay valid.
    /// </summary>
    public string? ParagraphTag { get; private set; }

    // Denormalized stats
    public int ViewsCount { get; private set; }
    public int AttemptsCount { get; private set; }
    public int CorrectAttempts { get; private set; }
    public int ReportsCount { get; private set; }

    // Status
    public ContentStatus Status { get; private set; }

    // Navigation
    public Subject Subject { get; private set; } = null!;
    public Lecture? Lecture { get; private set; }
    /// <summary>Wave 16.2 (C3-3): the exam-course ("دورة") anchor — see SemesterCourseId.</summary>
    public ExamCourse? SemesterCourse { get; private set; }
    public ICollection<ExamQuestion> ExamQuestions { get; private set; } = new List<ExamQuestion>();
    public List<QuestionOption> Options { get; private set; } = new();
    public ICollection<QuestionImage> Images { get; private set; } = new List<QuestionImage>();
    // W15.0: memberships in student-owned custom favorites lists
    public ICollection<FavoriteListItem> FavoriteListItems { get; private set; } = new List<FavoriteListItem>();

    // Factory method
    public static Question Create(
        string text,
        QuestionType type,
        Guid subjectId,
        Guid? lectureId,
        Difficulty difficulty,
        List<string>? tags,
        Guid createdBy)
    {
        if (string.IsNullOrWhiteSpace(text))
            throw new DomainException("Question text is required");

        return new Question
        {
            Text = text,
            Type = type,
            SubjectId = subjectId,
            LectureId = lectureId,
            Difficulty = difficulty,
            Tags = tags ?? new List<string>(),
            Status = ContentStatus.Draft,
            CreatedBy = createdBy
        };
    }

    public void AddOption(string text, bool isCorrect, string letter = "")
    {
        var option = QuestionOption.Create(Id, text, isCorrect, letter, Options.Count);
        Options.Add(option);

        if (isCorrect)
        {
            CorrectAnswer = option.Id.ToString();
        }
    }

    public void SetCorrectAnswer(string answer)
    {
        if (string.IsNullOrWhiteSpace(answer))
            throw new DomainException("A model answer is required");
        CorrectAnswer = answer.Trim();
        UpdatedAt = DateTime.UtcNow;
    }

    public void UpdateExplanation(string explanation)
    {
        if (string.IsNullOrWhiteSpace(explanation))
            throw new BusinessRuleViolationException("الشرح مطلوب"); // W23.2 (A3): Arabic product-consistent domain message, project-standard exception type.
        Explanation = explanation;
        UpdatedAt = DateTime.UtcNow;
    }

    public void SetReference(string? reference)
    {
        if (string.IsNullOrWhiteSpace(reference)) { Reference = null; }
        else { Reference = reference.Trim(); }
        UpdatedAt = DateTime.UtcNow;
    }

    /// <summary>Push 2 / Track 1: sets or clears the curriculum paragraph tag (max 200 chars).</summary>
    public void SetParagraphTag(string? paragraphTag)
    {
        if (string.IsNullOrWhiteSpace(paragraphTag)) { ParagraphTag = null; }
        else { ParagraphTag = paragraphTag.Trim().Length > 200 ? paragraphTag.Trim()[..200] : paragraphTag.Trim(); }
        UpdatedAt = DateTime.UtcNow;
    }

    /// <summary>
    /// PR-4 — replaces the tag list (bulk tagging + editor path). Tags are trimmed,
    /// de-duplicated (ordinal), capped at 20 entries of 50 chars each; empty strings
    /// are dropped. The API remains the validator of record.
    /// </summary>
    public void SetTags(IEnumerable<string>? tags)
    {
        var normalized = (tags ?? Enumerable.Empty<string>())
            .Select(tag => tag.Trim())
            .Where(tag => tag.Length > 0)
            .Distinct(StringComparer.Ordinal)
            .Take(20)
            .ToList();
        foreach (var tag in normalized)
        {
            if (tag.Length > 50)
                throw new DomainException("وسم السؤال لا يمكن أن يتجاوز 50 حرفًا");
        }
        Tags = normalized;
        UpdatedAt = DateTime.UtcNow;
    }

    /// <summary>
    /// Wave 20.5 — stores the Matching (وصل) payload after full invariant validation
    /// (equal counts, bijective pairs — see MatchingPayload.Validate). Only legal on
    /// Matching-type questions; other types keep NULL.
    /// </summary>
    public void SetMatchingPayload(CMS.Domain.ValueObjects.MatchingPayload payload)
    {
        if (Type != QuestionType.Matching)
            throw new DomainException("حمولة الوصل تُخزَّن على أسئلة الوصل فقط");
        payload.Validate();
        MatchingJson = payload.Serialize();
        UpdatedAt = DateTime.UtcNow;
    }

    /// <summary>W20.5 — parses the stored payload; null when the row carries none.</summary>
    public CMS.Domain.ValueObjects.MatchingPayload? GetMatchingPayload() =>
        MatchingJson is null ? null : CMS.Domain.ValueObjects.MatchingPayload.Deserialize(MatchingJson);

    /// <summary>Wave 16.2 (C3-3): sets or clears the exam-course ("دورة") anchor — a nullable
    /// scope annotation, never ownership: clearing it returns the question to bank-wide.</summary>
    public void SetSemesterCourse(Guid? semesterCourseId)
    {
        SemesterCourseId = semesterCourseId;
        UpdatedAt = DateTime.UtcNow;
    }

    public void Publish()
    {
        if (Type == QuestionType.Essay)
        {
            if (string.IsNullOrWhiteSpace(CorrectAnswer))
                throw new BusinessRuleViolationException("Cannot publish essay question without a model answer");
        }
        else if (Type == QuestionType.Matching)
        {
            // W20.5 — matching questions carry their payload instead of options;
            // SetMatchingPayload already validated the invariants at write time,
            // re-validate at the gate (defense against legacy/edited rows).
            var payload = GetMatchingPayload()
                ?? throw new BusinessRuleViolationException("لا يمكن نشر سؤال وصل بلا حمولة مطابقة");
            payload.Validate();
        }
        else if (Type == QuestionType.Ordering)
        {
            // Decision A (2026-12) — the Ordering answer is the AUTHORING SEQUENCE of
            // all options (SortOrder): derivable from the options themselves, so no
            // per-option IsCorrect flag and no CorrectAnswer text are required. The
            // question only needs a sequence worth arranging (>= 2 options).
            if (Options.Count < 2)
                throw new BusinessRuleViolationException("سؤال الترتيب يحتاج خيارين على الأقل لترتيبها");
        }
        else
        {
            if (!Options.Any(o => o.IsCorrect))
                throw new BusinessRuleViolationException("Cannot publish question without a correct answer");
            if (Options.Count < 2)
                throw new BusinessRuleViolationException("Question must have at least 2 options");
        }

        if (string.IsNullOrWhiteSpace(Explanation))
            throw new BusinessRuleViolationException("Cannot publish question without explanation");

        Status = ContentStatus.Published;
        UpdatedAt = DateTime.UtcNow;
    }

    public void Archive()
    {
        Status = ContentStatus.Archived;
        UpdatedAt = DateTime.UtcNow;
    }

    /// <summary>W14.2 C.1: reverts a published question to Draft (editor's "إلغاء النشر").
    /// Only Published rows may be unpublished; anything else keeps its state.</summary>
    public void Unpublish()
    {
        if (Status != ContentStatus.Published)
            throw new BusinessRuleViolationException("يمكن إلغاء نشر الأسئلة المنشورة فقط");
        Status = ContentStatus.Draft;
        UpdatedAt = DateTime.UtcNow;
    }

    /// <summary>W14.2 C.1: sets the curriculum year (null clears it) — replaces the reflection
    /// write previously used by import/create paths.</summary>
    public void SetYear(int? year)
    {
        Year = year;
        UpdatedAt = DateTime.UtcNow;
    }

    public void SoftDelete(Guid deletedBy)
    {
        Status = ContentStatus.Deleted;
        DeletedAt = DateTime.UtcNow;
        DeletedBy = deletedBy;
    }

    public void RecordAttempt(bool isCorrect)
    {
        AttemptsCount++;
        if (isCorrect)
            CorrectAttempts++;
        UpdatedAt = DateTime.UtcNow;
    }

    public void IncrementViews()
    {
        ViewsCount++;
    }

    public void IncrementReports()
    {
        ReportsCount++;
    }

    public double GetCorrectRate()
    {
        return AttemptsCount == 0 ? 0 : (double)CorrectAttempts / AttemptsCount * 100;
    }
}

/// <summary>
/// Question option (answer choice).
/// </summary>
public class QuestionOption : BaseEntity
{
    public Guid QuestionId { get; private set; }
    public string OptionLetter { get; private set; } = string.Empty;
    public string Text { get; private set; } = string.Empty;
    public string? TextHtml { get; private set; }
    public string? ImageUrl { get; private set; }
    public bool IsCorrect { get; private set; }
    public int SortOrder { get; private set; }

    // Navigation
    public Question Question { get; private set; } = null!;

    public static QuestionOption Create(Guid questionId, string text, bool isCorrect, string letter, int sortOrder)
    {
        if (string.IsNullOrWhiteSpace(text))
            throw new DomainException("Option text is required");

        return new QuestionOption
        {
            QuestionId = questionId,
            Text = text,
            IsCorrect = isCorrect,
            OptionLetter = string.IsNullOrEmpty(letter) ? ((char)('A' + sortOrder)).ToString() : letter,
            SortOrder = sortOrder
        };
    }
}

/// <summary>
/// Question image (attached to question text or explanation).
/// </summary>
public class QuestionImage : BaseEntity
{
    public Guid QuestionId { get; private set; }
    public string ImageUrl { get; private set; } = string.Empty;
    public string? AltText { get; private set; }
    public string? Caption { get; private set; }
    public int SortOrder { get; private set; }

    public Question Question { get; private set; } = null!;

    public static QuestionImage Create(Guid questionId, string imageUrl, string? altText = null, int sortOrder = 0)
    {
        return new QuestionImage
        {
            QuestionId = questionId,
            ImageUrl = imageUrl,
            AltText = altText,
            SortOrder = sortOrder
        };
    }
}

/// <summary>
/// Exam entity (collection of questions for a specific year/diet).
/// </summary>
public class Exam : AuditableEntity
{
    public Guid SubjectId { get; private set; }
    public Guid? LectureId { get; private set; }
    public string TitleAr { get; private set; } = string.Empty;
    public string? TitleEn { get; private set; }
    public string Slug { get; private set; } = string.Empty;
    public string? Description { get; private set; }
    public ExamType ExamType { get; private set; }
    /// <summary>
    /// Wave 14.1 (D7): model-paper letter for نموذجي exams (A/B/C) — NULL for normal
    /// exams. Pairs with ExamCourseType.Model bundles; a student picks a letter and
    /// practices/sits that paper's question set.
    /// </summary>
    public char? ModelLetter { get; private set; }
    public int Year { get; private set; }
    public int DurationMinutes { get; private set; } = 60;
    public int TotalQuestions { get; private set; }
    public decimal PassingScore { get; private set; } = 60.0m;
    public int SortOrder { get; private set; }
    public DateTime? AvailableFrom { get; private set; }
    public DateTime? AvailableUntil { get; private set; }
    public int? MaxAttempts { get; private set; }
    public bool ShuffleQuestions { get; private set; } = true;
    public bool ShuffleOptions { get; private set; } = true;
    public bool ShowResultsImmediately { get; private set; } = true;
    public bool AllowReview { get; private set; } = true;
    public bool ShowCorrectAnswers { get; private set; } = true;
    public bool ShowExplanations { get; private set; } = true;
    public ContentStatus Status { get; private set; }

    // Navigation
    public Subject Subject { get; private set; } = null!;
    public Lecture? Lecture { get; private set; }
    // W14.5 (Phase B): the legacy one-to-many Questions collection was removed with
    // Question.ExamId — ExamQuestion is the authoritative composition since W14.2.
    public ICollection<ExamQuestion> ExamQuestions { get; private set; } = new List<ExamQuestion>();
    public ICollection<ExamSession> Sessions { get; private set; } = new List<ExamSession>();

    public static Exam Create(
        Guid subjectId,
        string titleAr,
        string slug,
        int year,
        Guid createdBy,
        ExamType examType = ExamType.Final)
    {
        if (subjectId == Guid.Empty)
            throw new DomainException("Exam subject is required");
        if (string.IsNullOrWhiteSpace(titleAr))
            throw new DomainException("Exam title is required");
        if (string.IsNullOrWhiteSpace(slug))
            throw new DomainException("Exam slug is required");
        if (year < 1)
            throw new DomainException("Exam year must be greater than zero");

        return new Exam
        {
            SubjectId = subjectId,
            TitleAr = titleAr.Trim(),
            Slug = slug.Trim(),
            Year = year,
            ExamType = examType,
            Status = ContentStatus.Draft,
            CreatedBy = createdBy
        };
    }

    public void Configure(
        string titleAr,
        string? titleEn,
        string? description,
        ExamType examType,
        int year,
        Guid? lectureId,
        int durationMinutes,
        decimal passingScore,
        int sortOrder,
        DateTime? availableFrom,
        DateTime? availableUntil,
        int? maxAttempts,
        bool shuffleQuestions,
        bool shuffleOptions,
        bool showResultsImmediately,
        bool allowReview,
        bool showCorrectAnswers,
        bool showExplanations)
    {
        if (string.IsNullOrWhiteSpace(titleAr))
            throw new DomainException("Exam title is required");
        if (year < 1)
            throw new DomainException("Exam year must be greater than zero");
        if (durationMinutes < 1)
            throw new DomainException("Exam duration must be greater than zero");
        if (passingScore is < 0 or > 100)
            throw new DomainException("Passing score must be between 0 and 100");
        if (sortOrder < 0)
            throw new DomainException("Exam sort order cannot be negative");
        if (maxAttempts is < 1)
            throw new DomainException("Maximum attempts must be greater than zero when set");
        if (availableFrom.HasValue && availableUntil.HasValue && availableUntil <= availableFrom)
            throw new DomainException("Exam availability end must be after its start");

        TitleAr = titleAr.Trim();
        TitleEn = string.IsNullOrWhiteSpace(titleEn) ? null : titleEn.Trim();
        Description = string.IsNullOrWhiteSpace(description) ? null : description.Trim();
        ExamType = examType;
        Year = year;
        LectureId = lectureId;
        DurationMinutes = durationMinutes;
        PassingScore = passingScore;
        SortOrder = sortOrder;
        AvailableFrom = availableFrom;
        AvailableUntil = availableUntil;
        MaxAttempts = maxAttempts;
        ShuffleQuestions = shuffleQuestions;
        ShuffleOptions = shuffleOptions;
        ShowResultsImmediately = showResultsImmediately;
        AllowReview = allowReview;
        ShowCorrectAnswers = allowReview && showCorrectAnswers;
        ShowExplanations = allowReview && showExplanations;
        UpdatedAt = DateTime.UtcNow;
    }

    public void SetQuestionCount(int totalQuestions)
    {
        if (totalQuestions < 0)
            throw new DomainException("Exam question count cannot be negative");

        TotalQuestions = totalQuestions;
        UpdatedAt = DateTime.UtcNow;
    }

    public bool IsAvailableAt(DateTime now) =>
        (!AvailableFrom.HasValue || now >= AvailableFrom.Value)
        && (!AvailableUntil.HasValue || now <= AvailableUntil.Value);

    public void Publish()
    {
        Status = ContentStatus.Published;
        UpdatedAt = DateTime.UtcNow;
    }

    public void Update(string titleAr, string? titleEn, string? description, int durationMinutes, decimal passingScore, bool allowReview)
    {
        Configure(
            titleAr, titleEn, description, ExamType, Year, LectureId, durationMinutes,
            passingScore, SortOrder, AvailableFrom, AvailableUntil, MaxAttempts,
            ShuffleQuestions, ShuffleOptions, ShowResultsImmediately, allowReview,
            ShowCorrectAnswers, ShowExplanations);
    }

    public void Archive()
    {
        Status = ContentStatus.Archived;
        UpdatedAt = DateTime.UtcNow;
    }

    /// <summary>PR-5 — restores an archived exam back to Draft. Only Archived rows
    /// qualify (mirror of the academic restore); republish is a separate deliberate
    /// step. Soft-deleted rows are not restorable through this path.</summary>
    public void RestoreFromArchive()
    {
        if (Status != ContentStatus.Archived)
            throw new BusinessRuleViolationException("يمكن استعادة الاختبارات المؤرشفة فقط");
        Status = ContentStatus.Draft;
        UpdatedAt = DateTime.UtcNow;
    }

    /// <summary>W14.2 C.2: reverts a published exam to Draft (editor's "إلغاء النشر").
    /// Existing sessions keep their snapshots (D2) — only new starts are blocked.</summary>
    public void Unpublish()
    {
        if (Status != ContentStatus.Published)
            throw new BusinessRuleViolationException("يمكن إلغاء نشر الاختبارات المنشورة فقط");
        Status = ContentStatus.Draft;
        UpdatedAt = DateTime.UtcNow;
    }

    public void SoftDelete(Guid deletedBy)
    {
        Status = ContentStatus.Deleted;
        DeletedAt = DateTime.UtcNow;
        DeletedBy = deletedBy;
        UpdatedAt = DateTime.UtcNow;
    }
}
