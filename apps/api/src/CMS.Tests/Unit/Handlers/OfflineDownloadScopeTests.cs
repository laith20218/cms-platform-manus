using System.Text.Json;
using CMS.Application.Commands.Offline;
using CMS.Application.DTOs.Offline;
using CMS.Application.Handlers.Offline;
using CMS.Application.Interfaces;
using CMS.Domain.Entities;
using CMS.Domain.Enums;
using CMS.Domain.Exceptions;
using CMS.Tests.Helpers;
using CMS.Infrastructure.Persistence;
using FluentAssertions;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using Moq;

namespace CMS.Tests.Unit.Handlers;

/// <summary>
/// F8 (recon fix, 2026-12) — exam-scoped offline downloads must NEVER widen to a
/// whole subject. Before the fix, an exam row that did not resolve (unknown id,
/// draft/deleted exam) made the query silently DROP the exam filter and ship the
/// ENTIRE subject bank. These tests pin the strict contract:
///   - unknown exam          -> NotFoundException (no silent subject fallback);
///   - draft/deleted exam    -> NotFoundException;
///   - subject/exam mismatch -> DomainException EXAM_SUBJECT_MISMATCH;
///   - published exam        -> only the exam's OWN questions enter the package
///                              (membership resolved through the ExamQuestion join).
/// The exam-only DTO shape (SubjectId null, ExamId set) is derived + validated
/// in OfflineController (server-side subject derivation) and pinned by the
/// controller-level contract in OfflineHttpIntegrationTests.
/// </summary>
public sealed class OfflineDownloadScopeTests
{
    [Fact]
    public async Task ExamScopedDownload_IncludesOnlyTheExamsQuestions_NotTheWholeSubject()
    {
        await using var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var subject = TestDbHelper.GetTestSubject(db);
        var admin = await db.Admins.SingleAsync();

        var examQuestionRow = publishedQuestion(db, admin.Id, subject.Id, "سؤال داخل الاختبار");
        var otherQuestion = publishedQuestion(db, admin.Id, subject.Id, "سؤال خارج الاختبار");
        var exam = Exam.Create(subject.Id, "اختبار نطاق الحزمة", $"scope-exam-{Guid.NewGuid():N}", 2026, admin.Id);
        exam.Publish();
        db.Exams.Add(exam);
        db.ExamQuestions.Add(ExamQuestion.Create(exam.Id, examQuestionRow.Id, 1));
        await db.SaveChangesAsync();

        var issued = new List<byte[]>();
        var handler = buildHandler(db, issued);
        var result = await handler.Handle(new DownloadOfflinePackageCommand(
            student.Id, subject.Id, exam.Id, "idem-scope-1", "installation-scope", null), CancellationToken.None);

        result.QuestionsCount.Should().Be(1);
        result.ExamId.Should().Be(exam.Id);
        result.ExamTitle.Should().Be(exam.TitleAr);
        issued.Should().HaveCount(1);
        var payload = JsonDocument.Parse(issued[0]).RootElement; // F3 integrated contract: camelCase serialization
        var questionIds = payload.EnumerateArray().Select(row => row.GetProperty("id").GetString()).ToList();
        questionIds.Should().Contain(examQuestionRow.Id.ToString());
        questionIds.Should().NotContain(otherQuestion.Id.ToString());
    }

    [Fact]
    public async Task ExamScopedDownload_RejectsAnUnknownExamInsteadOfWideningToTheSubject()
    {
        await using var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var subject = TestDbHelper.GetTestSubject(db);
        var admin = await db.Admins.SingleAsync();
        _ = publishedQuestion(db, admin.Id, subject.Id, "سؤال المادة");

        var issued = new List<byte[]>();
        var handler = buildHandler(db, issued);

        var act = () => handler.Handle(new DownloadOfflinePackageCommand(
            student.Id, subject.Id, Guid.NewGuid(), "idem-scope-2", "installation-scope", null), CancellationToken.None);

        await act.Should().ThrowAsync<NotFoundException>();
        issued.Should().BeEmpty("an unknown exam must never fall back to a whole-subject package");
    }

    [Fact]
    public async Task ExamScopedDownload_RejectsADraftExam()
    {
        await using var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var subject = TestDbHelper.GetTestSubject(db);
        var admin = await db.Admins.SingleAsync();
        var draftExam = Exam.Create(subject.Id, "اختبار غير منشور", $"draft-exam-{Guid.NewGuid():N}", 2026, admin.Id);
        db.Exams.Add(draftExam);
        await db.SaveChangesAsync();

        var issued = new List<byte[]>();
        var handler = buildHandler(db, issued);

        var act = () => handler.Handle(new DownloadOfflinePackageCommand(
            student.Id, subject.Id, draftExam.Id, "idem-scope-3", "installation-scope", null), CancellationToken.None);

        await act.Should().ThrowAsync<NotFoundException>();
        issued.Should().BeEmpty("a draft exam must not widen into a whole-subject download");
    }

    [Fact]
    public async Task ExamScopedDownload_RejectsAnExamBelongingToAnotherSubject()
    {
        await using var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var subjectA = TestDbHelper.GetTestSubject(db);
        var admin = await db.Admins.SingleAsync();

        var semester = db.Semesters.First();
        var subjectB = Subject.Create(semester.Id, "مادة ثانية", $"scope-sub-b-{Guid.NewGuid():N}", "Scope Subject B");
        db.Subjects.Add(subjectB);
        var mismatchedExam = Exam.Create(subjectB.Id, "اختبار مادة أخرى", $"mismatch-exam-{Guid.NewGuid():N}", 2026, admin.Id);
        mismatchedExam.Publish();
        db.Exams.Add(mismatchedExam);
        await db.SaveChangesAsync();

        var issued = new List<byte[]>();
        var handler = buildHandler(db, issued);

        var act = () => handler.Handle(new DownloadOfflinePackageCommand(
            student.Id, subjectA.Id, mismatchedExam.Id, "idem-scope-4", "installation-scope", null), CancellationToken.None);

        (await act.Should().ThrowAsync<DomainException>())
            .Where(error => error.Message.Contains("لا ينتمي"));
        issued.Should().BeEmpty("a subject/exam mismatch must be rejected, never silently accepted");
    }

    // ------------------------------------------------------------------
    // Fixture
    // ------------------------------------------------------------------

    private static Question publishedQuestion(ApplicationDbContext db, Guid adminId, Guid subjectId, string text)
    {
        var question = Question.Create(text, QuestionType.Mcq, subjectId, null, Difficulty.Easy, new List<string>(), adminId);
        question.AddOption("خيار صحيح", true);
        question.AddOption("خيار خاطئ", false);
        question.UpdateExplanation("شرح مطلوب قبل النشر.");
        question.Publish();
        db.Questions.Add(question);
        return question;
    }

    private static OfflineHandlers buildHandler(ApplicationDbContext db, List<byte[]> issuedPlaintexts)
    {
        var unitOfWork = new Mock<IUnitOfWork>();
        unitOfWork.Setup(unit => unit.SaveChangesAsync(It.IsAny<CancellationToken>())).ReturnsAsync(1);

        var lifecycle = new Mock<IOfflinePackageLifecycleService>();
        lifecycle
            .Setup(service => service.IssueAsync(
                It.IsAny<Guid>(), It.IsAny<string>(), It.IsAny<int>(), It.IsAny<string>(),
                It.IsAny<IReadOnlyList<Guid>>(), It.IsAny<DateTime>(), It.IsAny<ReadOnlyMemory<byte>>(),
                It.IsAny<string?>(), It.IsAny<CancellationToken>()))
            .Callback<Guid, string, int, string, IReadOnlyList<Guid>, DateTime, ReadOnlyMemory<byte>, string?, CancellationToken>(
                (_, _, _, _, _, _, plaintext, _, _) =>
                    issuedPlaintexts.Add(plaintext.ToArray()))
            .ReturnsAsync((Guid studentId, string installationId, int contentVersion, string idempotencyKey,
                IReadOnlyList<Guid> allowedSubjects, DateTime expiresAt, ReadOnlyMemory<byte> plaintext, string? _, CancellationToken _) =>
                {
                    var packageId = Guid.NewGuid();
                    var manifest = new OfflinePackageManifest(
                        packageId, studentId, installationId, contentVersion, allowedSubjects,
                        DateTime.UtcNow, expiresAt, "nonce", "aad", "signature");
                    return new OfflineEncryptedPackage(
                        manifest,
                        Convert.ToBase64String(plaintext.ToArray()),
                        "tag", "wrapped", "release-token");
                });

        var cache = new Mock<ICacheService>();
        cache.Setup(service => service.SetAsync(It.IsAny<string>(), It.IsAny<object>(), It.IsAny<TimeSpan>(), It.IsAny<CancellationToken>()))
            .Returns(Task.CompletedTask);
        cache.Setup(service => service.RemoveAsync(It.IsAny<string>(), It.IsAny<CancellationToken>()))
            .Returns(Task.CompletedTask);

        var configuration = new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["Features:OfflineEnabled"] = "true",
            ["Features:OfflineAesGcmImplemented"] = "true",
            ["Features:OfflineManifestImplemented"] = "true",
            ["Features:OfflineKeyReleaseImplemented"] = "true",
            ["Features:OfflinePackageIssuanceImplemented"] = "true"
        }).Build();

        return new OfflineHandlers(db, unitOfWork.Object, cache.Object, configuration, lifecycle.Object, new Mock<ISecurityAuditWriter>().Object, new Mock<IPresignedUrlService>().Object);
    }
}
