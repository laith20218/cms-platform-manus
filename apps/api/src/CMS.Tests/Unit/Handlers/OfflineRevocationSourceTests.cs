using System.Text.Json;
using CMS.Application.Commands.Offline;
using CMS.Application.DTOs.Offline;
using CMS.Application.Handlers.Offline;
using CMS.Application.Interfaces;
using CMS.Domain.Entities;
using CMS.Domain.Exceptions;
using CMS.Infrastructure.Persistence;
using CMS.Tests.Helpers;
using FluentAssertions;
using Microsoft.Extensions.Configuration;
using Moq;

namespace CMS.Tests.Unit.Handlers;

/// <summary>
/// Offline follow-up (Owner decision) — the revocation-source contract:
/// student self-service deletion marks the ordinary ("student") source, the
/// status endpoint exposes the authoritative source, and the sync rejection
/// distinguishes revoked (with the admin/student message) from not-owned via
/// machine-readable error codes.
/// </summary>
public class OfflineRevocationSourceTests
{
    private static IConfiguration OfflineEnabled()
    {
        return new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["Features:OfflineEnabled"] = "true",
            ["Features:OfflineAesGcmImplemented"] = "true",
            ["Features:OfflineManifestImplemented"] = "true",
            ["Features:OfflineKeyReleaseImplemented"] = "true",
            ["Features:OfflinePackageIssuanceImplemented"] = "true"
        }).Build();
    }

    private static OfflineHandlers Handler(ApplicationDbContext db)
    {
        var unitOfWork = new Mock<IUnitOfWork>();
        unitOfWork.Setup(u => u.SaveChangesAsync(It.IsAny<CancellationToken>())).ReturnsAsync(1);
        return new OfflineHandlers(
            db, unitOfWork.Object, new Mock<ICacheService>().Object, OfflineEnabled(),
            new Mock<IOfflinePackageLifecycleService>().Object,
            new Mock<ISecurityAuditWriter>().Object, new Mock<IPresignedUrlService>().Object);
    }

    private static OfflinePackageRecord Record(ApplicationDbContext db, Guid packageId, Guid studentId, string status = "active", string? revokedBy = null)
    {
        var now = DateTime.UtcNow;
        var manifest = new OfflinePackageManifest(
            packageId, studentId, "revocation-installation", 1,
            new[] { TestDbHelper.GetTestSubject(db).Id }, now.AddMinutes(-5), now.AddHours(1), "nonce", "aad", "signature");
        var record = new OfflinePackageRecord(packageId)
        {
            StudentId = studentId,
            InstallationId = "revocation-installation",
            ContentVersion = 1,
            IdempotencyHash = $"hash-{Guid.NewGuid():N}",
            ManifestJson = JsonSerializer.Serialize(manifest),
            CiphertextBase64Url = "ciphertext",
            TagBase64Url = "tag",
            WrappedKeyBase64Url = "wrapped",
            KeyReleaseToken = "release",
            IssuedAt = now.AddMinutes(-5),
            ExpiresAt = now.AddHours(1),
            Status = status,
            RevokedAt = status == "revoked" ? now : null,
            RevokedBy = revokedBy
        };
        db.OfflinePackageRecords.Add(record);
        db.SaveChanges();
        return record;
    }

    [Fact]
    public async Task StudentSelfServiceDelete_MarksTheOrdinaryRevocationSource()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var packageId = Guid.NewGuid();
        Record(db, packageId, student.Id);

        await Handler(db).Handle(new DeleteOfflinePackageCommand(student.Id, packageId), CancellationToken.None);

        var record = db.OfflinePackageRecords.Local.Single(r => r.Id == packageId);
        record.Status.Should().Be("revoked");
        record.RevokedAt.Should().NotBeNull();
        record.RevokedBy.Should().Be(OfflinePackageRevocation.Student,
            "a student self-service deletion is an ORDINARY revocation (student-confirmation flow)");
    }

    [Fact]
    public async Task StatusQuery_ExposesTheStoredRevocationSource()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var packageId = Guid.NewGuid();
        Record(db, packageId, student.Id, status: "revoked", revokedBy: OfflinePackageRevocation.Admin);

        var status = await Handler(db).Handle(
            new GetOfflinePackageStatusQuery(student.Id, packageId, "revocation-installation"), CancellationToken.None);

        status.Status.Should().Be("revoked");
        status.RevocationSource.Should().Be(OfflinePackageRevocation.Admin,
            "the admin source is the ONLY verdict a client may treat as immediate lock+delete");
        status.ExpiresAt.Should().BeAfter(DateTime.UtcNow.AddHours(0));
    }

    [Fact]
    public async Task StatusQuery_ActivePackage_HasNullSource()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var packageId = Guid.NewGuid();
        Record(db, packageId, student.Id);

        var status = await Handler(db).Handle(
            new GetOfflinePackageStatusQuery(student.Id, packageId, "revocation-installation"), CancellationToken.None);

        status.Status.Should().Be("active");
        status.RevocationSource.Should().BeNull();
    }

    [Fact]
    public async Task Sync_RevokedPackage_IsRejectedWithTheDistinctRevokedCode()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var packageId = Guid.NewGuid();
        Record(db, packageId, student.Id, status: "revoked", revokedBy: OfflinePackageRevocation.Student);

        var act = async () => await Handler(db).Handle(
            new SyncOfflineAnswersCommand(student.Id, packageId, null, new List<OfflineAnswerDto>()), CancellationToken.None);

        (await act.Should().ThrowAsync<ForbiddenException>())
            .Where(ex => ex.ErrorCode == "OFFLINE_PACKAGE_REVOKED")
            .Which.Message.Should().Contain("أُلغيت هذه الحزمة");
    }

    [Fact]
    public async Task Sync_AdminRevokedPackage_CarriesTheAdministratorMessage()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var packageId = Guid.NewGuid();
        Record(db, packageId, student.Id, status: "revoked", revokedBy: OfflinePackageRevocation.Admin);

        var act = async () => await Handler(db).Handle(
            new SyncOfflineAnswersCommand(student.Id, packageId, null, new List<OfflineAnswerDto>()), CancellationToken.None);

        (await act.Should().ThrowAsync<ForbiddenException>())
            .Where(ex => ex.ErrorCode == "OFFLINE_PACKAGE_REVOKED")
            .Which.Message.Should().Contain("إدارة المنصة",
                "the admin-revocation message tells the student content AND pending answers were removed");
    }

    [Fact]
    public async Task Sync_ForeignPackage_IsRejectedWithTheNotOwnedCode()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var stranger = Guid.NewGuid();
        var packageId = Guid.NewGuid();
        // Belongs to a DIFFERENT student → for this student the package is invisible.
        Record(db, packageId, stranger);

        var act = async () => await Handler(db).Handle(
            new SyncOfflineAnswersCommand(student.Id, packageId, null, new List<OfflineAnswerDto>()), CancellationToken.None);

        (await act.Should().ThrowAsync<ForbiddenException>())
            .Where(ex => ex.ErrorCode == "OFFLINE_PACKAGE_NOT_OWNED",
                "revocation must never hide behind an ownership message and vice versa");
    }

    [Fact]
    public async Task Sync_RevokedPackage_NeverGradesAnyAnswer()
    {
        using var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var packageId = Guid.NewGuid();
        Record(db, packageId, student.Id, status: "revoked", revokedBy: OfflinePackageRevocation.Admin);
        var question = TestDbHelper.GetTestQuestion(db);

        var act = async () => await Handler(db).Handle(
            new SyncOfflineAnswersCommand(student.Id, packageId, null, new List<OfflineAnswerDto>
            {
                new(question.Id, question.Options.First().Id.ToString(), 5, DateTime.UtcNow, false)
            }), CancellationToken.None);

        await act.Should().ThrowAsync<ForbiddenException>();
        db.AttemptLogs.Should().BeEmpty("a revoked package never records attempts");
    }
}
