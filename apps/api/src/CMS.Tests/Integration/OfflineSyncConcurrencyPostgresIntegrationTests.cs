using System.Collections.Concurrent;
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
///
/// CI-hardened after run 47530669765 (2026-12-05): the suite runs in the plain
/// Backend Tests job too (Testcontainers starts Docker-postgres when
/// CMS_PHASE34_TEST_POSTGRES is unset), and the first version of this fixture
/// failed there for two REAL fixture defects, both now fixed:
///  1. the Moq cache double answered every GetAsync with null, so the sync path
///     rejected the package as PACKAGE_EXPIRED before the race could start —
///     the issuance-to-sync cache CONTRACT is now emulated by a shared in-memory
///     ICacheService (SetAsync→GetAsync round-trip, production key shapes);
///  2. the first ContinueWith read task.Result unconditionally — but the race is
///     symmetric, EITHER handler may be the loser — both outcomes now capture
///     faults, and any faulting outcome must be the honest F4
///     OFFLINE_SYNC_CONCURRENT_DUPLICATE DomainException (never a silent crash).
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
        // Both handlers share the fixture's in-memory cache: production issuance
        // (SetAsync) and sync (GetAsync) hit the SAME distributed cache, so the
        // cache double must round-trip exactly that contract.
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

        var firstHandler = BuildHandler(fixture.ConnectionString, fixture.Cache);
        var secondHandler = BuildHandler(fixture.ConnectionString, fixture.Cache);

        // The race is SYMMETRIC: either handler may be the loser. Every outcome
        // is captured (faulted tasks surface their base exception) so the test
        // asserts on the INVARIANT, never on which side happened to win.
        object? CaptureOutcome(Task<SyncResultDto> task) =>
            task.IsFaulted ? task.Exception!.GetBaseException() : task.Result;
        var outcomes = await Task.WhenAll(
            firstHandler.Handle(new SyncOfflineAnswersCommand(fixture.Student.Id, package.PackageId, null, new List<OfflineAnswerDto> { answer }), CancellationToken.None).ContinueWith(task => CaptureOutcome(task)),
            secondHandler.Handle(new SyncOfflineAnswersCommand(fixture.Student.Id, package.PackageId, null, new List<OfflineAnswerDto> { answer }), CancellationToken.None).ContinueWith(task => CaptureOutcome(task)));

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
        // but never a silent double grade and never ANY OTHER failure mode.
        outcomes.Should().OnlyContain(outcome => outcome != null);
        foreach (var outcome in outcomes.OfType<Exception>())
            outcome.Should().BeAssignableTo<DomainException>()
                .Which.ErrorCode.Should().Be("OFFLINE_SYNC_CONCURRENT_DUPLICATE");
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

    private static OfflineHandlers BuildHandler(string connectionString, ICacheService cache)
    {
        var options = new DbContextOptionsBuilder<ApplicationDbContext>().UseNpgsql(connectionString).Options;
        var db = new ApplicationDbContext(options);
        var configuration = OfflineTestConfiguration.Build();
        var audit = new SecurityService(db, cache, new SecurityEventBatchService(
            new ServiceCollection().AddDbContext<ApplicationDbContext>(builder => builder.UseNpgsql(connectionString)).BuildServiceProvider().GetRequiredService<IServiceScopeFactory>(),
            configuration, NullLogger<SecurityEventBatchService>.Instance), new CorrelationContext { CorrelationId = Guid.NewGuid().ToString("N") }, configuration);
        return new OfflineHandlers(db, new UnitOfWork(db), cache, configuration,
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
        // ONE shared cache across issuance and every sync handler: production
        // issuance (SetAsync offline:{id} + offline:{id}:answers) and sync
        // (GetAsync of both keys) hit the same distributed cache — the double
        // must round-trip that contract or the sync path rejects the package.
        var cache = new InMemoryOfflineTestCache();
        var handler = BuildHandler(connectionString, cache);
        return new ConcurrencyFixture(db, options, connectionString, cache, student, subject, question, handler, installationId, devicePublicKeySpki);
    }

    private sealed record ConcurrencyFixture(
        ApplicationDbContext Db,
        DbContextOptions<ApplicationDbContext> Options,
        string ConnectionString,
        ICacheService Cache,
        Student Student,
        Subject Subject,
        Question Question,
        OfflineHandlers Handler,
        string InstallationId,
        string DevicePublicKeySpki) : IAsyncDisposable
    {
        public ValueTask DisposeAsync() => Db.DisposeAsync();
    }

    /// <summary>
    /// The production-faithful cache double for the concurrency suite: a real
    /// in-memory SetAsync/GetAsync round-trip (including RemoveAsync, exercised
    /// by the revocation path). The first version of this fixture used a Moq
    /// stub whose GetAsync always returned null — CI run 47530669765 caught it:
    /// the sync handler read the package metadata from the cache, missed, and
    /// rejected the package as PACKAGE_EXPIRED before the concurrency race
    /// could even start.
    /// </summary>
    private sealed class InMemoryOfflineTestCache : ICacheService
    {
        private readonly ConcurrentDictionary<string, object?> _entries = new();

        public Task<T?> GetAsync<T>(string key, CancellationToken ct = default)
        {
            // dynamic resolves to object at the call site; a stored anonymous
            // metadata object satisfies `is object` and round-trips honestly.
            if (_entries.TryGetValue(key, out var value) && value is T typed)
                return Task.FromResult<T?>(typed);
            return Task.FromResult<T?>(default);
        }

        public Task<T?> GetAndRemoveAsync<T>(string key, CancellationToken ct = default)
        {
            _entries.TryRemove(key, out var value);
            return Task.FromResult<T?>(value is T typed ? typed : default);
        }

        public Task SetAsync<T>(string key, T value, TimeSpan? expiry = null, CancellationToken ct = default)
        {
            _entries[key] = value;
            return Task.CompletedTask;
        }

        public Task<long> IncrementAsync(string key, TimeSpan? expiry = null, CancellationToken ct = default)
        {
            var value = _entries.AddOrUpdate(
                key,
                addValue: (object)1L,
                updateValueFactory: (_, current) => current is long count ? (object)(count + 1L) : (object)1L);
            return Task.FromResult(value is long next ? next : 1L);
        }

        public Task RemoveAsync(string key, CancellationToken ct = default)
        {
            _entries.TryRemove(key, out _);
            return Task.CompletedTask;
        }

        public Task RemoveByPatternAsync(string pattern, CancellationToken ct = default)
        {
            var prefix = pattern.TrimEnd('*');
            foreach (var key in _entries.Keys)
                if (key.StartsWith(prefix, StringComparison.Ordinal))
                    _entries.TryRemove(key, out _);
            return Task.CompletedTask;
        }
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
