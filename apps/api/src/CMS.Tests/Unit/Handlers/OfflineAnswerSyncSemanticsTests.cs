using System.Text.Json;
using CMS.Application.Commands.Offline;
using CMS.Application.DTOs.Offline;
using CMS.Application.Handlers.Offline;
using CMS.Application.Interfaces;
using CMS.Domain.Entities;
using CMS.Domain.Enums;
using CMS.Domain.Exceptions;
using CMS.Domain.ValueObjects;
using CMS.Infrastructure.Persistence;
using CMS.Infrastructure.Repositories;
using CMS.Tests.Helpers;
using FluentAssertions;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using Moq;

namespace CMS.Tests.Unit.Handlers;

/// <summary>
/// F4 (2026-12) — offline answer sync SEMANTICS + per-answer acknowledgments:
///   (a) A→B latest-wins — the same AttemptKey delivered twice inside ONE
///       request is graded once, with B (the client's final draft);
///   (b) a duplicate delivery of the same AttemptKey ACROSS requests grades
///       ONCE (idempotent redelivery — no duplicate AttemptLog, no double stats);
///   (c) an intentional retake (a NEW AttemptKey) is a NEW attempt identity —
///       never deduplicated against the prior completed attempt;
///   (d) partial acceptance: one valid + one out-of-manifest-scope answer → the
///       valid one accepted + AttemptLog, the out-of-scope one rejected with a
///       localized reason, the response carries BOTH entries in submission order;
///   (e) MultipleSelect grades by exact SET equality (right / subset / superset);
///   (f) Matching grades the bijection server-authoritatively via
///       MatchingPayload.Grade (a fixture mirroring MatchingW205Tests);
///   (g) Essay is recorded but NEVER auto-graded (the D13 practice precedent —
///       it counts toward QuestionsAnswered, never toward CorrectAnswers, and
///       the client's IsCorrect is never trusted);
///   (h) a revoked package rejects ALL answers (the existing 403 posture);
///       an expired one answers every answer with a per-answer rejection;
///   (i) future-dated answers are still rejected per-answer.
/// </summary>
public class OfflineAnswerSyncSemanticsTests : IDisposable
{
    private readonly ApplicationDbContext _db;
    private readonly OfflineHandlers _handler;
    private readonly Mock<ISecurityAuditWriter> _audit = new();
    private readonly Guid _packageId = Guid.NewGuid();
    private readonly Student _student;
    private readonly Subject _subject;
    private readonly Admin _admin;

    public OfflineAnswerSyncSemanticsTests()
    {
        _db = TestDbHelper.CreateInMemoryContext();
        _student = TestDbHelper.GetTestStudent(_db);
        _subject = TestDbHelper.GetTestSubject(_db);
        _admin = _db.Admins.Single();
        _handler = BuildHandler(_db, _packageId, _student.Id, expiresIn: TimeSpan.FromHours(1));
    }

    public void Dispose() => _db.Dispose();

    /// <summary>Seeds an ACTIVE owned package record + manifest and builds the handler (REAL UnitOfWork so per-call persistence is honest).</summary>
    private OfflineHandlers BuildHandler(ApplicationDbContext db, Guid packageId, Guid studentId, TimeSpan? expiresIn = null, TimeSpan? expiresRecordIn = null)
    {
        var now = DateTime.UtcNow;
        var window = expiresIn ?? TimeSpan.FromHours(1);
        var recordWindow = expiresRecordIn ?? window;
        var manifest = new OfflinePackageManifest(
            packageId, studentId, "semantics-installation", 2, new[] { _subject.Id }, now, now.Add(window), "nonce", "aad", "signature");
        db.OfflinePackageRecords.Add(new OfflinePackageRecord(packageId)
        {
            StudentId = studentId,
            InstallationId = "semantics-installation",
            ContentVersion = 2,
            IdempotencyHash = $"semantics-{packageId:N}",
            ManifestJson = JsonSerializer.Serialize(manifest),
            CiphertextBase64Url = "ciphertext",
            TagBase64Url = "tag",
            WrappedKeyBase64Url = "wrapped",
            KeyReleaseToken = "release",
            IssuedAt = now,
            ExpiresAt = now.Add(recordWindow),
            Status = "active"
        });
        db.SaveChanges();

        var cache = new Mock<ICacheService>();
        cache.Setup(service => service.GetAsync<dynamic>($"offline:{packageId}", It.IsAny<CancellationToken>()))
            .Returns(Task.FromResult<dynamic>(new { Exists = true }));
        cache.Setup(service => service.GetAsync<Dictionary<Guid, string>>($"offline:{packageId}:answers", It.IsAny<CancellationToken>()))
            .ReturnsAsync(new Dictionary<Guid, string>());
        var configuration = new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["Features:OfflineEnabled"] = "true",
            ["Features:OfflineAesGcmImplemented"] = "true",
            ["Features:OfflineManifestImplemented"] = "true",
            ["Features:OfflineKeyReleaseImplemented"] = "true",
            ["Features:OfflinePackageIssuanceImplemented"] = "true"
        }).Build();
        return new OfflineHandlers(db, new UnitOfWork(db), cache.Object, configuration, new Mock<IOfflinePackageLifecycleService>().Object, _audit.Object, new Mock<IPresignedUrlService>().Object);
    }

    private Question AddQuestion(QuestionType type, Action<Question>? configure = null)
    {
        var question = Question.Create($"سؤال {type}", type, _subject.Id, null, Difficulty.Easy, new List<string>(), _admin.Id);
        configure?.Invoke(question);
        question.UpdateExplanation("شرح الاختبار.");
        question.Publish();
        _db.Questions.Add(question);
        _db.SaveChanges();
        return question;
    }

    private static void CorrectTwoOptions(Question q)
    {
        q.AddOption("صحيح أ", true);
        q.AddOption("صحيح ب", true);
        q.AddOption("خطأ ج", false);
    }

    private static OfflineAnswerDto Single(Question question, string optionId, string attemptKey, DateTime? answeredAt = null) =>
        new(question.Id, optionId, 10, answeredAt ?? DateTime.UtcNow.AddSeconds(-30), false, attemptKey);

    private Task<SyncResultDto> Sync(params OfflineAnswerDto[] answers) =>
        _handler.Handle(new SyncOfflineAnswersCommand(_student.Id, _packageId, null, answers.ToList()), CancellationToken.None);

    // ------------------------------------------------------------------
    // (a) — A→B latest-wins inside ONE request
    // ------------------------------------------------------------------

    [Fact]
    public async Task ArrowToB_SameAttemptKeyTwiceInOneRequest_GradedOnceBWins()
    {
        var question = TestDbHelper.GetTestQuestion(_db);
        var correct = question.Options.Single(o => o.IsCorrect).Id.ToString();
        var wrong = question.Options.First(o => !o.IsCorrect).Id.ToString();
        var key = $"{Guid.NewGuid()}:{question.Id}";

        // A (wrong) then B (right), SAME attempt key, ONE request: the attempt
        // is graded exactly once — with B, the client's final draft.
        var result = await Sync(Single(question, wrong, key), Single(question, correct, key));

        result.SuccessCount.Should().Be(2); // both deliveries ack the SAME accepted attempt
        result.FailedCount.Should().Be(0);
        result.AnswerResults.Should().HaveCount(2).And.OnlyContain(entry => entry.Accepted);
        var log = _db.AttemptLogs.AsNoTracking().Single(log => log.QuestionId == question.Id);
        log.SelectedAnswer.Should().Be(correct); // B wins
        log.SelectedAnswer.Should().NotBe(wrong);
        log.IsCorrect.Should().BeTrue();
        log.AttemptKey.Should().Be(key);
        log.AttemptNumber.Should().Be(1);
        // Graded once — the stats never double-count the redelivery.
        var studentAfter = _db.Students.AsNoTracking().Single(s => s.Id == _student.Id);
        studentAfter.QuestionsAnswered.Should().Be(1);
        studentAfter.CorrectAnswers.Should().Be(1);
    }

    [Fact]
    public async Task ArrowToB_LatestDraftWins_EvenWhenTheEarlierDraftWasCorrect()
    {
        var question = TestDbHelper.GetTestQuestion(_db);
        var correct = question.Options.Single(o => o.IsCorrect).Id.ToString();
        var wrong = question.Options.First(o => !o.IsCorrect).Id.ToString();
        var key = $"{Guid.NewGuid()}:{question.Id}";

        // A (right) then B (wrong), SAME key: LATEST wins — never "best wins".
        var result = await Sync(Single(question, correct, key), Single(question, wrong, key));

        result.SuccessCount.Should().Be(2);
        var log = _db.AttemptLogs.AsNoTracking().Single(log => log.QuestionId == question.Id);
        log.SelectedAnswer.Should().Be(wrong); // B wins
        log.IsCorrect.Should().BeFalse();
        _db.AttemptLogs.AsNoTracking().Count(log => log.QuestionId == question.Id).Should().Be(1);
    }

    [Fact]
    public async Task EditBeforeSync_OnlyTheFinalDraftBDelivered_GradesOnceWithB()
    {
        var question = TestDbHelper.GetTestQuestion(_db);
        var correct = question.Options.Single(o => o.IsCorrect).Id.ToString();
        var key = $"{Guid.NewGuid()}:{question.Id}";

        // The client edited A→B BEFORE sync: only the final draft B is delivered —
        // the server grades exactly once, with B.
        var result = await Sync(Single(question, correct, key));

        result.SuccessCount.Should().Be(1);
        result.FailedCount.Should().Be(0);
        var log = _db.AttemptLogs.AsNoTracking().Single(log => log.QuestionId == question.Id);
        log.SelectedAnswer.Should().Be(correct);
        log.IsCorrect.Should().BeTrue();
        log.AttemptKey.Should().Be(key);
    }

    [Fact]
    public async Task DuplicateAttemptKeyInsideOneBatch_AcksBothWithoutADuplicateLog()
    {
        var question = TestDbHelper.GetTestQuestion(_db);
        var correct = question.Options.Single(o => o.IsCorrect).Id.ToString();
        var key = $"{Guid.NewGuid()}:{question.Id}";

        var result = await Sync(Single(question, correct, key), Single(question, correct, key));

        result.SuccessCount.Should().Be(2);
        result.AnswerResults.Should().HaveCount(2).And.OnlyContain(entry => entry.Accepted);
        _db.AttemptLogs.AsNoTracking().Count(log => log.QuestionId == question.Id).Should().Be(1);
    }

    // ------------------------------------------------------------------
    // (b) — idempotent redelivery ACROSS requests
    // ------------------------------------------------------------------

    [Fact]
    public async Task DuplicateDeliveryAcrossRequests_OneAttemptLogOnly()
    {
        var question = TestDbHelper.GetTestQuestion(_db);
        var correct = question.Options.Single(o => o.IsCorrect).Id.ToString();
        var key = $"{Guid.NewGuid()}:{question.Id}";
        var answer = Single(question, correct, key);

        var first = await Sync(answer);
        var redelivery = await Sync(answer);

        first.SuccessCount.Should().Be(1);
        redelivery.SuccessCount.Should().Be(1);
        redelivery.FailedCount.Should().Be(0);
        redelivery.AnswerResults.Should().ContainSingle().Which.Accepted.Should().BeTrue();
        _db.AttemptLogs.AsNoTracking().Count(log => log.QuestionId == question.Id).Should().Be(1);
        // Idempotent redelivery must not double-count the student's stats either.
        var studentAfter = _db.Students.AsNoTracking().Single(s => s.Id == _student.Id);
        studentAfter.CorrectAnswers.Should().Be(1);
        studentAfter.QuestionsAnswered.Should().Be(1);
    }

    [Fact]
    public async Task RedeliveredAttemptKeyWithADifferentPayload_KeepsTheFirstGrade_SameAttempt()
    {
        var question = TestDbHelper.GetTestQuestion(_db);
        var correct = question.Options.Single(o => o.IsCorrect).Id.ToString();
        var wrong = question.Options.First(o => !o.IsCorrect).Id.ToString();
        var key = $"{Guid.NewGuid()}:{question.Id}";

        await Sync(Single(question, wrong, key));
        var redelivered = await Sync(Single(question, correct, key));

        // A repeated AttemptKey is the SAME attempt — a redelivery (even of a
        // stale draft) acks without a second log or re-grading.
        redelivered.SuccessCount.Should().Be(1);
        var logs = _db.AttemptLogs.AsNoTracking().Where(log => log.QuestionId == question.Id).ToList();
        logs.Should().ContainSingle();
        logs[0].SelectedAnswer.Should().Be(wrong);
        logs[0].IsCorrect.Should().BeFalse();
    }

    // ------------------------------------------------------------------
    // (c) — intentional retake = NEW attempt identity
    // ------------------------------------------------------------------

    [Fact]
    public async Task IntentionalRetake_NewAttemptKey_CreatesASecondAttempt()
    {
        var question = TestDbHelper.GetTestQuestion(_db);
        var correct = question.Options.Single(o => o.IsCorrect).Id.ToString();
        var firstKey = $"{Guid.NewGuid()}:{question.Id}";
        var retakeKey = $"{Guid.NewGuid()}:{question.Id}";

        await Sync(Single(question, correct, firstKey));
        var retake = await Sync(Single(question, correct, retakeKey));

        retake.SuccessCount.Should().Be(1);
        var logs = _db.AttemptLogs.AsNoTracking().Where(log => log.QuestionId == question.Id).OrderBy(log => log.AttemptNumber).ToList();
        logs.Should().HaveCount(2);
        logs[0].AttemptNumber.Should().Be(1);
        logs[0].IsFirstAttempt.Should().BeTrue();
        logs[1].AttemptNumber.Should().Be(2);
        logs[1].IsFirstAttempt.Should().BeFalse();
        logs[1].AttemptKey.Should().Be(retakeKey);
    }

    // ------------------------------------------------------------------
    // (d) — partial acceptance keeps both per-answer entries
    // ------------------------------------------------------------------

    [Fact]
    public async Task PartialAcceptance_ValidAcceptedOutOfScopeRejectedWithReason()
    {
        var question = TestDbHelper.GetTestQuestion(_db);
        var correct = question.Options.Single(o => o.IsCorrect).Id.ToString();
        var outside = Question.Create("خارج النطاق", QuestionType.Mcq, Guid.NewGuid(), null, Difficulty.Easy, new List<string>(), _admin.Id);
        outside.AddOption("خيار صحيح", true);
        outside.AddOption("خيار خطأ", false);
        outside.UpdateExplanation("خارج.");
        outside.Publish();
        _db.Questions.Add(outside);
        await _db.SaveChangesAsync();

        var result = await Sync(
            Single(question, correct, $"{Guid.NewGuid()}:{question.Id}"),
            Single(outside, outside.Options.Single(o => o.IsCorrect).Id.ToString(), $"{Guid.NewGuid()}:{outside.Id}"));

        result.SuccessCount.Should().Be(1);
        result.FailedCount.Should().Be(1);
        result.AnswerResults.Should().HaveCount(2);
        // Submission order is preserved — the client maps acks back by position.
        result.AnswerResults![0].QuestionId.Should().Be(question.Id);
        result.AnswerResults[0].Accepted.Should().BeTrue();
        result.AnswerResults[0].Reason.Should().BeNull();
        result.AnswerResults[1].QuestionId.Should().Be(outside.Id);
        result.AnswerResults[1].Accepted.Should().BeFalse();
        result.AnswerResults[1].Reason.Should().NotBeNullOrWhiteSpace();
        // Only the ACCEPTED answer persists; the rejection committed with it.
        _db.AttemptLogs.AsNoTracking().Count().Should().Be(1);
        (await _db.AttemptLogs.AsNoTracking().AnyAsync(log => log.QuestionId == outside.Id)).Should().BeFalse();
    }

    // ------------------------------------------------------------------
    // (e) — MultipleSelect exact SET equality (right / subset / superset)
    // ------------------------------------------------------------------

    [Fact]
    public async Task MultipleSelect_SetVerdicts_ExactRight_SubsetAndSupersetWrong()
    {
        var question = AddQuestion(QuestionType.MultipleSelect, CorrectTwoOptions);
        var options = question.Options.OrderBy(o => o.SortOrder).ToList();
        var correctIds = options.Where(o => o.IsCorrect).Select(o => o.Id.ToString()).ToList();
        var keyRight = $"{Guid.NewGuid()}:{question.Id}";
        var keyPartial = $"{Guid.NewGuid()}:{question.Id}";
        var keyWrong = $"{Guid.NewGuid()}:{question.Id}";
        var keyOutOfOrder = $"{Guid.NewGuid()}:{question.Id}";

        await Sync(new OfflineAnswerDto(question.Id, "", 10, DateTime.UtcNow.AddSeconds(-30), false, keyRight, correctIds));
        await Sync(new OfflineAnswerDto(question.Id, "", 10, DateTime.UtcNow.AddSeconds(-30), false, keyOutOfOrder, correctIds.AsEnumerable().Reverse().ToList()));
        await Sync(new OfflineAnswerDto(question.Id, "", 10, DateTime.UtcNow.AddSeconds(-30), false, keyPartial, correctIds.Take(1).ToList()));
        await Sync(new OfflineAnswerDto(question.Id, "", 10, DateTime.UtcNow.AddSeconds(-30), false, keyWrong, correctIds.Append(options[2].Id.ToString()).ToList()));

        var verdicts = _db.AttemptLogs.AsNoTracking().Where(log => log.QuestionId == question.Id).ToDictionary(log => log.AttemptKey, log => log.IsCorrect);
        verdicts[keyRight].Should().BeTrue();
        verdicts[keyOutOfOrder].Should().BeTrue(); // set semantics — order never matters
        verdicts[keyPartial].Should().BeFalse(); // a partial set is NOT the correct set
        verdicts[keyWrong].Should().BeFalse(); // a superset is NOT the correct set
    }

    [Fact]
    public async Task MultipleSelect_SingleOptionShape_IsRejectedWithAPerAnswerReason()
    {
        var question = AddQuestion(QuestionType.MultipleSelect, CorrectTwoOptions);
        var first = question.Options.First().Id.ToString();

        var result = await Sync(new OfflineAnswerDto(question.Id, first, 10, DateTime.UtcNow.AddSeconds(-30), false, $"{Guid.NewGuid()}:{question.Id}"));

        result.SuccessCount.Should().Be(0);
        result.FailedCount.Should().Be(1);
        result.AnswerResults!.Single().Accepted.Should().BeFalse();
        result.AnswerResults.Single().Reason.Should().NotBeNullOrWhiteSpace();
        _db.AttemptLogs.AsNoTracking().Count(log => log.QuestionId == question.Id).Should().Be(0);
    }

    [Fact]
    public async Task AnswerWithNoShapeOrMultipleShapes_IsRejected()
    {
        var question = TestDbHelper.GetTestQuestion(_db);
        var correct = question.Options.Single(o => o.IsCorrect).Id.ToString();

        var noShape = await Sync(new OfflineAnswerDto(question.Id, " ", 10, DateTime.UtcNow.AddSeconds(-30), false, $"{Guid.NewGuid()}:{question.Id}"));
        var twoShapes = await Sync(new OfflineAnswerDto(question.Id, correct, 10, DateTime.UtcNow.AddSeconds(-30), false, $"{Guid.NewGuid()}:{question.Id}", new List<string> { correct }));

        noShape.FailedCount.Should().Be(1);
        noShape.AnswerResults!.Single().Accepted.Should().BeFalse();
        twoShapes.FailedCount.Should().Be(1);
        twoShapes.AnswerResults!.Single().Accepted.Should().BeFalse();
        _db.AttemptLogs.AsNoTracking().Count().Should().Be(0);
    }

    // ------------------------------------------------------------------
    // (f) — Matching bijection grading (server-authoritative)
    // ------------------------------------------------------------------

    [Fact]
    public async Task Matching_BijectionGradedByPayload()
    {
        var (question, prompts, targets) = AddMatchingQuestion();
        var keyCorrect = $"{Guid.NewGuid()}:{question.Id}";
        var keySwapped = $"{Guid.NewGuid()}:{question.Id}";
        var correctPairs = prompts.Zip(targets).Select(pair => new OfflineMatchingPairDto(pair.First.Id, pair.Second.Id)).ToList();
        var swappedPairs = new List<OfflineMatchingPairDto>
        {
            new(prompts[0].Id, targets[1].Id),
            new(prompts[1].Id, targets[0].Id),
        };

        await Sync(new OfflineAnswerDto(question.Id, "", 10, DateTime.UtcNow.AddSeconds(-30), false, keyCorrect, null, correctPairs));
        await Sync(new OfflineAnswerDto(question.Id, "", 10, DateTime.UtcNow.AddSeconds(-30), false, keySwapped, null, swappedPairs));

        var verdicts = _db.AttemptLogs.AsNoTracking().Where(log => log.QuestionId == question.Id).ToDictionary(log => log.AttemptKey, log => log.IsCorrect);
        verdicts[keyCorrect].Should().BeTrue();
        verdicts[keySwapped].Should().BeFalse();
    }

    [Fact]
    public async Task Matching_OneWrongPair_GradesIncorrectAllOrNothing()
    {
        var (question, prompts, targets) = AddMatchingQuestion();
        var key = $"{Guid.NewGuid()}:{question.Id}";
        var oneWrong = new List<OfflineMatchingPairDto>
        {
            new(prompts[0].Id, targets[0].Id),
            new(prompts[1].Id, targets[0].Id), // target reused — not the bijection
        };

        await Sync(new OfflineAnswerDto(question.Id, "", 10, DateTime.UtcNow.AddSeconds(-30), false, key, null, oneWrong));

        _db.AttemptLogs.AsNoTracking().Single(log => log.QuestionId == question.Id).IsCorrect.Should().BeFalse();
    }

    [Fact]
    public async Task Matching_OutOfScopePairIds_AreRejectedWithAPerAnswerReason()
    {
        var (question, prompts, _) = AddMatchingQuestion();
        var foreignPairs = new List<OfflineMatchingPairDto> { new(prompts[0].Id, Guid.NewGuid()) };

        var result = await Sync(new OfflineAnswerDto(question.Id, "", 10, DateTime.UtcNow.AddSeconds(-30), false, $"{Guid.NewGuid()}:{question.Id}", null, foreignPairs));

        result.SuccessCount.Should().Be(0);
        result.AnswerResults!.Single().Accepted.Should().BeFalse();
        result.AnswerResults.Single().Reason.Should().NotBeNullOrWhiteSpace();
        _db.AttemptLogs.AsNoTracking().Count(log => log.QuestionId == question.Id).Should().Be(0);
    }

    // ------------------------------------------------------------------
    // (g) — Essay recorded, never graded
    // ------------------------------------------------------------------

    [Fact]
    public async Task Essay_IsRecordedNotGraded_CountsAsAnsweredNeverCorrect()
    {
        var question = AddEssayQuestion();
        var text = "ارتفاع الضغط الشعري الرئوي يدفع السوائل نحو الحيز البيني.";
        var statsBefore = _db.Students.AsNoTracking().Single(s => s.Id == _student.Id);

        var result = await Sync(new OfflineAnswerDto(question.Id, "", 10, DateTime.UtcNow.AddSeconds(-30), false, $"{Guid.NewGuid()}:{question.Id}", null, null, text));

        result.SuccessCount.Should().Be(1);
        result.FailedCount.Should().Be(0);
        result.AnswerResults!.Single().Accepted.Should().BeTrue();
        var log = _db.AttemptLogs.AsNoTracking().Single(l => l.QuestionId == question.Id);
        log.SelectedAnswer.Should().Be(text);
        log.GradedAt.Should().BeNull(); // recorded-but-ungraded — never a faked correctness
        // The essay counts toward QuestionsAnswered, never toward CorrectAnswers —
        // and the client-reported IsCorrect was never trusted for the verdict.
        var statsAfter = _db.Students.AsNoTracking().Single(s => s.Id == _student.Id);
        statsAfter.QuestionsAnswered.Should().Be(statsBefore.QuestionsAnswered + 1);
        statsAfter.CorrectAnswers.Should().Be(statsBefore.CorrectAnswers);
        result.UpdatedStats!.QuestionsAnswered.Should().Be(statsBefore.QuestionsAnswered + 1);
        result.UpdatedStats.CorrectAnswers.Should().Be(statsBefore.CorrectAnswers);
    }

    [Fact]
    public async Task Essay_OverTheLengthCap_IsRejected()
    {
        var question = AddEssayQuestion();

        var result = await Sync(new OfflineAnswerDto(question.Id, "", 10, DateTime.UtcNow.AddSeconds(-30), false, $"{Guid.NewGuid()}:{question.Id}", null, null, new string('أ', OfflineHandlers.MaxEssayTextLength + 1)));

        result.FailedCount.Should().Be(1);
        result.AnswerResults!.Single().Accepted.Should().BeFalse();
        _db.AttemptLogs.AsNoTracking().Count(log => log.QuestionId == question.Id).Should().Be(0);
    }

    // ------------------------------------------------------------------
    // (h) — revoked package → ALL answers rejected (403 posture);
    //       expired package → per-answer rejections
    // ------------------------------------------------------------------

    [Fact]
    public async Task RevokedPackage_AllAnswersRejected_NothingPersisted()
    {
        var question = TestDbHelper.GetTestQuestion(_db);
        var correct = question.Options.Single(o => o.IsCorrect).Id.ToString();
        var revokedPackage = Guid.NewGuid();
        using var revokedDb = TestDbHelper.CreateInMemoryContext();
        var revokedStudent = TestDbHelper.GetTestStudent(revokedDb);
        var handler = BuildHandler(revokedDb, revokedPackage, revokedStudent.Id);
        var record = revokedDb.OfflinePackageRecords.Single(p => p.Id == revokedPackage);
        record.Status = "revoked";
        record.RevokedAt = DateTime.UtcNow;
        revokedDb.SaveChanges();

        var action = () => handler.Handle(new SyncOfflineAnswersCommand(
            revokedStudent.Id, revokedPackage, null,
            new List<OfflineAnswerDto>
            {
                Single(question, correct, $"{Guid.NewGuid()}:{question.Id}"),
                Single(question, correct, $"{Guid.NewGuid()}:{question.Id}")
            }), CancellationToken.None);

        await action.Should().ThrowAsync<ForbiddenException>();
        revokedDb.AttemptLogs.AsNoTracking().Count().Should().Be(0);
    }

    [Fact]
    public async Task ExpiredPackage_RejectsEveryAnswerPerAnswer_Without403()
    {
        var question = TestDbHelper.GetTestQuestion(_db);
        var correct = question.Options.Single(o => o.IsCorrect).Id.ToString();
        var expiredPackage = Guid.NewGuid();
        using var expiredDb = TestDbHelper.CreateInMemoryContext();
        var expiredStudent = TestDbHelper.GetTestStudent(expiredDb);
        var handler = BuildHandler(expiredDb, expiredPackage, expiredStudent.Id, expiresRecordIn: TimeSpan.FromHours(-1));

        var result = await handler.Handle(new SyncOfflineAnswersCommand(
            expiredStudent.Id, expiredPackage, null,
            new List<OfflineAnswerDto>
            {
                Single(question, correct, $"{Guid.NewGuid()}:{question.Id}"),
                Single(question, correct, $"{Guid.NewGuid()}:{question.Id}")
            }), CancellationToken.None);

        result.SuccessCount.Should().Be(0);
        result.FailedCount.Should().Be(2);
        result.AnswerResults.Should().HaveCount(2).And.OnlyContain(entry => !entry.Accepted);
        result.AnswerResults![0].Reason.Should().Contain("انتهت صلاحية الحزمة");
        expiredDb.AttemptLogs.AsNoTracking().Count().Should().Be(0);
        _audit.Verify(writer => writer.LogSecurityEventAsync(
            expiredStudent.Id, null, SecurityEventType.OfflineSyncRejected, SecuritySeverity.Warning,
            It.IsAny<string>(), It.IsAny<string?>(), It.IsAny<string?>(), It.IsAny<string?>(), It.IsAny<CancellationToken>()), Times.AtLeastOnce);
    }

    // ------------------------------------------------------------------
    // (i) — future-dated answers still rejected per-answer
    // ------------------------------------------------------------------

    [Fact]
    public async Task FutureDatedAnswer_IsStillRejectedPerAnswer()
    {
        var question = TestDbHelper.GetTestQuestion(_db);
        var correct = question.Options.Single(o => o.IsCorrect).Id.ToString();

        var result = await Sync(Single(question, correct, $"{Guid.NewGuid()}:{question.Id}", DateTime.UtcNow.AddMinutes(30)));

        result.SuccessCount.Should().Be(0);
        result.FailedCount.Should().Be(1);
        result.AnswerResults!.Single().Accepted.Should().BeFalse();
        result.AnswerResults.Single().Reason.Should().NotBeNullOrWhiteSpace();
        _db.AttemptLogs.AsNoTracking().Count().Should().Be(0);
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private Question AddEssayQuestion(string modelAnswer = "نموذج الإجابة التحريرية")
    {
        return AddQuestion(QuestionType.Essay, q =>
        {
            q.SetCorrectAnswer(modelAnswer);
        });
    }

    /// <summary>A Matching payload fixture mirroring MatchingW205Tests (muscles ↔ nerves).</summary>
    private (Question Question, List<MatchingItem> Prompts, List<MatchingItem> Targets) AddMatchingQuestion()
    {
        var prompts = new List<MatchingItem>
        {
            new(Guid.NewGuid(), "العضلة الدائرية للعين", 0),
            new(Guid.NewGuid(), "العضلة الهرمية", 1),
        };
        var targets = new List<MatchingItem>
        {
            new(Guid.NewGuid(), "عصب الوجه", 0),
            new(Guid.NewGuid(), "عصب مثلث التوائم", 1),
        };
        var payload = new MatchingPayload
        {
            Prompts = prompts,
            Targets = targets,
            Pairs = prompts.Zip(targets).Select(pair => new MatchingPair(pair.First.Id, pair.Second.Id)).ToList(),
        };
        payload.Validate();
        var question = AddQuestion(QuestionType.Matching, q =>
        {
            q.SetMatchingPayload(payload);
        });
        return (question, prompts, targets);
    }

    // ------------------------------------------------------------------
    // Decision A (2026-12) — Ordering: the student's selected SEQUENCE is
    // the answer; the same items in a different order grade differently.
    // ------------------------------------------------------------------

    private Question AddOrderingQuestion(int optionCount = 4)
    {
        // Ordering rows carry NO per-option IsCorrect flag — the expected answer
        // is the authoring order of ALL options (SortOrder, assigned sequentially
        // by AddOption).
        return AddQuestion(QuestionType.Ordering, q =>
        {
            for (var i = 0; i < optionCount; i++)
                q.AddOption($"خطوة {i + 1}", false);
        });
    }

    private static OfflineAnswerDto Ordered(Question question, IEnumerable<string> orderedIds, string attemptKey, DateTime? answeredAt = null) =>
        new(question.Id, "", 10, answeredAt ?? DateTime.UtcNow.AddSeconds(-30), false, attemptKey, OrderedOptionIds: orderedIds.ToList());

    [Fact]
    public async Task Ordering_ExactSequence_Accepted_GradedCorrect_PersistedInSubmittedOrder()
    {
        var question = AddOrderingQuestion();
        var bankOrder = question.Options.OrderBy(o => o.SortOrder).ThenBy(o => o.Id).Select(o => o.Id.ToString()).ToList();
        var key = $"{Guid.NewGuid()}:{question.Id}";

        var result = await Sync(Ordered(question, bankOrder, key));

        result.SuccessCount.Should().Be(1);
        result.FailedCount.Should().Be(0);
        result.AnswerResults.Should().ContainSingle().Which.Accepted.Should().BeTrue();
        var log = _db.AttemptLogs.AsNoTracking().Single(log => log.QuestionId == question.Id);
        log.IsCorrect.Should().BeTrue();
        log.AttemptKey.Should().Be(key);
        // The stored answer is the SUBMITTED sequence, verbatim.
        System.Text.Json.JsonSerializer.Deserialize<List<string>>(log.SelectedAnswer).Should().Equal(bankOrder);
    }

    [Fact]
    public async Task Ordering_SameItemsDifferentOrder_AcceptedButGradedIncorrect()
    {
        var question = AddOrderingQuestion();
        var bankOrder = question.Options.OrderBy(o => o.SortOrder).ThenBy(o => o.Id).Select(o => o.Id.ToString()).ToList();
        var rotated = bankOrder.Skip(1).Append(bankOrder[0]).ToList(); // same items, different order
        var key = $"{Guid.NewGuid()}:{question.Id}";

        var result = await Sync(Ordered(question, rotated, key));

        result.SuccessCount.Should().Be(1); // accepted — a valid arrangement is graded, never dropped
        result.AnswerResults.Should().ContainSingle().Which.Accepted.Should().BeTrue();
        var log = _db.AttemptLogs.AsNoTracking().Single(log => log.QuestionId == question.Id);
        log.IsCorrect.Should().BeFalse(); // Decision A: the different order grades differently
        System.Text.Json.JsonSerializer.Deserialize<List<string>>(log.SelectedAnswer).Should().Equal(rotated);
    }

    [Fact]
    public async Task Ordering_InvalidPermutations_RejectedWithPerAnswerReasons()
    {
        var question = AddOrderingQuestion();
        var bankOrder = question.Options.OrderBy(o => o.SortOrder).ThenBy(o => o.Id).Select(o => o.Id.ToString()).ToList();
        var duplicate = bankOrder.SkipLast(1).Append(bankOrder[0]).ToList(); // one id twice, one missing
        var missing = bankOrder.Take(bankOrder.Count - 1).ToList(); // partial arrangement
        var unknown = bankOrder.SkipLast(1).Append(Guid.NewGuid().ToString()).ToList(); // foreign id

        var duplicated = await Sync(Ordered(question, duplicate, $"{Guid.NewGuid()}:{question.Id}"));
        var partial = await Sync(Ordered(question, missing, $"{Guid.NewGuid()}:{question.Id}"));
        var foreign = await Sync(Ordered(question, unknown, $"{Guid.NewGuid()}:{question.Id}"));

        foreach (var result in new[] { duplicated, partial, foreign })
        {
            result.SuccessCount.Should().Be(0);
            result.FailedCount.Should().Be(1);
            result.AnswerResults.Should().ContainSingle().Which.Accepted.Should().BeFalse();
        }
        _db.AttemptLogs.AsNoTracking().Count(log => log.QuestionId == question.Id).Should().Be(0); // nothing persisted
    }

    [Fact]
    public async Task Ordering_LegacySetShape_RejectedWithUpgradeHint_NeverReinterpreted()
    {
        var question = AddOrderingQuestion();
        var bankOrder = question.Options.OrderBy(o => o.SortOrder).ThenBy(o => o.Id).Select(o => o.Id.ToString()).ToList();

        // A pre-Decision-A client captured Ordering as an unordered checkbox SET.
        var result = await Sync(new OfflineAnswerDto(question.Id, "", 10, DateTime.UtcNow.AddSeconds(-30), false,
            $"{Guid.NewGuid()}:{question.Id}", SelectedOptionIds: bankOrder));

        result.FailedCount.Should().Be(1);
        result.AnswerResults.Should().ContainSingle().Which.Accepted.Should().BeFalse();
        result.AnswerResults![0].Reason.Should().Contain("حدّث التطبيق");
        _db.AttemptLogs.AsNoTracking().Count(log => log.QuestionId == question.Id).Should().Be(0);
    }

    [Fact]
    public async Task Ordering_TwoAnswerShapesAtOnce_Rejected()
    {
        var question = AddOrderingQuestion();
        var bankOrder = question.Options.OrderBy(o => o.SortOrder).ThenBy(o => o.Id).Select(o => o.Id.ToString()).ToList();

        var result = await Sync(new OfflineAnswerDto(question.Id, "", 10, DateTime.UtcNow.AddSeconds(-30), false,
            $"{Guid.NewGuid()}:{question.Id}", SelectedOptionIds: bankOrder, OrderedOptionIds: bankOrder));

        result.FailedCount.Should().Be(1);
        result.AnswerResults.Should().ContainSingle().Which.Accepted.Should().BeFalse();
        _db.AttemptLogs.AsNoTracking().Count(log => log.QuestionId == question.Id).Should().Be(0);
    }

    [Fact]
    public async Task Ordering_AttemptKeyRedelivery_Idempotent_IntentionalRetakeIsADistinctAttempt()
    {
        var question = AddOrderingQuestion();
        var bankOrder = question.Options.OrderBy(o => o.SortOrder).ThenBy(o => o.Id).Select(o => o.Id.ToString()).ToList();
        var key = $"{Guid.NewGuid()}:{question.Id}";

        // Same attempt key, same request (a redelivery after a lost response):
        var first = await Sync(Ordered(question, bankOrder, key), Ordered(question, bankOrder, key));
        first.SuccessCount.Should().Be(2);
        first.AnswerResults.Should().HaveCount(2).And.OnlyContain(entry => entry.Accepted);
        _db.AttemptLogs.AsNoTracking().Count(log => log.QuestionId == question.Id).Should().Be(1);

        // A NEW key (an intentional retake) is a NEW attempt identity:
        var rotated = bankOrder.Skip(1).Append(bankOrder[0]).ToList();
        await Sync(Ordered(question, rotated, $"{Guid.NewGuid()}:{question.Id}"));
        _db.AttemptLogs.AsNoTracking().Count(log => log.QuestionId == question.Id).Should().Be(2);
    }
}
