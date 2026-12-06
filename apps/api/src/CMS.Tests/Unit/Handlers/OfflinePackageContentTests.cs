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
/// F3 (2026-12) — the content-complete offline package contract, contentVersion 2:
///  - camelCase serialization (the v1 PascalCase payload never parsed in Gson on
///    Android — every real package was unopenable client-side);
///  - EVERY question type ships with its full content: text + HTML, options (+HTML
///    + image), explanation (+HTML), matching prompts/targets with the PAIRS MAP
///    STRIPPED (grading key never ships), reference, paragraph tag, year;
///  - question images inlined as data: URLs (deduplicated, size-bounded; over-cap
///    or unfetchable images are OMITTED and counted, never fail the package);
///  - no grading material in the plaintext: no IsCorrect, no CorrectAnswer.
/// The plaintext is captured through the mocked lifecycle service — the REAL
/// handler path (query → build → serialize) runs unmodified.
/// </summary>
public sealed class OfflinePackageContentTests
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

        public Task RevokeAsync(Guid studentId, Guid packageId, string reason, CancellationToken ct = default) =>
            throw new NotSupportedException();
    }

    private static (OfflineHandlers Handler, CapturingLifecycle Lifecycle, ApplicationDbContext Db, Student Student, Subject Subject) CreateHandler()
    {
        var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        // A FRESH subject per test: the shared seeded subject carries its own
        // published questions, which would pollute the content assertions.
        var subject = Subject.Create(Guid.NewGuid(), "مادة اختبار المحتوى", $"f3-content-{Guid.NewGuid():N}", "F3 Content");
        db.Subjects.Add(subject);
        db.SaveChanges();
        var configuration = new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["Features:OfflineEnabled"] = "true",
            ["Features:OfflineAesGcmImplemented"] = "true",
            ["Features:OfflineManifestImplemented"] = "true",
            ["Features:OfflineKeyReleaseImplemented"] = "true",
            ["Features:OfflinePackageIssuanceImplemented"] = "true"
        }).Build();
        var lifecycle = new CapturingLifecycle();
        var handler = new OfflineHandlers(
            db, new Mock<IUnitOfWork>().Object, new Mock<ICacheService>().Object, configuration,
            lifecycle, new Mock<ISecurityAuditWriter>().Object, new TestOfflineImageService());
        return (handler, lifecycle, db, student, subject);
    }

    private static async Task<JsonElement> DownloadAndParseAsync(params Question[] questions)
    {
        var (handler, lifecycle, db, student, subject) = CreateHandler();
        foreach (var question in questions)
        {
            // Re-parent onto the fresh subject (Question.Create took a placeholder id).
            db.Entry(question).Property(q => q.SubjectId).CurrentValue = subject.Id;
            question.Publish();
            db.Questions.Add(question);
        }
        await db.SaveChangesAsync();

        var dto = await handler.Handle(
            new DownloadOfflinePackageCommand(student.Id, subject.Id, null, "installation-f3", "idem-f3"),
            CancellationToken.None);
        dto.Should().NotBeNull();
        lifecycle.LastPlaintext.Should().NotBeNull();
        using var document = JsonDocument.Parse(lifecycle.LastPlaintext!.Value.ToArray());
        return document.RootElement.Clone();
    }

    [Fact]
    public async Task MixedTypePackage_ShipsCompleteContentInCamelCase_WithContentVersion2()
    {
        var admin = Guid.NewGuid();
        var mcq = Question.Create("نص السؤال", QuestionType.Mcq, Guid.NewGuid(), null, Difficulty.Medium, new List<string> { "فصل", "وحدة" }, admin);
        mcq.AddOption("خيار صحيح", true);
        mcq.AddOption("خيار خاطئ", false);
        mcq.UpdateExplanation("الشرح الكامل");
        mcq.SetReference("مرجع المنهج");
        mcq.SetParagraphTag("الفصل الأول");
        mcq.SetYear(2024);
        // Rich text fields have no public setter (EF-private); set through the
        // change tracker exactly as a migration/authoring row would carry them.
        // (Done on the entity BEFORE save in DownloadAndParseAsync's db context.)

        var (handler, lifecycle, db, student, subject) = CreateHandler();
        db.Entry(mcq).Property(q => q.SubjectId).CurrentValue = subject.Id;
        mcq.Publish();
        db.Questions.Add(mcq);
        db.Entry(mcq).Property(q => q.TextHtml).CurrentValue = "<b>نص</b> غني";
        db.Entry(mcq).Property(q => q.ExplanationHtml).CurrentValue = "<i>شرح</i> غني";
        await db.SaveChangesAsync();

        await handler.Handle(new DownloadOfflinePackageCommand(student.Id, subject.Id, null, "installation-f3", "idem-f3"), CancellationToken.None);

        lifecycle.LastContentVersion.Should().Be(2);
        using var document = JsonDocument.Parse(lifecycle.LastPlaintext!.Value.ToArray());
        var root = document.RootElement;
        root.GetArrayLength().Should().Be(1);
        var question = root[0];
        // camelCase contract (Gson on Android is case-sensitive):
        question.GetProperty("id").GetString().Should().Be(mcq.Id.ToString());
        question.GetProperty("text").GetString().Should().Be("نص السؤال");
        question.GetProperty("textHtml").GetString().Should().Be("<b>نص</b> غني");
        question.GetProperty("type").GetString().Should().Be("Mcq");
        question.GetProperty("difficulty").GetString().Should().Be("Medium");
        question.GetProperty("year").GetInt32().Should().Be(2024);
        question.GetProperty("tags").GetArrayLength().Should().Be(2);
        question.GetProperty("paragraphTag").GetString().Should().Be("الفصل الأول");
        question.GetProperty("reference").GetString().Should().Be("مرجع المنهج");
        question.GetProperty("explanation").GetString().Should().Be("الشرح الكامل");
        question.GetProperty("explanationHtml").GetString().Should().Be("<i>شرح</i> غني");
        question.GetProperty("options").GetArrayLength().Should().Be(2);
        var option = question.GetProperty("options")[0];
        option.GetProperty("id").GetString().Should().Be(mcq.Options[0].Id.ToString());
        option.GetProperty("letter").GetString().Should().NotBeNullOrEmpty();
        option.GetProperty("text").GetString().Should().NotBeNullOrEmpty();
        option.TryGetProperty("textHtml", out _).Should().BeTrue();
        option.TryGetProperty("imageUrl", out _).Should().BeTrue();
        question.GetProperty("images").GetArrayLength().Should().Be(0);
        question.GetProperty("omittedImageCount").GetInt32().Should().Be(0);
    }

    [Fact]
    public async Task MatchingQuestion_ShipsPromptsAndTargets_ButNeverThePairsMap()
    {
        var admin = Guid.NewGuid();
        var matching = Question.Create("صل العناصر", QuestionType.Matching, Guid.NewGuid(), null, Difficulty.Hard, new List<string>(), admin);
        matching.UpdateExplanation("شرح الوصل");
        // A valid bijective payload (Publish + SetMatchingPayload both enforce it):
        var prompts = new List<MatchingItem> { new(Guid.NewGuid(), "محفّز أ", 0), new(Guid.NewGuid(), "محفّز ب", 1) };
        var targets = new List<MatchingItem> { new(Guid.NewGuid(), "هدف ١", 0), new(Guid.NewGuid(), "هدف ٢", 1) };
        matching.SetMatchingPayload(new MatchingPayload
        {
            Prompts = prompts,
            Targets = targets,
            Pairs = new List<MatchingPair>
            {
                new(prompts[0].Id, targets[1].Id),
                new(prompts[1].Id, targets[0].Id)
            }
        });

        var root = await DownloadAndParseAsync(matching);
        var question = root[0];
        question.GetProperty("type").GetString().Should().Be("Matching");
        var matchingDto = question.GetProperty("matching");
        matchingDto.GetProperty("prompts").GetArrayLength().Should().Be(2);
        matchingDto.GetProperty("targets").GetArrayLength().Should().Be(2);
        matchingDto.GetProperty("prompts")[0].GetProperty("text").GetString().Should().Be("محفّز أ");
        matchingDto.GetProperty("targets")[1].GetProperty("text").GetString().Should().Be("هدف ٢");
        matchingDto.GetProperty("allowMultiMap").GetBoolean().Should().BeFalse();
        // THE GRADING KEY: the serialized plaintext must not contain any pairs map:
        var raw = root.GetRawText();
        raw.Should().NotContainAny("\"pairs\"", "pairs", "promptId", "targetId");
    }

    [Fact]
    public async Task EssayQuestion_ShipsContentComplete_WithoutOptions()
    {
        var admin = Guid.NewGuid();
        var essay = Question.Create("اكتب مقالًا", QuestionType.Essay, Guid.NewGuid(), null, Difficulty.Hard, new List<string>(), admin);
        essay.UpdateExplanation("معايير التصحيح");
        essay.SetCorrectAnswer("الإجابة النموذجية"); // Publish() requires a model answer for Essay
        // Essay has no options — the package must still carry it (optionless types
        // are valid content), and the client renders the essay capture surface.
        var root = await DownloadAndParseAsync(essay);
        root[0].GetProperty("type").GetString().Should().Be("Essay");
        root[0].GetProperty("options").GetArrayLength().Should().Be(0);
        root[0].GetProperty("explanation").GetString().Should().Be("معايير التصحيح");
        root[0].GetProperty("matching").ValueKind.Should().Be(JsonValueKind.Null);
    }

    [Fact]
    public async Task QuestionImages_AreInlinedAsDataUrls_AndGradingMaterialNeverShips()
    {
        var admin = Guid.NewGuid();
        var imageBased = Question.Create("حدّد ما في الصورة", QuestionType.ImageBased, Guid.NewGuid(), null, Difficulty.Easy, new List<string>(), admin);
        imageBased.AddOption("صحيح", true);
        imageBased.AddOption("خطأ", false);
        imageBased.UpdateExplanation("شرح");

        var (handler, lifecycle, db, student, subject) = CreateHandler();
        db.Entry(imageBased).Property(q => q.SubjectId).CurrentValue = subject.Id;
        imageBased.Publish();
        db.Questions.Add(imageBased);
        db.QuestionImages.Add(QuestionImage.Create(imageBased.Id, "questions/inline-image.png", "صورة توضيحية"));
        await db.SaveChangesAsync();

        await handler.Handle(new DownloadOfflinePackageCommand(student.Id, subject.Id, null, "installation-f3", "idem-f3"), CancellationToken.None);

        using var document = JsonDocument.Parse(lifecycle.LastPlaintext!.Value.ToArray());
        var question = document.RootElement[0];
        var images = question.GetProperty("images");
        images.GetArrayLength().Should().Be(1);
        var image = images[0];
        image.GetProperty("imageUrl").GetString().Should().StartWith("data:image/png;base64,");
        image.GetProperty("altText").GetString().Should().Be("صورة توضيحية");
        image.GetProperty("sortOrder").GetInt32().Should().Be(0);
        question.GetProperty("omittedImageCount").GetInt32().Should().Be(0);

        // Grading material NEVER ships in the plaintext:
        var raw = document.RootElement.GetRawText();
        raw.Should().NotContain("isCorrect");
        raw.Should().NotContain("correctAnswer");
        raw.Should().NotContain("CorrectAnswer");
    }

    [Fact]
    public async Task OverCapAndUnfetchableImages_AreOmittedAndCounted_NeverFailThePackage()
    {
        var admin = Guid.NewGuid();
        var question = Question.Create("سؤال بصور", QuestionType.ImageBased, Guid.NewGuid(), null, Difficulty.Easy, new List<string>(), admin);
        question.AddOption("خيار", true);
        question.AddOption("خيار آخر", false);
        question.UpdateExplanation("شرح");

        var (handler, lifecycle, db, student, subject) = CreateHandler();
        db.Entry(question).Property(q => q.SubjectId).CurrentValue = subject.Id;
        question.Publish();
        db.Questions.Add(question);
        db.QuestionImages.Add(QuestionImage.Create(question.Id, "questions/inline-image.png"));
        db.QuestionImages.Add(QuestionImage.Create(question.Id, $"questions/{TestOfflineImageService.TooBigMarker}.png"));
        db.QuestionImages.Add(QuestionImage.Create(question.Id, "https://example.test/unfetchable-image.bin"));
        await db.SaveChangesAsync();

        var dto = await handler.Handle(new DownloadOfflinePackageCommand(student.Id, subject.Id, null, "installation-f3", "idem-f3"), CancellationToken.None);
        dto.Should().NotBeNull(); // the package still issues

        using var document = JsonDocument.Parse(lifecycle.LastPlaintext!.Value.ToArray());
        var shipped = document.RootElement[0];
        shipped.GetProperty("images").GetArrayLength().Should().Be(1); // the one inlinable image
        shipped.GetProperty("omittedImageCount").GetInt32().Should().Be(2); // too-big + unfetchable
    }

    [Fact]
    public async Task MalformedMatchingJson_OmitsOnlyTheMatchingPayload_TheQuestionStillShips()
    {
        var admin = Guid.NewGuid();
        var matching = Question.Create("وصل معطوب", QuestionType.Matching, Guid.NewGuid(), null, Difficulty.Hard, new List<string>(), admin);
        matching.UpdateExplanation("شرح");

        var (handler, lifecycle, db, student, subject) = CreateHandler();
        db.Entry(matching).Property(q => q.SubjectId).CurrentValue = subject.Id;
        // Publish with a VALID payload first (the domain forbids publishing an
        // unpaired matching question), then corrupt the stored row exactly like
        // a damaged DB value would present itself to the package builder.
        var prompts = new List<MatchingItem> { new(Guid.NewGuid(), "أ", 0), new(Guid.NewGuid(), "ب", 1) };
        var targets = new List<MatchingItem> { new(Guid.NewGuid(), "١", 0), new(Guid.NewGuid(), "٢", 1) };
        matching.SetMatchingPayload(new MatchingPayload
        {
            Prompts = prompts,
            Targets = targets,
            Pairs = new List<MatchingPair>
            {
                new(prompts[0].Id, targets[0].Id),
                new(prompts[1].Id, targets[1].Id)
            }
        });
        matching.Publish();
        db.Questions.Add(matching);
        db.Entry(matching).Property(q => q.MatchingJson).CurrentValue = "{ this is not valid matching json";
        await db.SaveChangesAsync();

        await handler.Handle(new DownloadOfflinePackageCommand(student.Id, subject.Id, null, "installation-f3", "idem-f3"), CancellationToken.None);

        using var document = JsonDocument.Parse(lifecycle.LastPlaintext!.Value.ToArray());
        document.RootElement.GetArrayLength().Should().Be(1); // the question still ships
        document.RootElement[0].GetProperty("matching").ValueKind.Should().Be(JsonValueKind.Null);
        document.RootElement[0].GetProperty("text").GetString().Should().Be("وصل معطوب");
    }

    [Fact]
    public async Task SameImageReference_IsInlinedOnceAcrossQuestions_Deduplicated()
    {
        var admin = Guid.NewGuid();
        var first = Question.Create("سؤال أول", QuestionType.ImageBased, Guid.NewGuid(), null, Difficulty.Easy, new List<string>(), admin);
        first.AddOption("نعم", true);
        first.AddOption("نعم تمامًا", false);
        first.UpdateExplanation("شرح");
        var second = Question.Create("سؤال ثانٍ", QuestionType.ImageBased, Guid.NewGuid(), null, Difficulty.Easy, new List<string>(), admin);
        second.AddOption("لا", true);
        second.AddOption("ربما", false);
        second.UpdateExplanation("شرح");

        var (handler, lifecycle, db, student, subject) = CreateHandler();
        db.Entry(first).Property(q => q.SubjectId).CurrentValue = subject.Id;
        db.Entry(second).Property(q => q.SubjectId).CurrentValue = subject.Id;
        first.Publish();
        second.Publish();
        db.Questions.AddRange(first, second);
        db.QuestionImages.Add(QuestionImage.Create(first.Id, "questions/inline-image.png"));
        db.QuestionImages.Add(QuestionImage.Create(second.Id, "questions/inline-image.png")); // SAME reference
        await db.SaveChangesAsync();

        await handler.Handle(new DownloadOfflinePackageCommand(student.Id, subject.Id, null, "installation-f3", "idem-f3"), CancellationToken.None);

        using var document = JsonDocument.Parse(lifecycle.LastPlaintext!.Value.ToArray());
        var firstUrl = document.RootElement[0].GetProperty("images")[0].GetProperty("imageUrl").GetString();
        var secondUrl = document.RootElement[1].GetProperty("images")[0].GetProperty("imageUrl").GetString();
        firstUrl.Should().Be(secondUrl); // one fetch, one inline value, two questions
    }

    [Fact]
    public async Task OptionImageOmissions_AreCounted_NeverSilent()
    {
        // F3 — an option image the server cannot inline (unfetchable/over-cap)
        // must be COUNTED in omittedImageCount, never a silent null: the owner
        // rule forbids silently omitting required content while the package
        // still reports success.
        var admin = Guid.NewGuid();
        var question = Question.Create("سؤال بصور خيارات", QuestionType.ImageBased, Guid.NewGuid(), null, Difficulty.Easy, new List<string>(), admin);
        question.AddOption("خيار بصورة", true);
        question.AddOption("خيار آخر", false);
        question.UpdateExplanation("شرح");

        var (handler, lifecycle, db, student, subject) = CreateHandler();
        db.Entry(question).Property(q => q.SubjectId).CurrentValue = subject.Id;
        question.Publish();
        db.Questions.Add(question);
        db.SaveChanges();
        var option = db.Entry(question).Collection(q => q.Options).Query().OrderBy(o => o.SortOrder).First();
        db.Entry(option).Property(o => o.ImageUrl).CurrentValue = $"questions/{TestOfflineImageService.TooBigMarker}.png";
        db.SaveChanges();

        await handler.Handle(new DownloadOfflinePackageCommand(student.Id, subject.Id, null, "installation-f3", "idem-f3"), CancellationToken.None);

        using var document = JsonDocument.Parse(lifecycle.LastPlaintext!.Value.ToArray());
        var shipped = document.RootElement[0];
        shipped.GetProperty("omittedImageCount").GetInt32().Should().Be(1); // the OPTION image, counted
        shipped.GetProperty("options")[0].GetProperty("imageUrl").ValueKind.Should().Be(JsonValueKind.Null); // honestly absent
        shipped.GetProperty("options")[1].TryGetProperty("imageUrl", out _).Should().BeTrue();
    }

    [Fact]
    public async Task OptionImages_DebitTheSharedQuestionAndPackageBudgets()
    {
        // F3 — option images ride the SAME per-question budget as question
        // images: 900 KiB question image + 900 KiB option image + 900 KiB option
        // image (each within the 1 MiB per-image cap, together 2.7 MiB > the
        // 2 MiB per-question cap) → the LAST option image is omitted + counted,
        // never silently embedded over cap.
        const long imageBytes = 921_600; // 900 KiB, under the 1 MiB per-image cap
        var admin = Guid.NewGuid();
        var question = Question.Create("سؤال ميزانية الصور", QuestionType.ImageBased, Guid.NewGuid(), null, Difficulty.Easy, new List<string>(), admin);
        question.AddOption("خيار بصورة", true);
        question.AddOption("خيار آخر بصورة", false);
        question.UpdateExplanation("شرح");

        var (handler, lifecycle, db, student, subject) = CreateHandler();
        db.Entry(question).Property(q => q.SubjectId).CurrentValue = subject.Id;
        question.Publish();
        db.Questions.Add(question);
        db.QuestionImages.Add(QuestionImage.Create(question.Id, $"{TestOfflineImageService.SizedMarker}{imageBytes}.png"));
        db.SaveChanges();
        var options = db.Entry(question).Collection(q => q.Options).Query().OrderBy(o => o.SortOrder).ToList();
        db.Entry(options[0]).Property(o => o.ImageUrl).CurrentValue = $"{TestOfflineImageService.SizedMarker}{imageBytes}.png";
        db.Entry(options[1]).Property(o => o.ImageUrl).CurrentValue = $"{TestOfflineImageService.SizedMarker}{imageBytes}.png";
        db.SaveChanges();

        await handler.Handle(new DownloadOfflinePackageCommand(student.Id, subject.Id, null, "installation-f3", "idem-f3"), CancellationToken.None);

        using var document = JsonDocument.Parse(lifecycle.LastPlaintext!.Value.ToArray());
        var shipped = document.RootElement[0];
        shipped.GetProperty("images").GetArrayLength().Should().Be(1); // the 900 KiB question image embedded
        shipped.GetProperty("omittedImageCount").GetInt32().Should().Be(1); // the THIRD 900 KiB image over the remaining budget
        // The FIRST option image fits the remaining 1.1 MiB budget and inlines…
        shipped.GetProperty("options")[0].GetProperty("imageUrl").GetString().Should().StartWith("data:image/png;base64,");
        // …the SECOND exhausts the budget → honestly null + counted above.
        shipped.GetProperty("options")[1].GetProperty("imageUrl").ValueKind.Should().Be(JsonValueKind.Null);
    }

    [Fact]
    public async Task BlankWhitespaceOptionImageUrl_IsCountedAsAnOmission_NeverSilent()
    {
        // Review finding 15: a whitespace-only reference is broken content —
        // counted, symmetric with the question-image path (null = no image intended).
        var admin = Guid.NewGuid();
        var question = Question.Create("سؤال مرجع صورة فارغ", QuestionType.ImageBased, Guid.NewGuid(), null, Difficulty.Easy, new List<string>(), admin);
        question.AddOption("خيار", true);
        question.AddOption("خيار آخر", false);
        question.UpdateExplanation("شرح");

        var (handler, lifecycle, db, student, subject) = CreateHandler();
        db.Entry(question).Property(q => q.SubjectId).CurrentValue = subject.Id;
        question.Publish();
        db.Questions.Add(question);
        db.SaveChanges();
        var option = db.Entry(question).Collection(q => q.Options).Query().OrderBy(o => o.SortOrder).First();
        db.Entry(option).Property(o => o.ImageUrl).CurrentValue = "   ";
        db.SaveChanges();

        await handler.Handle(new DownloadOfflinePackageCommand(student.Id, subject.Id, null, "installation-f3", "idem-f3"), CancellationToken.None);

        using var document = JsonDocument.Parse(lifecycle.LastPlaintext!.Value.ToArray());
        var shipped = document.RootElement[0];
        shipped.GetProperty("omittedImageCount").GetInt32().Should().Be(1);
        shipped.GetProperty("options")[0].GetProperty("imageUrl").ValueKind.Should().Be(JsonValueKind.Null);
    }

    [Fact]
    public async Task OptionImage_InlinesAsDataUrl_WithinBudget()
    {
        // F3 — the positive path: an option image that fits inlines as a data: URL
        // (embedded INSIDE the encrypted package payload — offline and encrypted).
        var admin = Guid.NewGuid();
        var question = Question.Create("سؤال صورة خيار سليمة", QuestionType.ImageBased, Guid.NewGuid(), null, Difficulty.Easy, new List<string>(), admin);
        question.AddOption("خيار بصورة", true);
        question.AddOption("خيار آخر", false);
        question.UpdateExplanation("شرح");

        var (handler, lifecycle, db, student, subject) = CreateHandler();
        db.Entry(question).Property(q => q.SubjectId).CurrentValue = subject.Id;
        question.Publish();
        db.Questions.Add(question);
        db.SaveChanges();
        var option = db.Entry(question).Collection(q => q.Options).Query().OrderBy(o => o.SortOrder).First();
        db.Entry(option).Property(o => o.ImageUrl).CurrentValue = "questions/inline-image.png";
        db.SaveChanges();

        await handler.Handle(new DownloadOfflinePackageCommand(student.Id, subject.Id, null, "installation-f3", "idem-f3"), CancellationToken.None);

        using var document = JsonDocument.Parse(lifecycle.LastPlaintext!.Value.ToArray());
        var shipped = document.RootElement[0];
        shipped.GetProperty("omittedImageCount").GetInt32().Should().Be(0);
        var optionUrl = shipped.GetProperty("options")[0].GetProperty("imageUrl").GetString();
        optionUrl.Should().StartWith("data:image/png;base64,");
    }

    // A tiny deterministic image service (no storage I/O in unit tests).
    private sealed class TestOfflineImageService : IPresignedUrlService
    {
        public const string TooBigMarker = "too-big";
        /// "sized:<N>" — returns exactly N raw bytes (budget-accounting assertions).
        public const string SizedMarker = "sized:";

        public Task<string> CreatePresignedUrlAsync(string objectKey, CancellationToken ct = default) =>
            Task.FromResult($"https://presigned.test/{objectKey}");

        public Task<string?> ResolveImageUrlAsync(string? storedValue, CancellationToken ct = default) =>
            Task.FromResult<string?>(storedValue);

        public Task<OfflineImageBytes?> FetchImageBytesAsync(string? storedValue, long maxBytes, CancellationToken ct = default)
        {
            if (string.IsNullOrWhiteSpace(storedValue)) return Task.FromResult<OfflineImageBytes?>(null);
            if (storedValue.Contains(TooBigMarker, StringComparison.Ordinal))
                return Task.FromResult<OfflineImageBytes?>(null); // over budget — omit
            if (storedValue.Contains(SizedMarker, StringComparison.Ordinal) && storedValue.EndsWith(".png", StringComparison.OrdinalIgnoreCase))
            {
                var digits = storedValue.Substring(storedValue.IndexOf(SizedMarker, StringComparison.Ordinal) + SizedMarker.Length);
                digits = digits[..digits.IndexOf('.', StringComparison.Ordinal)];
                var size = long.Parse(digits);
                if (size > maxBytes) return Task.FromResult<OfflineImageBytes?>(null); // the bounded read refuses
                return Task.FromResult<OfflineImageBytes?>(new OfflineImageBytes(new byte[size], "image/png"));
            }
            if (!storedValue.EndsWith(".png", StringComparison.OrdinalIgnoreCase))
                return Task.FromResult<OfflineImageBytes?>(null); // not an inlineable image
            return Task.FromResult<OfflineImageBytes?>(new OfflineImageBytes(
                Convert.FromBase64String("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="),
                "image/png"));
        }
    }

    [Fact]
    public async Task OrderingQuestion_OptionsShipInDisplayShuffle_WithDisplayLetters_NeverTheBankOrder()
    {
        // Decision A (2026-12, review finding C2) — the bank order and the bank
        // letters ARE the answer key of an Ordering question, and the decrypted
        // payload is readable inside the exam WebView: the payload must ship the
        // DETERMINISTIC DISPLAY SHUFFLE with display-index letters instead.
        var admin = Guid.NewGuid();
        var ordering = Question.Create("رتّب مراحل تطور الخلية", QuestionType.Ordering, Guid.NewGuid(), null, Difficulty.Medium, new List<string>(), admin);
        for (var i = 0; i < 6; i++)
            ordering.AddOption($"خطوة {i + 1}", false);
        ordering.UpdateExplanation("شرح الترتيب.");

        var root = await DownloadAndParseAsync(ordering);
        root.GetArrayLength().Should().Be(1);
        var question = root[0];
        question.GetProperty("type").GetString().Should().Be("Ordering");

        var bankOrder = ordering.Options.OrderBy(o => o.SortOrder).ThenBy(o => o.Id).Select(o => o.Id.ToString()).ToList();
        var shipped = question.GetProperty("options").EnumerateArray().ToList();
        shipped.Count.Should().Be(6);

        // (a) every option ships — the shuffle is a permutation, nothing is dropped.
        var shippedIds = shipped.Select(option => option.GetProperty("id").GetString()).ToList();
        shippedIds.OrderBy(id => id, StringComparer.Ordinal).Should().Equal(bankOrder.OrderBy(id => id, StringComparer.Ordinal));

        // (b) the payload order IS the shared deterministic display shuffle (pure
        //     function of the question id — stable across re-downloads/re-parses).
        var expectedOrder = CMS.Application.Common.OrderingSemantics
            .ShuffledForDisplay(ordering.Id.ToString(), ordering.Options.OrderBy(o => o.SortOrder).ThenBy(o => o.Id).ToList(), option => option.Id)
            .Select(option => option.Id.ToString());
        shippedIds.Should().Equal(expectedOrder);

        // (c) the payload NEVER equals the authoring order (the answer key) for this
        //     6-option fixture — the shuffle is not the identity for a known seed.
        shippedIds.Should().NotEqual(bankOrder);

        // (d) the letters are display-indexed (A..F in payload order) — the bank
        //     letters ('A'+SortOrder) are the key and never ride the payload.
        for (var i = 0; i < shipped.Count; i++)
            shipped[i].GetProperty("letter").GetString().Should().Be(((char)('A' + i)).ToString());
    }
}
