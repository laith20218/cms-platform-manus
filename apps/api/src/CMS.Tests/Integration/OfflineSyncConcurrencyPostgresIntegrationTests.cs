using System.Security.Cryptography;
using CMS.Application.Commands.Offline;
using CMS.Application.DTOs.Offline;
using CMS.Application.Handlers.Offline;
using CMS.Application.Interfaces;
using CMS.Domain.Entities;
using CMS.Domain.Enums;
using CMS.Domain.Exceptions;
using CMS.Infrastructure.Persistence;
using CMS.Infrastructure.Repositories;
using CMS.Infrastructure.Services;
using FluentAssertions;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;
using Moq;

using CMS.Tests.Infrastructure;

namespace CMS.Tests.Integration;

/// <summary>
/// F4 idempotency under CONCURRENCY (audit H1). The sequential duplicate-delivery
/// semantics are pinned by OfflineAnswerSyncSemanticsTests (InMemory); what those
/// cannot prove is the database-level guarantee: two syncs in flight at the same
/// moment both pass the handler's check-then-act AnyAsync dedup, then race their
/// single atomic SaveChanges. The partial UNIQUE index
/// ix_attempt_logs_student_id_attempt_key (WHERE attempt_key IS NOT NULL) makes
/// the database itself reject the second grade — never two AttemptLogs, never
/// double-counted stats.
/// </summary>
[Trait("Category", "PostgresIntegration")]
[Collection("PostgresIntegration")]
public sealed class OfflineSyncConcurrencyPostgresIntegrationTests
{
    private const string ConnectionVariable = "CMS_PHASE34_TEST_POSTGRES";

    [PostgresFact]
    public async Task UniquePartialIndex_RejectsASecondAttemptLogRow_ForTheSameStudentAndKey()
    {
        // The DIRECT database guarantee, deterministic: two staged rows with the
        // same (student_id, attempt_key) — the second commit must fail.
        await using var fixture = await CreateFixtureAsync();
        var attemptKey = $"concurrency-index-{Guid.NewGuid():N}";
        var first = NewAttemptLog(fixture, attemptKey);
        fixture.Db.AttemptLogs.Add(first);
        await fixture.Db.SaveChangesAsync();

        await using var secondDb = new ApplicationDbContext(fixture.Options);
        secondDb.AttemptLogs.Add(NewAttemptLog(fixture, attemptKey));
        var secondCommit = () => secondDb.SaveChangesAsync();
        await secondCommit.Should().ThrowAsync<Microsoft.EntityFrameworkCore.DbUpdateException>();
    }

    [PostgresFact]
    public async Task ParallelDuplicateSync_NeverGradesTwice_ExactlyOneAttemptLog()
    {
        // The handler-level race: two syncs with the SAME answers and attemptKey,
        // separate contexts (as two concurrent HTTP requests would have). Whoever
        // commits first wins; the loser either hits the dedup on a retry-later
        // read or is rejected by the unique index — the INVARIANT either way is
        // exactly one AttemptLog for the key and one grade worth of stats.
        await using var fixture = await CreateFixtureAsync();
        var package = await fixture.Handler.Handle(new DownloadOfflinePackageCommand(
            fixture.Student.Id, fixture.Subject.Id, null, "f4-concurrency-issue", fixture.InstallationId, fixture.DevicePublicKeySpki), CancellationToken.None);

        var attemptKey = $"retake-race-{Guid.NewGuid():N}";
        var answer = new OfflineAnswerDto(
            QuestionId: fixture.Question.Id,
            SelectedOptionId: fixture.Question.Options.OrderBy(o => o.SortOrder).First().Id.ToString(),
            DurationSeconds: 10,
            AnsweredAt: DateTime.UtcNow.AddSeconds(-30),
            IsCorrect: false,
            AttemptKey: attemptKey);

        var firstHandler = BuildHandler(fixture.ConnectionString);
        var secondHandler = BuildHandler(fixture.ConnectionString);

        var outcomes = await Task.WhenAll(
            firstHandler.Handle(new SyncOfflineAnswersCommand(fixture.Student.Id, package.PackageId, null, new List<OfflineAnswerDto> { answer }), CancellationToken.None).ContinueWith(task => (object?)task.Result),
            secondHandler.Handle(new SyncOfflineAnswersCommand(fixture.Student.Id, package.PackageId, null, new List<OfflineAnswerDto> { answer }), CancellationToken.None).ContinueWith(task => task.IsFaulted ? (object?)task.Exception!.GetBaseException() : (object?)task.Result));

        // Whatever the interleaving, the invariant: exactly ONE attempt row with
        // that key, and it graded the answer exactly once.
        await using var verifyDb = new ApplicationDbContext(fixture.Options);
        var rows = await verifyDb.AttemptLogs.AsNoTracking()
            .Where(log => log.StudentId == fixture.Student.Id && log.AttemptKey == attemptKey)
            .ToListAsync();
        rows.Should().ContainSingle();
        var totalForQuestion = await verifyDb.AttemptLogs.AsNoTracking()
            .CountAsync(log => log.StudentId == fixture.Student.Id && log.QuestionId == fixture.Question.Id);
        totalForQuestion.Should().Be(1); // never graded twice
        // Either one request acked and the other threw the honest concurrent-duplicate
        // DomainException, or the second read the committed row and acked via dedup —
        // but never a silent double grade.
        outcomes.Should().OnlyContain(outcome => outcome != null);
    }

    private static AttemptLog NewAttemptLog(ConcurrencyFixture fixture, string attemptKey) => new()
    {
        StudentId = fixture.Student.Id,
        QuestionId = fixture.Question.Id,
        ExamSessionId = null,
        ExamSessionQuestionId = null,
        SelectedAnswer = "concurrency-probe",
        IsCorrect = false,
        IsFirstAttempt = true,
        AttemptNumber = 1,
        DurationSeconds = 1,
        IsOffline = true,
        AnsweredAt = DateTime.UtcNow.AddSeconds(-10),
        SyncedAt = DateTime.UtcNow,
        AttemptKey = attemptKey,
        GradedAt = DateTime.UtcNow
    };

    private static OfflineHandlers BuildHandler(string connectionString)
    {
        var options = new DbContextOptionsBuilder<ApplicationDbContext>().UseNpgsql(connectionString).Options;
        var db = new ApplicationDbContext(options);
        var configuration = OfflineTestConfiguration.Build();
        var cache = new Mock<ICacheService>();
        cache.Setup(service => service.SetAsync(It.IsAny<string>(), It.IsAny<object>(), It.IsAny<TimeSpan?>(), It.IsAny<CancellationToken>())).Returns(Task.CompletedTask);
        cache.Setup(service => service.SetAsync(It.IsAny<string>(), It.IsAny<Dictionary<Guid, string>>(), It.IsAny<TimeSpan?>(), It.IsAny<CancellationToken>())).Returns(Task.CompletedTask);
        cache.Setup(service => service.RemoveAsync(It.IsAny<string>(), It.IsAny<CancellationToken>())).Returns(Task.CompletedTask);
        var audit = new SecurityService(db, cache.Object, new SecurityEventBatchService(
            new ServiceCollection().AddDbContext<ApplicationDbContext>(builder => builder.UseNpgsql(connectionString)).BuildServiceProvider().GetRequiredService<IServiceScopeFactory>(),
            configuration, NullLogger<SecurityEventBatchService>.Instance), new CorrelationContext { CorrelationId = Guid.NewGuid().ToString("N") }, configuration);
        return new OfflineHandlers(db, new UnitOfWork(db), cache.Object, configuration,
            new OfflinePackageLifecycleService(db, new OfflinePackageCryptoService(configuration)), audit, new TestPresignedUrlService());
    }

    private static async Task<ConcurrencyFixture> CreateFixtureAsync()
    {
        var connectionString = Environment.GetEnvironmentVariable(ConnectionVariable)
            ?? throw new InvalidOperationException($"BLOCKED: set {ConnectionVariable} to run the PostgreSQL Offline sync concurrency integration test.");
        var options = new DbContextOptionsBuilder<ApplicationDbContext>().UseNpgsql(connectionString).Options;
        var db = new ApplicationDbContext(options);
        var suffix = Guid.NewGuid().ToString("N")[..8];
        var university = University.Create($"جامعة F4 {suffix}", $"f4-u-{suffix}", "F4 University");
        var college = College.Create(university.Id, "كلية F4", $"f4-c-{suffix}", "F4 College");
        var year = AcademicYear.Create(college.Id, "سنة F4", $"f4-y-{suffix}", 1);
        var semester = Semester.Create(year.Id, "فصل F4", $"f4-s-{suffix}", 1);
        var subject = Subject.Create(semester.Id, "مادة F4", $"f4-sub-{suffix}", "F4 Subject");
        var role = AdminRole.Create($"f4-admin-role-{suffix}", "دور F4");
        var admin = Admin.Create($"f4-admin-{suffix}@test.local", "hash", "F4 Admin", role.Id);
        var question = Question.Create("F4 concurrency question", QuestionType.Mcq, subject.Id, null, Difficulty.Easy, new List<string>(), admin.Id);
        question.AddOption("Correct", true);
        question.AddOption("Incorrect", false);
        question.UpdateExplanation("F4 concurrency explanation.");
        question.Publish();
        var student = Student.Create($"09{Random.Shared.Next(10_000_000, 99_999_999)}", "f4-concurrency-hash", "F4 Concurrency Student");
        student.VerifyPhone();
        db.AddRange(university, college, year, semester, subject, role, admin, question, student);
        const string installationId = "f4-concurrency-installation";
        db.DeviceBindings.Add(new DeviceBinding { StudentId = student.Id, DeviceFingerprint = installationId, IsActive = true });
        await db.SaveChangesAsync();
        using var deviceKey = RSA.Create(2048);
        var devicePublicKeySpki = Convert.ToBase64String(deviceKey.ExportSubjectPublicKeyInfo());
        var handler = BuildHandler(connectionString);
        return new ConcurrencyFixture(db, options, connectionString, student, subject, question, handler, installationId, devicePublicKeySpki);
    }

    private sealed record ConcurrencyFixture(
        ApplicationDbContext Db,
        DbContextOptions<ApplicationDbContext> Options,
        string ConnectionString,
        Student Student,
        Subject Subject,
        Question Question,
        OfflineHandlers Handler,
        string InstallationId,
        string DevicePublicKeySpki) : IAsyncDisposable
    {
        public ValueTask DisposeAsync() => Db.DisposeAsync();
    }
}

/// <summary>Shared offline test configuration for the concurrency suite (mirrors the audit-producer fixture).</summary>
internal static class OfflineTestConfiguration
{
    public static IConfiguration Build()
    {
        using var manifestSigner = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        return new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["Features:OfflineEnabled"] = "true",
            ["Features:OfflineAesGcmImplemented"] = "true",
            ["Features:OfflineManifestImplemented"] = "true",
            ["Features:OfflineKeyReleaseImplemented"] = "true",
            ["Features:OfflinePackageIssuanceImplemented"] = "true",
            ["Security:Offline:KeyWrappingKey"] = Convert.ToBase64String(Enumerable.Range(1, 32).Select(value => (byte)value).ToArray()),
            ["Security:Offline:ManifestSigningKey"] = Convert.ToBase64String(Enumerable.Range(33, 32).Select(value => (byte)value).ToArray()),
            ["Security:Offline:ManifestSigningPrivateKeyPkcs8"] = Convert.ToBase64String(manifestSigner.ExportPkcs8PrivateKey()),
            ["Security:Audit:BatchSize"] = "10",
            ["Security:Audit:FlushSeconds"] = "60",
            ["Security:Audit:QueueCapacity"] = "20"
        }).Build();
    }
}
