using CMS.Application.Commands.Exams;
using CMS.Application.Handlers.Exams;
using CMS.Application.Interfaces;
using CMS.Domain.Entities;
using CMS.Domain.Enums;
using CMS.Domain.Exceptions;
using CMS.Infrastructure.Persistence;
using CMS.Infrastructure.Repositories;
using CMS.Tests.Helpers;
using FluentAssertions;
using Microsoft.EntityFrameworkCore;
using Moq;

namespace CMS.Tests.Unit.Handlers;

public class ExamLifecycleHandlerTests
{
    [Fact]
    public async Task Start_Save_Submit_PreservesSnapshotAndCalculatesServerResult()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        using var uow = new UnitOfWork(db);
        var student = TestDbHelper.GetTestStudent(db);
        var exam = await CreatePublishedExamAsync(db);
        var handler = CreateHandler(db, uow);

        var session = await handler.Handle(new StartExamSessionCommand(exam.Id, student.Id, "start-1"), CancellationToken.None);
        var sessionQuestion = session.Questions.Should().ContainSingle().Subject;
        var correctOption = sessionQuestion.Options.Single(option => option.Letter == "B");

        await handler.Handle(new SaveExamAnswerCommand(session.SessionId, student.Id, sessionQuestion.Id, $"[\"{correctOption.Id}\"]", 0, false), CancellationToken.None);
        var result = await handler.Handle(new SubmitExamCommand(session.SessionId, student.Id), CancellationToken.None);

        result.Status.Should().Be(nameof(ExamSessionStatus.Completed));
        result.Score.Should().Be(100);
        result.CorrectAnswers.Should().Be(1);
        result.AnsweredQuestions.Should().Be(1);
        (await db.ExamSessionQuestions.SingleAsync(question => question.ExamSessionId == session.SessionId)).QuestionText.Should().Be(sessionQuestion.Text);
        (await db.ExamSessions.SingleAsync(item => item.Id == session.SessionId)).AnalyticsRecordedAt.Should().NotBeNull();
    }

    [Fact]
    public async Task Start_ReturnsExistingInProgressSession_AndDoesNotDuplicateSnapshot()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        using var uow = new UnitOfWork(db);
        var student = TestDbHelper.GetTestStudent(db);
        var exam = await CreatePublishedExamAsync(db);
        var handler = CreateHandler(db, uow);

        var first = await handler.Handle(new StartExamSessionCommand(exam.Id, student.Id, "one"), CancellationToken.None);
        var retry = await handler.Handle(new StartExamSessionCommand(exam.Id, student.Id, "two"), CancellationToken.None);

        retry.SessionId.Should().Be(first.SessionId);
        (await db.ExamSessions.CountAsync(session => session.StudentId == student.Id && session.ExamId == exam.Id && session.Status == ExamSessionStatus.InProgress)).Should().Be(1);
        (await db.ExamSessionQuestions.CountAsync(question => question.ExamSessionId == first.SessionId)).Should().Be(1);
    }

    [Fact]
    public async Task Cancel_BeforeAnswer_IsUncounted_ButCancelAfterAnswerIsRejected()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        using var uow = new UnitOfWork(db);
        var student = TestDbHelper.GetTestStudent(db);
        var exam = await CreatePublishedExamAsync(db);
        var handler = CreateHandler(db, uow);

        var cancellable = await handler.Handle(new StartExamSessionCommand(exam.Id, student.Id, null), CancellationToken.None);
        await handler.Handle(new CancelExamSessionCommand(cancellable.SessionId, student.Id), CancellationToken.None);
        (await db.ExamSessions.SingleAsync(session => session.Id == cancellable.SessionId)).Status.Should().Be(ExamSessionStatus.Cancelled);

        var next = await handler.Handle(new StartExamSessionCommand(exam.Id, student.Id, null), CancellationToken.None);
        var question = next.Questions.Single();
        await handler.Handle(new SaveExamAnswerCommand(next.SessionId, student.Id, question.Id, $"[\"{question.Options[0].Id}\"]", 0, false), CancellationToken.None);
        var action = () => handler.Handle(new CancelExamSessionCommand(next.SessionId, student.Id), CancellationToken.None);
        await action.Should().ThrowAsync<ConflictException>();
    }

    [Fact]
    public async Task GetResult_WhenSessionExpired_FinalizesAsTimedOut()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        using var uow = new UnitOfWork(db);
        var student = TestDbHelper.GetTestStudent(db);
        var exam = await CreatePublishedExamAsync(db);
        var handler = CreateHandler(db, uow);
        var started = await handler.Handle(new StartExamSessionCommand(exam.Id, student.Id, null), CancellationToken.None);
        var persisted = await db.ExamSessions.SingleAsync(session => session.Id == started.SessionId);
        persisted.ExpiresAt = DateTime.UtcNow.AddSeconds(-1);
        await db.SaveChangesAsync();

        var result = await handler.Handle(new GetExamResultQuery(started.SessionId, student.Id), CancellationToken.None);

        result.Status.Should().Be(nameof(ExamSessionStatus.TimedOut));
        (await db.ExamSessions.SingleAsync(session => session.Id == started.SessionId)).CompletedAt.Should().NotBeNull();
    }

    [Fact]
    public async Task Start_RejectsAttemptWhenMaximumCountedAttemptsReached()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        using var uow = new UnitOfWork(db);
        var student = TestDbHelper.GetTestStudent(db);
        var exam = await CreatePublishedExamAsync(db, maxAttempts: 1);
        db.ExamSessions.Add(new ExamSession
        {
            StudentId = student.Id,
            ExamId = exam.Id,
            StartedAt = DateTime.UtcNow.AddHours(-2),
            ExpiresAt = DateTime.UtcNow.AddHours(-1),
            CompletedAt = DateTime.UtcNow.AddHours(-1),
            DurationMinutesSnapshot = 60,
            PassingScoreSnapshot = 60,
            TotalQuestions = 1,
            Status = ExamSessionStatus.Completed,
            Score = 100,
            Passed = true
        });
        await db.SaveChangesAsync();
        var handler = CreateHandler(db, uow);

        var action = () => handler.Handle(new StartExamSessionCommand(exam.Id, student.Id, null), CancellationToken.None);

        await action.Should().ThrowAsync<ForbiddenException>();
    }

    private static ExamSessionHandlers CreateHandler(ApplicationDbContext db, IUnitOfWork uow)
    {
        var entitlements = new Mock<IEntitlementService>();
        // W14.4: the exam gates moved to the content-agnostic "read" action — any
        // active grant passes (mirrors the R69 courses-catalog gate).
        entitlements.Setup(service => service.CanAccessSubjectAsync(It.IsAny<Guid>(), It.IsAny<Guid>(), It.IsAny<string>(), It.IsAny<CancellationToken>())).ReturnsAsync(true);
        return new ExamSessionHandlers(db, uow, entitlements.Object);
    }

    private static async Task<Exam> CreatePublishedExamAsync(ApplicationDbContext db, int? maxAttempts = null)
    {
        var question = db.Questions.First();
        var admin = db.Admins.First();
        var exam = Exam.Create(question.SubjectId, "اختبار دورة الحياة", $"exam-lifecycle-{Guid.NewGuid():N}", 2026, admin.Id, ExamType.Quiz);
        exam.Configure("اختبار دورة الحياة", null, null, ExamType.Quiz, 2026, null, 30, 60, 0, null, null, maxAttempts, false, false, true, true, true, true);
        exam.SetQuestionCount(1);
        exam.Publish();
        db.Exams.Add(exam);
        db.ExamQuestions.Add(ExamQuestion.Create(exam.Id, question.Id, 0));
        await db.SaveChangesAsync();
        return exam;
    }

    // ------------------------------------------------------------------
    // Decision A (2026-12) — Ordering questions in the exam engine
    // ------------------------------------------------------------------

    private static async Task<(Exam Exam, Question Question)> CreatePublishedOrderingExamAsync(ApplicationDbContext db)
    {
        // A published Ordering question: NO per-option IsCorrect flag — the answer
        // is the authoring sequence (SortOrder) of all options.
        var seeded = db.Questions.First();
        var admin = db.Admins.First();
        var question = Question.Create("رتّب مراحل الانقسام الخلوي", QuestionType.Ordering, seeded.SubjectId, null, Difficulty.Medium, new List<string>(), admin.Id);
        for (var i = 0; i < 5; i++)
            question.AddOption($"مرحلة {i + 1}", false);
        question.UpdateExplanation("شرح الترتيب.");
        question.Publish();
        db.Questions.Add(question);

        var exam = Exam.Create(seeded.SubjectId, "اختبار الترتيب", $"exam-ordering-{Guid.NewGuid():N}", 2026, admin.Id, ExamType.Quiz);
        exam.Configure("اختبار الترتيب", null, null, ExamType.Quiz, 2026, null, 30, 60, 0, null, null, null, false, false, true, true, true, true);
        exam.SetQuestionCount(1);
        exam.Publish();
        db.Exams.Add(exam);
        db.ExamQuestions.Add(ExamQuestion.Create(exam.Id, question.Id, 0));
        await db.SaveChangesAsync();
        return (exam, question);
    }

    private static string SequenceJson(IEnumerable<Guid> ids) =>
        $"[\"{string.Join("\",\"", ids)}\"]";

    [Fact]
    public async Task Ordering_SnapshotPreservesBankOrder_WhileDisplayOrderIsShuffled()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        using var uow = new UnitOfWork(db);
        var student = TestDbHelper.GetTestStudent(db);
        var (exam, question) = await CreatePublishedOrderingExamAsync(db);
        var handler = CreateHandler(db, uow);

        var session = await handler.Handle(new StartExamSessionCommand(exam.Id, student.Id, null), CancellationToken.None);

        // The student-facing DTO lists every option with display-indexed letters.
        var sessionQuestion = session.Questions.Should().ContainSingle().Subject;
        sessionQuestion.Options.Should().HaveCount(5);
        sessionQuestion.Options.Select(option => option.Letter).Should().Equal("A", "B", "C", "D", "E");

        // The snapshot's BankSortOrder preserves the AUTHORING order (the grading
        // key) regardless of the display shuffle — [SortOrder] stays the display index.
        var snapshot = await db.ExamSessionQuestions.AsNoTracking().SingleAsync(item => item.ExamSessionId == session.SessionId);
        var snapshotted = System.Text.Json.JsonSerializer.Deserialize<List<ExamQueryHandlers.SnapshotOption>>(snapshot.OptionsJson, ExamQueryHandlers.SerializerOptions)!;
        snapshotted.Select(option => option.BankSortOrder).OrderBy(value => value).Should().Equal(0, 1, 2, 3, 4);
        var bankOrder = question.Options.OrderBy(option => option.SortOrder).ThenBy(option => option.Id).Select(option => option.Id).ToList();
        snapshotted.OrderBy(option => option.BankSortOrder).ThenBy(option => option.Id).Select(option => option.Id).Should().Equal(bankOrder);
        snapshotted.Select(option => option.SortOrder).Should().Equal(0, 1, 2, 3, 4); // display indexes stay contiguous
    }

    [Fact]
    public async Task Ordering_ExactSequenceGradesCorrect_ReorderedSequenceGradesIncorrect()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        using var uow = new UnitOfWork(db);
        var student = TestDbHelper.GetTestStudent(db);
        var (exam, question) = await CreatePublishedOrderingExamAsync(db);
        var handler = CreateHandler(db, uow);

        var bankOrder = question.Options.OrderBy(option => option.SortOrder).ThenBy(option => option.Id).Select(option => option.Id).ToList();
        var rotated = bankOrder.Skip(1).Append(bankOrder[0]).ToList();

        // The correct arrangement:
        var first = await handler.Handle(new StartExamSessionCommand(exam.Id, student.Id, null), CancellationToken.None);
        var firstQuestion = first.Questions.Should().ContainSingle().Subject;
        await handler.Handle(new SaveExamAnswerCommand(first.SessionId, student.Id, firstQuestion.Id, SequenceJson(bankOrder), 0, false), CancellationToken.None);
        var correctResult = await handler.Handle(new SubmitExamCommand(first.SessionId, student.Id), CancellationToken.None);
        correctResult.Score.Should().Be(100);
        correctResult.CorrectAnswers.Should().Be(1);

        // The SAME items in a DIFFERENT order — Decision A's invariant:
        var second = await handler.Handle(new StartExamSessionCommand(exam.Id, student.Id, null), CancellationToken.None);
        var secondQuestion = second.Questions.Should().ContainSingle().Subject;
        await handler.Handle(new SaveExamAnswerCommand(second.SessionId, student.Id, secondQuestion.Id, SequenceJson(rotated), 0, false), CancellationToken.None);
        var wrongResult = await handler.Handle(new SubmitExamCommand(second.SessionId, student.Id), CancellationToken.None);
        wrongResult.Score.Should().Be(0);
        wrongResult.CorrectAnswers.Should().Be(0);
        wrongResult.AnsweredQuestions.Should().Be(1); // answered, just wrong — never dropped
    }

    [Fact]
    public async Task Ordering_InvalidPermutations_RejectAtSaveTime_WithClearReasons()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        using var uow = new UnitOfWork(db);
        var student = TestDbHelper.GetTestStudent(db);
        var (exam, question) = await CreatePublishedOrderingExamAsync(db);
        var handler = CreateHandler(db, uow);

        var bankOrder = question.Options.OrderBy(option => option.SortOrder).ThenBy(option => option.Id).Select(option => option.Id).ToList();
        var session = await handler.Handle(new StartExamSessionCommand(exam.Id, student.Id, null), CancellationToken.None);
        var sessionQuestion = session.Questions.Should().ContainSingle().Subject;

        // duplicated + missing
        await handler.Invoking(async h => await h.Handle(new SaveExamAnswerCommand(session.SessionId, student.Id, sessionQuestion.Id,
            SequenceJson(bankOrder.SkipLast(1).Append(bankOrder[0])), 0, false), CancellationToken.None))
            .Should().ThrowAsync<DomainException>();
        // missing (partial arrangement)
        await handler.Invoking(async h => await h.Handle(new SaveExamAnswerCommand(session.SessionId, student.Id, sessionQuestion.Id,
            SequenceJson(bankOrder.Take(3)), 0, false), CancellationToken.None))
            .Should().ThrowAsync<DomainException>();
        // unknown element
        await handler.Invoking(async h => await h.Handle(new SaveExamAnswerCommand(session.SessionId, student.Id, sessionQuestion.Id,
            SequenceJson(bankOrder.SkipLast(1).Append(Guid.NewGuid())), 0, false), CancellationToken.None))
            .Should().ThrowAsync<DomainException>();
        // single-option shape (the bank player's legacy single-answer form) rejects too
        await handler.Invoking(async h => await h.Handle(new SaveExamAnswerCommand(session.SessionId, student.Id, sessionQuestion.Id,
            bankOrder[0].ToString(), 0, false), CancellationToken.None))
            .Should().ThrowAsync<DomainException>();
    }

    [Fact]
    public async Task Ordering_CompositionValidation_PassesWithoutIsCorrectFlags()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        using var uow = new UnitOfWork(db);
        var admin = db.Admins.First();
        var (exam, _) = await CreatePublishedOrderingExamAsync(db);
        var handler = CreateHandler(db, uow);

        var validation = await handler.Handle(new GetExamCompositionValidationQuery(exam.Id, admin.Id), CancellationToken.None);
        validation.IsValid.Should().BeTrue();
        validation.Issues.Should().BeEmpty(); // no TYPE_NOT_AUTOGRADABLE, no OPTIONS_INVALID — a 5-option sequence composes
    }

}
