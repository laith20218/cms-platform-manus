using System.Text.Json;
using CMS.Application.Commands.Offline;
using CMS.Application.DTOs.Offline;
using CMS.Application.Handlers.Offline;
using CMS.Application.Interfaces;
using CMS.Domain.Entities;
using CMS.Domain.Enums;
using CMS.Infrastructure.Persistence;
using CMS.Infrastructure.Repositories;
using CMS.Tests.Helpers;
using FluentAssertions;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using Moq;

namespace CMS.Tests.Unit.Handlers;

/// <summary>
/// Offline PRACTICE sync — the owner-mandated ISOLATION contract plus the
/// honest batch semantics:
///   (a) practice writes NEVER create or mutate an ExamSession, an AttemptLog,
///       a Question counter (ViewsCount/AttemptsCount/CorrectAttempts), a
///       Student grade counter (QuestionsAnswered/CorrectAnswers/CurrentStreak),
///       or an ExamSessionQuestion snapshot — measured BEFORE vs AFTER on the
///       real in-memory schema;
///   (b) answers land ONLY in PracticeSession/PracticeAnswer (the online
///       practice tables), graded SERVER-authoritatively per type;
///   (c) idempotency: re-syncing the same answers changes nothing (upserts
///       are stable per (session, question));
///   (d) non-destructive supersede: a stored NEWER answer survives an older
///       offline delivery (ack honest — nothing overwritten);
///   (e) an offline answer NEWER than the stored one REPLACES it (the online
///       "change answer" semantics — retries are legitimate);
///   (f) an expired/rejected/foreign package rejects answers with per-answer
///       reasons, never an aggregate lie;
///   (g) a v2 exam package record is REFUSED through the practice path (the
///       two flows are separate by contract).
/// </summary>
public sealed class OfflinePracticeSyncTests : IDisposable
{
    private readonly ApplicationDbContext _db;
    private readonly OfflinePracticeHandlers _handler;
    private readonly Mock<ISecurityAuditWriter> _audit = new();
    private readonly Guid _packageId = Guid.NewGuid();
    private readonly Student _student;
    private readonly Subject _subject;
    private readonly Admin _admin;
    private readonly Exam _anchorExam;

    public OfflinePracticeSyncTests()
    {
        _db = TestDbHelper.CreateInMemoryContext();
        _student = TestDbHelper.GetTestStudent(_db);
        _subject = TestDbHelper.GetTestSubject(_db);
        _admin = _db.Admins.Single();
        _anchorExam = _db.Exams.Single(); // the seeded published anchor exam
        _handler = BuildHandler(_db, _packageId, _student.Id, contentVersion: 3);
    }

    public void Dispose() => _db.Dispose();

    private OfflinePracticeHandlers BuildHandler(ApplicationDbContext db, Guid packageId, Guid studentId, int contentVersion = 3, TimeSpan? expires = null, OfflinePracticePackageMetadata? metadata = null)
    {
        var now = DateTime.UtcNow;
        var window = expires ?? TimeSpan.FromHours(6);
        var manifest = new OfflinePackageManifest(
            packageId, studentId, "practice-sync-installation", contentVersion, new[] { _subject.Id }, now, now.Add(window), "nonce", "aad", "signature");
        db.OfflinePackageRecords.Add(new OfflinePackageRecord(packageId)
        {
            StudentId = studentId,
            InstallationId = "practice-sync-installation",
            ContentVersion = contentVersion,
            IdempotencyHash = $"practice-sync-{packageId:N}",
            ManifestJson = JsonSerializer.Serialize(manifest),
            CiphertextBase64Url = "ciphertext",
            TagBase64Url = "tag",
            WrappedKeyBase64Url = "wrapped",
            KeyReleaseToken = "release",
            IssuedAt = now,
            ExpiresAt = now.Add(window),
            Status = "active"
        });
        db.SaveChanges();

        var cache = new Mock<ICacheService>();
        cache.Setup(service => service.GetAsync<OfflinePracticePackageMetadata>($"offline:{packageId}", It.IsAny<CancellationToken>()))
            .ReturnsAsync(metadata ?? new OfflinePracticePackageMetadata(
                "practice", packageId, studentId, _subject.Id, _anchorExam.Id,
                _db.Questions.Where(q => q.SubjectId == _subject.Id).Select(q => q.Id).ToList()));
        var configuration = new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["Features:OfflineEnabled"] = "true",
            ["Features:OfflineAesGcmImplemented"] = "true",
            ["Features:OfflineManifestImplemented"] = "true",
            ["Features:OfflineKeyReleaseImplemented"] = "true",
            ["Features:OfflinePackageIssuanceImplemented"] = "true"
        }).Build();
        return new OfflinePracticeHandlers(
            db, new UnitOfWork(db), cache.Object, configuration,
            new Mock<IOfflinePackageLifecycleService>().Object, _audit.Object, new Mock<IPresignedUrlService>().Object);
    }

    /// <summary>Snapshot of every official/grade-bearing surface — measured around the sync.</summary>
    private sealed record GradeSurfaces(
        int ExamSessions, int ExamSessionQuestions, int AttemptLogs,
        long QuestionAttempts, long QuestionCorrect, long QuestionViews,
        int StudentAnswered, int StudentCorrect, int StudentStreak)
    {
        public static GradeSurfaces Of(ApplicationDbContext db, Guid studentId) => new(
            db.ExamSessions.Count(),
            db.ExamSessionQuestions.Count(),
            db.AttemptLogs.Count(),
            db.Questions.Sum(q => (long)q.AttemptsCount),
            db.Questions.Sum(q => (long)q.CorrectAttempts),
            db.Questions.Sum(q => (long)q.ViewsCount),
            db.Students.Single(s => s.Id == studentId).QuestionsAnswered,
            db.Students.Single(s => s.Id == studentId).CorrectAnswers,
            db.Students.Single(s => s.Id == studentId).CurrentStreak);
    }

    [Fact]
    public async Task Sync_Mcq_WritesPracticeOnly_NoOfficialOrGradeWrite()
    {
        var question = _db.Questions.First(q => q.SubjectId == _subject.Id && q.Type == QuestionType.Mcq);
        var correctOptionId = question.Options.Single(o => o.IsCorrect).Id;
        var before = GradeSurfaces.Of(_db, _student.Id);

        var result = await _handler.Handle(new SyncOfflinePracticeCommand(
            _student.Id, _packageId,
            new List<OfflinePracticeAnswerDto> { new(question.Id, correctOptionId.ToString(), DateTime.UtcNow.AddMinutes(-2), 45, "a1:q1") }),
            CancellationToken.None);

        var after = GradeSurfaces.Of(_db, _student.Id);
        after.Should().BeEquivalentTo(before, "a practice sync must never touch any official exam/grade surface");

        result.Accepted.Should().Be(1);
        result.Results.Single().IsCorrect.Should().BeTrue("the server re-grades authoritatively");

        // Landed in the PRACTICE tables: one session (anchored), one answer.
        _db.PracticeSessions.Count().Should().Be(1);
        var session = _db.PracticeSessions.Include(s => s.ExamModel).Single();
        session.StudentId.Should().Be(_student.Id);
        session.ExamModelId.Should().Be(_anchorExam.Id, "the offline practice session anchors exactly like online categorized practice");
        session.Status.Should().Be(PracticeSessionStatus.InProgress, "offline sync never auto-completes a practice session");
        _db.PracticeAnswers.Count().Should().Be(1);
        var stored = _db.PracticeAnswers.Single();
        stored.PracticeSessionId.Should().Be(session.Id);
        stored.QuestionId.Should().Be(question.Id);
        stored.SelectedAnswer.Should().Be(correctOptionId.ToString());
        stored.IsCorrect.Should().BeTrue();
    }

    [Fact]
    public async Task Sync_RejectsQuestionsThatAreNoLongerPracticeEligible()
    {
        var questions = _db.Questions
            .Where(question => question.SubjectId == _subject.Id && question.Status == ContentStatus.Published)
            .Take(2)
            .ToList();
        questions.Should().HaveCount(2);

        typeof(Question).GetProperty("QuestionUsage")!.SetValue(questions[0], QuestionUsage.Exam);
        questions[1].SoftDelete(_admin.Id);
        var answers = questions.Select((question, index) => new OfflinePracticeAnswerDto(
            question.Id,
            question.Options.Single(option => option.IsCorrect).Id.ToString(),
            DateTime.UtcNow.AddMinutes(-1),
            10,
            $"ineligible:{index}")).ToList();

        var result = await _handler.Handle(new SyncOfflinePracticeCommand(_student.Id, _packageId, answers), CancellationToken.None);

        result.Accepted.Should().Be(0);
        result.Rejected.Should().Be(2);
        result.Results.Should().OnlyContain(answer => !answer.Accepted && answer.Reason!.Contains("مؤهلاً للتدريب"));
        _db.PracticeAnswers.Should().BeEmpty("questions removed from the live practice bank must not sync from stale packages");
    }

    [Fact]
    public async Task Sync_IsIdempotent_ResyncSameAnswers_WritesNothingNew()
    {
        var question = _db.Questions.First(q => q.SubjectId == _subject.Id);
        var correctOptionId = question.Options.Single(o => o.IsCorrect).Id;

        await _handler.Handle(new SyncOfflinePracticeCommand(
            _student.Id, _packageId,
            new List<OfflinePracticeAnswerDto> { new(question.Id, correctOptionId.ToString(), DateTime.UtcNow.AddMinutes(-5), 10, "a:q") }),
            CancellationToken.None);
        var first = _db.PracticeAnswers.Count();

        var second = await _handler.Handle(new SyncOfflinePracticeCommand(
            _student.Id, _packageId,
            new List<OfflinePracticeAnswerDto> { new(question.Id, correctOptionId.ToString(), DateTime.UtcNow.AddMinutes(-5), 10, "a:q") }),
            CancellationToken.None);

        _db.PracticeSessions.Count().Should().Be(1, "the same anchored session — never a second one");
        _db.PracticeAnswers.Count().Should().Be(first, "redelivery is idempotent");
        second.Accepted.Should().Be(1);
    }

    [Fact]
    public async Task Sync_OlderOfflineAnswer_Superseded_NothingOverwritten()
    {
        // An ONLINE answer stored 10 minutes ago; the offline delivery claims
        // 30 minutes ago — the stored NEWER answer survives untouched.
        var question = _db.Questions.First(q => q.SubjectId == _subject.Id);
        var correctOptionId = question.Options.Single(o => o.IsCorrect).Id;
        var wrongOptionId = question.Options.First(o => !o.IsCorrect).Id;

        var session = new PracticeSession { StudentId = _student.Id, ExamModelId = _anchorExam.Id };
        _db.PracticeSessions.Add(session);
        _db.SaveChanges();
        var storedAnsweredAt = DateTime.UtcNow.AddMinutes(-10);
        _db.PracticeAnswers.Add(new PracticeAnswer
        {
            PracticeSessionId = session.Id,
            QuestionId = question.Id,
            SelectedAnswer = correctOptionId.ToString(),
            IsCorrect = true,
            AnsweredAt = storedAnsweredAt
        });
        _db.SaveChanges();

        var result = await _handler.Handle(new SyncOfflinePracticeCommand(
            _student.Id, _packageId,
            new List<OfflinePracticeAnswerDto> { new(question.Id, wrongOptionId.ToString(), DateTime.UtcNow.AddMinutes(-30), 5, "offline-old") }),
            CancellationToken.None);

        var stored = _db.PracticeAnswers.Single();
        stored.SelectedAnswer.Should().Be(correctOptionId.ToString(), "the newer stored answer was NOT overwritten by the older offline one");
        stored.IsCorrect.Should().BeTrue();
        result.Results.Single().Accepted.Should().BeTrue();
        result.Results.Single().Reason.Should().Contain("الأحدث", "the ack is honest about the supersede");
        _db.PracticeAnswers.Count().Should().Be(1);
    }

    [Fact]
    public async Task Sync_NewerOfflineAnswer_ReplacesStored_RetrySemantics()
    {
        // The online answer is OLD; the offline retry is NEW — the student's
        // latest intent wins (the online "change answer" semantics).
        var question = _db.Questions.First(q => q.SubjectId == _subject.Id);
        var correctOptionId = question.Options.Single(o => o.IsCorrect).Id;
        var wrongOptionId = question.Options.First(o => !o.IsCorrect).Id;

        var session = new PracticeSession { StudentId = _student.Id, ExamModelId = _anchorExam.Id };
        _db.PracticeSessions.Add(session);
        _db.SaveChanges();
        _db.PracticeAnswers.Add(new PracticeAnswer
        {
            PracticeSessionId = session.Id,
            QuestionId = question.Id,
            SelectedAnswer = wrongOptionId.ToString(),
            IsCorrect = false,
            AnsweredAt = DateTime.UtcNow.AddMinutes(-30)
        });
        _db.SaveChanges();

        var result = await _handler.Handle(new SyncOfflinePracticeCommand(
            _student.Id, _packageId,
            new List<OfflinePracticeAnswerDto> { new(question.Id, correctOptionId.ToString(), DateTime.UtcNow.AddMinutes(-2), 12, "retry-2") }),
            CancellationToken.None);

        var stored = _db.PracticeAnswers.Single();
        stored.SelectedAnswer.Should().Be(correctOptionId.ToString(), "the newer offline retry replaced the stored answer");
        stored.IsCorrect.Should().BeTrue("the server re-graded the new answer");
        result.Results.Single().IsCorrect.Should().BeTrue();
    }

    [Fact]
    public async Task Sync_BatchDuplicate_MirrorsLatestVerdict_OneRow()
    {
        var question = _db.Questions.First(q => q.SubjectId == _subject.Id);
        var correctOptionId = question.Options.Single(o => o.IsCorrect).Id;
        var wrongOptionId = question.Options.First(o => !o.IsCorrect).Id;

        var result = await _handler.Handle(new SyncOfflinePracticeCommand(
            _student.Id, _packageId,
            new List<OfflinePracticeAnswerDto>
            {
                new(question.Id, wrongOptionId.ToString(), DateTime.UtcNow.AddMinutes(-4), 5, "dup:q"),
                new(question.Id, correctOptionId.ToString(), DateTime.UtcNow.AddMinutes(-3), 5, "dup:q")
            }),
            CancellationToken.None);

        _db.PracticeAnswers.Count().Should().Be(1, "A→B latest-wins — one row, graded once with B");
        _db.PracticeAnswers.Single().SelectedAnswer.Should().Be(correctOptionId.ToString());
        result.Results.Should().HaveCount(2, "submission-order acks");
        result.Results[1].IsCorrect.Should().BeTrue();
    }

    [Fact]
    public async Task Sync_Essay_RecordedUngraded_NeverFakeCorrectness()
    {
        var admin = Guid.NewGuid();
        var essay = Question.Create("سؤال مقالي تدريبي", QuestionType.Essay, _subject.Id, null, Difficulty.Hard, new List<string>(), admin);
        _db.Entry(essay).Property(q => q.CorrectAnswer).CurrentValue = "النموذج";
        essay.UpdateExplanation("شرح");
        essay.Publish();
        _db.Questions.Add(essay);
        _db.SaveChanges();

        // A handler whose package metadata INCLUDES the essay (issued with it).
        var essayPackageId = Guid.NewGuid();
        var essayHandler = BuildHandler(_db, essayPackageId, _student.Id, metadata: new OfflinePracticePackageMetadata(
            "practice", essayPackageId, _student.Id, _subject.Id, _anchorExam.Id,
            new List<Guid> { essay.Id }));

        var result = await essayHandler.Handle(new SyncOfflinePracticeCommand(
            _student.Id, essayPackageId,
            new List<OfflinePracticeAnswerDto> { new(essay.Id, "إجابة الطالب المقالية", DateTime.UtcNow.AddMinutes(-1), 90, "essay:1") }),
            CancellationToken.None);

        var stored = _db.PracticeAnswers.Single();
        stored.IsCorrect.Should().BeNull("essay stays ungraded — parity with online practice");
        result.Results.Single().IsCorrect.Should().BeNull();
        result.Results.Single().Accepted.Should().BeTrue();
    }

    [Fact]
    public async Task Sync_ExpiredPackage_RejectsEveryAnswer_PerAnswerReason()
    {
        var expiredPackageId = Guid.NewGuid();
        var expiredHandler = BuildHandler(_db, expiredPackageId, _student.Id, expires: TimeSpan.FromHours(-1));
        var question = _db.Questions.First(q => q.SubjectId == _subject.Id);
        var correctOptionId = question.Options.Single(o => o.IsCorrect).Id;

        var result = await expiredHandler.Handle(new SyncOfflinePracticeCommand(
            _student.Id, expiredPackageId,
            new List<OfflinePracticeAnswerDto> { new(question.Id, correctOptionId.ToString(), DateTime.UtcNow, 5, "x") }),
            CancellationToken.None);

        result.Accepted.Should().Be(0);
        _db.PracticeAnswers.Count().Should().Be(0);
        result.Results.Single().Reason.Should().Contain("صلاحية");
    }

    [Fact]
    public async Task Sync_ForeignPackage_403()
    {
        var question = _db.Questions.First(q => q.SubjectId == _subject.Id);
        var act = () => _handler.Handle(new SyncOfflinePracticeCommand(
            Guid.NewGuid(), _packageId, // a foreign student
            new List<OfflinePracticeAnswerDto> { new(question.Id, "whatever", DateTime.UtcNow, 5, "x") }),
            CancellationToken.None);
        await act.Should().ThrowAsync<CMS.Domain.Exceptions.ForbiddenException>();
        _db.PracticeSessions.Count().Should().Be(0);
    }

    [Fact]
    public async Task Sync_V2ExamPackageThroughPracticePath_Refused()
    {
        var v2PackageId = Guid.NewGuid();
        var v2Handler = BuildHandler(_db, v2PackageId, _student.Id, contentVersion: 2);
        var question = _db.Questions.First(q => q.SubjectId == _subject.Id);
        var act = () => v2Handler.Handle(new SyncOfflinePracticeCommand(
            _student.Id, v2PackageId,
            new List<OfflinePracticeAnswerDto> { new(question.Id, "x", DateTime.UtcNow, 5, "x") }),
            CancellationToken.None);
        await act.Should().ThrowAsync<CMS.Domain.Exceptions.ForbiddenException>()
            .Where(ex => ex.Message.Contains("تدريب"));
    }

    [Fact]
    public async Task Sync_OutOfPackageQuestion_RejectedWithReason()
    {
        var stranger = Question.Create("سؤال مادة أخرى", QuestionType.Mcq, Guid.NewGuid(), null, Difficulty.Easy, new List<string>(), Guid.NewGuid());
        stranger.AddOption("أ", true);
        stranger.AddOption("ب", false);
        stranger.UpdateExplanation("شرح");
        stranger.Publish();
        _db.Questions.Add(stranger);
        _db.SaveChanges();

        var result = await _handler.Handle(new SyncOfflinePracticeCommand(
            _student.Id, _packageId,
            new List<OfflinePracticeAnswerDto> { new(stranger.Id, stranger.Options.Single(o => o.IsCorrect).Id.ToString(), DateTime.UtcNow, 5, "x") }),
            CancellationToken.None);

        result.Accepted.Should().Be(0);
        result.Results.Single().Reason.Should().Contain("الحزمة");
        _db.PracticeAnswers.Count().Should().Be(0);
    }
}
