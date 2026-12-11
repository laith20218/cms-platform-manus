using System.Text.Json;
using CMS.Application.Commands.Offline;
using CMS.Application.DTOs.Offline;
using CMS.Application.Handlers.Offline;
using CMS.Application.Interfaces;
using CMS.Domain.Entities;
using CMS.Domain.Enums;
using CMS.Domain.ValueObjects;
using CMS.Tests.Helpers;
using CMS.Infrastructure.Persistence;
using FluentAssertions;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using Moq;

namespace CMS.Tests.Unit.Handlers;

/// <summary>
/// contentVersion 3 — the offline PRACTICE package contract (Owner decision
/// 2026-12, offline question-bank learning):
///  - the payload is a typed ENVELOPE object {kind, schemaVersion, subjectId,
///    anchorExamModelId, issuedAt, questions[]} — never a bare array (v2);
///  - every question type ships the FULL offline bank surface (rich text,
///    options, matching prompts/targets, explanation, reference, year, tags,
///    paragraph tag, LECTURE id + title for the categorized lens);
///  - the ANSWER KEY rides the encrypted payload per type: single option id
///    (Mcq/TrueFalse), id set (MultipleSelect/…), id SEQUENCE (Ordering),
///    full correct pairs (Matching), model answer (Essay);
///  - the anchor exam is the published exam whose composition best covers the
///    bank (the online categorized-practice rule); a subject without a
///    published exam is rejected honestly (no invented anchor);
///  - issuance is entitlement-feature gated exactly like the v2 path.
/// The plaintext is captured through the mocked lifecycle service — the REAL
/// handler path (query → build → serialize) runs unmodified.
/// </summary>
public sealed class OfflinePracticePackageContentTests
{
    private sealed class CapturingLifecycle : IOfflinePackageLifecycleService
    {
        public OfflineEncryptedPackage? LastEnvelope;
        public ReadOnlyMemory<byte>? LastPlaintext;
        public int? LastContentVersion;

        public Task<OfflineEncryptedPackage> IssueAsync(
            Guid studentId, string installationId, int contentVersion, string idempotencyKey,
            IReadOnlyList<Guid> allowedSubjects, DateTime expiresAt, ReadOnlyMemory<byte> plaintext,
            string? devicePublicKeySpki = null, CancellationToken ct = default)
        {
            LastPlaintext = plaintext;
            LastContentVersion = contentVersion;
            LastEnvelope = new OfflineEncryptedPackage(
                new OfflinePackageManifest(Guid.NewGuid(), studentId, installationId, contentVersion, allowedSubjects, DateTime.UtcNow, expiresAt, "nonce", "aad", "signature"),
                "ciphertext", "tag", "wrapped", "release");
            return Task.FromResult(LastEnvelope);
        }

        public Task RevokeAsync(Guid studentId, Guid packageId, string reason, string revokedBy = CMS.Domain.Entities.OfflinePackageRevocation.Student, CancellationToken ct = default) =>
            throw new NotSupportedException();
    }

    private static (OfflinePracticeHandlers Handler, CapturingLifecycle Lifecycle, ApplicationDbContext Db, Student Student, Subject Subject) CreateHandler()
    {
        var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var subject = TestDbHelper.GetTestSubject(db);
        var configuration = new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["Features:OfflineEnabled"] = "true",
            ["Features:OfflineAesGcmImplemented"] = "true",
            ["Features:OfflineManifestImplemented"] = "true",
            ["Features:OfflineKeyReleaseImplemented"] = "true",
            ["Features:OfflinePackageIssuanceImplemented"] = "true"
        }).Build();
        var lifecycle = new CapturingLifecycle();
        var handler = new OfflinePracticeHandlers(
            db, new Mock<IUnitOfWork>().Object, new Mock<ICacheService>().Object, configuration,
            lifecycle, new Mock<ISecurityAuditWriter>().Object, new TestOfflineImageService());
        return (handler, lifecycle, db, student, subject);
    }

    private static async Task<JsonElement> DownloadAndParseAsync(
        Func<ApplicationDbContext, Subject, Student, Task> seedAsync,
        Subject? freshSubject = null)
    {
        var (handler, lifecycle, db, student, subject) = CreateHandler();
        var target = freshSubject ?? subject;
        if (freshSubject is not null)
        {
            db.Subjects.Add(freshSubject);
            // The fresh subject needs an anchor exam (the same rule as online
            // categorized practice — no published exam, no practice anchor).
            var anchorExam = Exam.Create(freshSubject.Id, "نموذج تدريب المفاتيح", $"keys-exam-{Guid.NewGuid():N}", 2024, Guid.NewGuid());
            anchorExam.Publish();
            db.Exams.Add(anchorExam);
        }
        await seedAsync(db, target, student);
        await db.SaveChangesAsync();

        var dto = await handler.Handle(
            new DownloadOfflinePracticePackageCommand(student.Id, target.Id, "idem-p1", "installation-p1", null),
            CancellationToken.None);
        dto.Should().NotBeNull();
        lifecycle.LastPlaintext.Should().NotBeNull();
        lifecycle.LastContentVersion.Should().Be(3);
        using var document = JsonDocument.Parse(lifecycle.LastPlaintext!.Value.ToArray());
        return document.RootElement.Clone();
    }

    [Fact]
    public async Task PracticePayload_IsTypedEnvelope_WithAnchorAndAllQuestionMetadata()
    {
        var root = await DownloadAndParseAsync(async (db, subject, _) =>
        {
            // Give the seeded questions a lecture so the categorized lens has data.
            var lecture = Lecture.Create(subject.Id, "محاضرة الفحص السريري", "lecture-exam", 2);
            db.Lectures.Add(lecture);
            foreach (var question in db.Questions.Where(q => q.SubjectId == subject.Id).ToList())
                db.Entry(question).Property(q => q.LectureId).CurrentValue = lecture.Id;
        });

        root.GetProperty("kind").GetString().Should().Be("practice");
        root.GetProperty("schemaVersion").GetInt32().Should().Be(3);
        root.GetProperty("subjectId").GetString().Should().NotBeNullOrEmpty();
        // The anchor exam is resolved and carried (the practice-session
        // persistence key — NOT an official exam reference).
        root.GetProperty("anchorExamModelId").GetString().Should().NotBeNullOrEmpty();
        root.GetProperty("questions").GetArrayLength().Should().Be(2); // the seeded published bank

        var first = root.GetProperty("questions")[0];
        first.GetProperty("id").GetString().Should().NotBeNullOrEmpty();
        first.GetProperty("text").GetString().Should().NotBeNullOrEmpty();
        first.GetProperty("type").GetString().Should().Be("Mcq");
        first.GetProperty("difficulty").GetString().Should().NotBeNullOrEmpty();
        first.GetProperty("explanation").GetString().Should().NotBeNullOrEmpty();
        first.GetProperty("reference").GetString().Should().NotBeNullOrEmpty();
        // The lecture snapshot rides the payload (offline categorized lens parity).
        first.GetProperty("lectureId").GetString().Should().NotBeNullOrEmpty();
        first.GetProperty("lectureTitle").GetString().Should().NotBeNullOrEmpty();
        // The ANSWER KEY is present (the offline immediate-feedback decision).
        first.GetProperty("answerKey").ValueKind.Should().Be(JsonValueKind.Object);
        var key = first.GetProperty("answerKey");
        var correctId = key.GetProperty("correctOptionId").GetString();
        correctId.Should().NotBeNullOrEmpty();
    }

    [Fact]
    public async Task AllQuestionTypes_CarryTheirTypedAnswerKey()
    {
        var admin = Guid.NewGuid();
        var subject = Subject.Create(Guid.NewGuid(), "مادة مفاتيح التدريب", $"keys-{Guid.NewGuid():N}", "Keys");
        var root = await DownloadAndParseAsync(async (db, s, _) =>
        {
            var mcq = Question.Create("سؤال اختيار", QuestionType.Mcq, s.Id, null, Difficulty.Easy, new List<string>(), admin);
            mcq.AddOption("أ", false); mcq.AddOption("ب", true);
            mcq.UpdateExplanation("شرح"); mcq.Publish();

            var multi = Question.Create("سؤال متعدد", QuestionType.MultipleSelect, s.Id, null, Difficulty.Medium, new List<string>(), admin);
            multi.AddOption("أ", true); multi.AddOption("ب", true); multi.AddOption("ج", false);
            multi.UpdateExplanation("شرح"); multi.Publish();

            var trueFalse = Question.Create("سؤال صح/خطأ", QuestionType.TrueFalse, s.Id, null, Difficulty.Easy, new List<string>(), admin);
            trueFalse.AddOption("صح", true); trueFalse.AddOption("خطأ", false);
            trueFalse.UpdateExplanation("شرح"); trueFalse.Publish();

            var ordering = Question.Create("سؤال ترتيب", QuestionType.Ordering, s.Id, null, Difficulty.Hard, new List<string>(), admin);
            ordering.AddOption("الخطوة 1", false); ordering.AddOption("الخطوة 2", false); ordering.AddOption("الخطوة 3", false);
            ordering.UpdateExplanation("شرح"); ordering.Publish();

            // A valid bijection matching payload.
            var matching = Question.Create("سؤال وصل", QuestionType.Matching, s.Id, null, Difficulty.Medium, new List<string>(), admin);
            var p1 = Guid.NewGuid(); var p2 = Guid.NewGuid();
            var t1 = Guid.NewGuid(); var t2 = Guid.NewGuid();
            matching.SetMatchingPayload(new MatchingPayload
            {
                Prompts = new() { new(p1, "أ", 1), new(p2, "ب", 2) },
                Targets = new() { new(t1, "١", 1), new(t2, "٢", 2) },
                Pairs = new() { new MatchingPair(p1, t2), new MatchingPair(p2, t1) }
            });
            matching.UpdateExplanation("شرح"); matching.Publish();

            var essay = Question.Create("سؤال مقالي", QuestionType.Essay, s.Id, null, Difficulty.Hard, new List<string>(), admin);
            db.Entry(essay).Property(q => q.CorrectAnswer).CurrentValue = "الإجابة النموذجية للمقالي";
            essay.UpdateExplanation("شرح"); essay.Publish();

            db.Questions.AddRange(mcq, multi, trueFalse, ordering, matching, essay);
        }, subject);

        // Anchor exam for the fresh subject.
        var questions = root.GetProperty("questions").EnumerateArray().ToList();
        questions.Count.Should().Be(6);

        var mcqKey = questions.Single(q => q.GetProperty("type").GetString() == "Mcq").GetProperty("answerKey");
        mcqKey.GetProperty("correctOptionId").GetString().Should().NotBeNullOrEmpty();
        mcqKey.TryGetProperty("correctOptionIds", out _).Should().BeFalse("single-choice keys are single-id only");

        var multiKey = questions.Single(q => q.GetProperty("type").GetString() == "MultipleSelect").GetProperty("answerKey");
        multiKey.GetProperty("correctOptionIds").GetArrayLength().Should().Be(2);

        var trueFalseKey = questions.Single(q => q.GetProperty("type").GetString() == "TrueFalse").GetProperty("answerKey");
        trueFalseKey.GetProperty("correctOptionId").GetString().Should().NotBeNullOrEmpty();

        var orderingKey = questions.Single(q => q.GetProperty("type").GetString() == "Ordering").GetProperty("answerKey");
        var sequence = orderingKey.GetProperty("correctOrderOptionIds");
        sequence.GetArrayLength().Should().Be(3, "the key is the SEQUENCE (element-wise grading)");
        sequence.EnumerateArray().All(id => id.GetString()!.Length > 0).Should().BeTrue();

        var matchingQ = questions.Single(q => q.GetProperty("type").GetString() == "Matching");
        // The STUDENT surface still ships prompts/targets (and NOT in the key):
        matchingQ.GetProperty("matching").GetProperty("prompts").GetArrayLength().Should().Be(2);
        matchingQ.GetProperty("matching").GetProperty("targets").GetArrayLength().Should().Be(2);
        var matchingKey = matchingQ.GetProperty("answerKey");
        // The practice contract ships the FULL correct pairs map (the offline
        // immediate-feedback decision — encrypted at rest, never in the v2 surface).
        matchingKey.GetProperty("correctPairs").GetArrayLength().Should().Be(2);

        var essayKey = questions.Single(q => q.GetProperty("type").GetString() == "Essay").GetProperty("answerKey");
        essayKey.GetProperty("essayModelAnswer").GetString().Should().Be("الإجابة النموذجية للمقالي");
    }

    [Fact]
    public async Task PracticePayload_ExcludesSoftDeletedAndExamOnlyQuestions()
    {
        var adminId = Guid.NewGuid();
        var subject = Subject.Create(Guid.NewGuid(), "مادة أهلية التدريب", $"eligibility-{Guid.NewGuid():N}", "Eligibility");
        var practiceId = Guid.Empty;
        var bothId = Guid.Empty;
        var root = await DownloadAndParseAsync(async (db, s, _) =>
        {
            Question MakeQuestion(string text)
            {
                var question = Question.Create(text, QuestionType.Mcq, s.Id, null, Difficulty.Easy, new List<string>(), adminId);
                question.AddOption("أ", true);
                question.AddOption("ب", false);
                question.UpdateExplanation("شرح");
                question.Publish();
                return question;
            }

            var practice = MakeQuestion("تدريب فقط");
            typeof(Question).GetProperty("QuestionUsage")!.SetValue(practice, QuestionUsage.Practice);
            practiceId = practice.Id;

            var both = MakeQuestion("تدريب واختبار");
            bothId = both.Id;

            var examOnly = MakeQuestion("اختبار رسمي فقط");
            typeof(Question).GetProperty("QuestionUsage")!.SetValue(examOnly, QuestionUsage.Exam);

            var deleted = MakeQuestion("سؤال محذوف");
            deleted.SoftDelete(adminId);

            db.Questions.AddRange(practice, both, examOnly, deleted);
        }, subject);

        var packagedIds = root.GetProperty("questions").EnumerateArray()
            .Select(question => Guid.Parse(question.GetProperty("id").GetString()!));
        packagedIds.Should().BeEquivalentTo(new[] { practiceId, bothId });
    }

    [Fact]
    public async Task NoAnchorExam_RejectsHonest_NoInventedAnchor()
    {
        // A subject with questions but NO published exam — online categorized
        // practice cannot start either; offline practice is rejected honestly.
        var (handler, _, db, student, _) = CreateHandler();
        var subject = Subject.Create(Guid.NewGuid(), "مادة بلا نموذج", $"no-anchor-{Guid.NewGuid():N}", "NoAnchor");
        db.Subjects.Add(subject);
        var q = Question.Create("سؤال بلا نموذج", QuestionType.Mcq, subject.Id, null, Difficulty.Easy, new List<string>(), Guid.NewGuid());
        q.AddOption("أ", true); q.AddOption("ب", false);
        q.UpdateExplanation("شرح"); q.Publish();
        db.Questions.Add(q);
        await db.SaveChangesAsync();

        var act = () => handler.Handle(
            new DownloadOfflinePracticePackageCommand(student.Id, subject.Id, "idem-no-anchor", "installation", null),
            CancellationToken.None);
        await act.Should().ThrowAsync<CMS.Domain.Exceptions.DomainException>()
            .Where(ex => ex.ErrorCode == "NO_PRACTICE_ANCHOR_EXAM");
    }

    [Fact]
    public async Task FeatureGate_OffWhenAnyImplementationFlagMissing_FailsClosed()
    {
        var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var subject = TestDbHelper.GetTestSubject(db);
        var configuration = new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["Features:OfflineEnabled"] = "true",
            ["Features:OfflineAesGcmImplemented"] = "true",
            ["Features:OfflineManifestImplemented"] = "true",
            ["Features:OfflineKeyReleaseImplemented"] = "false", // one missing → gate closed
            ["Features:OfflinePackageIssuanceImplemented"] = "true"
        }).Build();
        var handler = new OfflinePracticeHandlers(
            db, new Mock<IUnitOfWork>().Object, new Mock<ICacheService>().Object, configuration,
            new Mock<IOfflinePackageLifecycleService>().Object, new Mock<ISecurityAuditWriter>().Object, new TestOfflineImageService());

        var act = () => handler.Handle(
            new DownloadOfflinePracticePackageCommand(student.Id, subject.Id, "idem", "installation", null),
            CancellationToken.None);
        await act.Should().ThrowAsync<CMS.Domain.Exceptions.ForbiddenException>();
    }

    // A minimal deterministic image service (no storage I/O): any reference
    // resolves to a small 1x1 PNG so image-inlining code paths run normally.
    private sealed class TestOfflineImageService : IPresignedUrlService
    {
        public Task<string> CreatePresignedUrlAsync(string objectKey, CancellationToken ct = default) =>
            Task.FromResult($"https://presigned.test/{objectKey}");

        public Task<string?> ResolveImageUrlAsync(string? storedValue, CancellationToken ct = default) =>
            Task.FromResult<string?>(storedValue);

        public Task<OfflineImageBytes?> FetchImageBytesAsync(string? storedValue, long maxBytes, CancellationToken ct = default)
        {
            if (string.IsNullOrWhiteSpace(storedValue)) return Task.FromResult<OfflineImageBytes?>(null);
            var png = Convert.FromBase64String("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFAAH/q842iAAAAABJRU5ErkJggg==");
            return Task.FromResult<OfflineImageBytes?>(new OfflineImageBytes(png, "image/png"));
        }
    }
}
