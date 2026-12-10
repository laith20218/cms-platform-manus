using FluentAssertions;
using Microsoft.Extensions.Configuration;
using Moq;
using CMS.Application.Commands.Auth;
using CMS.Application.DTOs.Auth;
using CMS.Application.Handlers.Auth;
using CMS.Application.Interfaces;
using CMS.Domain.Entities;
using CMS.Domain.Enums;

namespace CMS.Tests.Unit.Handlers;

/// <summary>
/// Native session exchange (Owner decision, offline follow-up) — the handler's
/// full decision battery: happy path (24-hour access-only session, NO refresh
/// token anywhere on the response contract), and every rejection class
/// (blank inputs, invalid/expired web token, dead web session, banned account,
/// archived account, unknown student).
/// </summary>
public class NativeSessionExchangeTests
{
    private static readonly Guid StudentId = Guid.NewGuid();
    private static readonly Guid WebSessionId = Guid.NewGuid();
    private const string Installation = "shell-0123456789abcdef0123456789abcdef";

    private readonly Mock<ISessionService> _sessions = new();
    private readonly Mock<ITokenService> _tokens = new();
    private readonly Mock<IStudentRepository> _students = new();
    private readonly IConfiguration _configuration = new ConfigurationBuilder()
        .AddInMemoryCollection(new Dictionary<string, string?>())
        .Build();

    private Student _student = ActiveStudent();

    private NativeSessionExchangeCommandHandler Handler() =>
        new(_sessions.Object, _tokens.Object, _students.Object, _configuration);

    private static Student ActiveStudent()
    {
        var student = Student.Create("0991234567", "hashed_password_123", "أحمد العبد الله");
        student.VerifyPhone();
        return student;
    }

    private void SetupValidWebToken(Student? student = null)
    {
        _student = student ?? ActiveStudent();
        student = _student;
        _tokens.Setup(t => t.ValidateIdentity(It.IsAny<string>()))
            .Returns(new ValidatedTokenIdentity(StudentId.ToString(), WebSessionId, 3, Installation));
        _sessions.Setup(s => s.IsActiveAsync(WebSessionId, 3, Installation, It.IsAny<CancellationToken>()))
            .ReturnsAsync(true);
        _students.Setup(r => r.GetByIdAsync(StudentId, It.IsAny<CancellationToken>())).ReturnsAsync(student);
        _sessions.Setup(s => s.CreateAsync(
                It.IsAny<Guid>(), It.IsAny<string>(), It.IsAny<string>(), It.IsAny<string>(),
                It.IsAny<string?>(), It.IsAny<CancellationToken>(), It.IsAny<string?>(), It.IsAny<string?>()))
            .ReturnsAsync(new SessionTokenPair("access", "refresh", Guid.NewGuid(), DateTime.UtcNow.AddDays(7), 7));
        _tokens.Setup(t => t.GenerateNativeSessionToken(
                It.IsAny<Guid>(), It.IsAny<string>(), It.IsAny<string>(), It.IsAny<Guid>(),
                It.IsAny<string>(), It.IsAny<int>()))
            .Returns("native-access-token");
    }

    [Fact]
    public async Task HappyPath_IssuesAccessOnlySession_WithTrue24HourExpiry()
    {
        SetupValidWebToken();

        var result = await Handler().Handle(
            new NativeSessionExchangeCommand("web-jwt", Installation, "Pixel 8"), CancellationToken.None);

        // The approved contract: access-only token, Bearer, TRUE 24-hour lifetime
        // (default config — no NativeSessionExpiryHours override here).
        result.AccessToken.Should().Be("native-access-token");
        result.TokenType.Should().Be("Bearer");
        result.ExpiresIn.Should().Be(24 * 3600);
        result.StudentId.Should().Be(_student.Id);
        _tokens.Verify(t => t.GenerateNativeSessionToken(
            _student.Id, _student.Phone, Roles.Student, It.IsAny<Guid>(), Installation, 7), Times.Once);
    }

    [Fact]
    public void TheResponseContract_NeverCarriesRefreshToken()
    {
        // Owner requirement #22: no refresh token is returned unless the approved design
        // requires one — it does not. Assert the CONTRACT itself: no property named like a
        // refresh token may exist on NativeSessionResponse.
        typeof(NativeSessionResponse).GetProperties()
            .Select(p => p.Name.ToLowerInvariant())
            .Should().NotContain(p => p.Contains("refresh"));
    }

    [Fact]
    public async Task BlankInputs_AreRejected()
    {
        var act = async () => await Handler().Handle(
            new NativeSessionExchangeCommand(" ", " ", null), CancellationToken.None);
        await act.Should().ThrowAsync<UnauthorizedAccessException>();
    }

    [Fact]
    public async Task InvalidOrExpiredWebToken_IsRejected()
    {
        _tokens.Setup(t => t.ValidateIdentity(It.IsAny<string>())).Returns((ValidatedTokenIdentity?)null);
        var act = async () => await Handler().Handle(
            new NativeSessionExchangeCommand("bad-or-expired-web-jwt", Installation, null), CancellationToken.None);
        await act.Should().ThrowAsync<UnauthorizedAccessException>();
        _students.Verify(r => r.GetByIdAsync(It.IsAny<Guid>(), It.IsAny<CancellationToken>()), Times.Never);
    }

    [Fact]
    public async Task DeadOrRevokedWebSession_IsRejected()
    {
        _tokens.Setup(t => t.ValidateIdentity(It.IsAny<string>()))
            .Returns(new ValidatedTokenIdentity(StudentId.ToString(), WebSessionId, 3, Installation));
        _sessions.Setup(s => s.IsActiveAsync(WebSessionId, 3, Installation, It.IsAny<CancellationToken>()))
            .ReturnsAsync(false);

        var act = async () => await Handler().Handle(
            new NativeSessionExchangeCommand("web-jwt", Installation, null), CancellationToken.None);
        await act.Should().ThrowAsync<UnauthorizedAccessException>();
        _sessions.Verify(s => s.CreateAsync(
            It.IsAny<Guid>(), It.IsAny<string>(), It.IsAny<string>(), It.IsAny<string>(),
            It.IsAny<string?>(), It.IsAny<CancellationToken>(), It.IsAny<string?>(), It.IsAny<string?>()), Times.Never);
    }

    [Fact]
    public async Task DifferentInstallationFromValidatedWebToken_IsRejected()
    {
        SetupValidWebToken();

        var act = async () => await Handler().Handle(
            new NativeSessionExchangeCommand("web-jwt", "different-installation", null), CancellationToken.None);

        await act.Should().ThrowAsync<UnauthorizedAccessException>();
        _sessions.Verify(s => s.CreateAsync(
            It.IsAny<Guid>(), It.IsAny<string>(), It.IsAny<string>(), It.IsAny<string>(),
            It.IsAny<string?>(), It.IsAny<CancellationToken>(), It.IsAny<string?>(), It.IsAny<string?>()), Times.Never);
    }

    [Fact]
    public async Task UnknownStudent_IsRejected()
    {
        _tokens.Setup(t => t.ValidateIdentity(It.IsAny<string>()))
            .Returns(new ValidatedTokenIdentity(StudentId.ToString(), WebSessionId, 3, Installation));
        _sessions.Setup(s => s.IsActiveAsync(It.IsAny<Guid>(), It.IsAny<int>(), It.IsAny<string>(), It.IsAny<CancellationToken>()))
            .ReturnsAsync(true);
        _students.Setup(r => r.GetByIdAsync(It.IsAny<Guid>(), It.IsAny<CancellationToken>())).ReturnsAsync((Student?)null);

        var act = async () => await Handler().Handle(
            new NativeSessionExchangeCommand("web-jwt", Installation, null), CancellationToken.None);
        await act.Should().ThrowAsync<UnauthorizedAccessException>();
    }

    [Fact]
    public async Task BannedAccount_IsRejected()
    {
        var banned = ActiveStudent();
        banned.Ban("مخالفة", null);
        SetupValidWebToken(banned);

        var act = async () => await Handler().Handle(
            new NativeSessionExchangeCommand("web-jwt", Installation, null), CancellationToken.None);
        await act.Should().ThrowAsync<UnauthorizedAccessException>();
    }

    [Fact]
    public async Task ArchivedAccount_IsRejected()
    {
        var archived = ActiveStudent();
        archived.Archive();
        SetupValidWebToken(archived);

        var act = async () => await Handler().Handle(
            new NativeSessionExchangeCommand("web-jwt", Installation, null), CancellationToken.None);
        await act.Should().ThrowAsync<UnauthorizedAccessException>();
    }

    [Fact]
    public async Task HappyPath_CreatesStudentSession_WithTheExchangedInstallation()
    {
        SetupValidWebToken();

        await Handler().Handle(
            new NativeSessionExchangeCommand("web-jwt", Installation, "Pixel 8"), CancellationToken.None);

        // A REAL session row is created through the normal rules (device binding +
        // installation validation happen inside CreateAsync) — exchange is a session,
        // not just a token.
        _sessions.Verify(s => s.CreateAsync(
            _student.Id, It.IsAny<string>(), Roles.Student, Installation, "Pixel 8",
            It.IsAny<CancellationToken>(), It.IsAny<string?>(), It.IsAny<string?>()), Times.Once);
    }

    [Fact]
    public async Task ConfiguredLifetime_IsHonouredAndClamped()
    {
        SetupValidWebToken();
        var configuration = new ConfigurationBuilder()
            .AddInMemoryCollection(new Dictionary<string, string?> { ["Jwt:NativeSessionExpiryHours"] = "48" })
            .Build();
        var handler = new NativeSessionExchangeCommandHandler(_sessions.Object, _tokens.Object, _students.Object, configuration);

        var result = await handler.Handle(
            new NativeSessionExchangeCommand("web-jwt", Installation, null), CancellationToken.None);
        result.ExpiresIn.Should().Be(48 * 3600);

        var tooBig = new ConfigurationBuilder()
            .AddInMemoryCollection(new Dictionary<string, string?> { ["Jwt:NativeSessionExpiryHours"] = "100" })
            .Build();
        var clamped = await new NativeSessionExchangeCommandHandler(_sessions.Object, _tokens.Object, _students.Object, tooBig)
            .Handle(new NativeSessionExchangeCommand("web-jwt", Installation, null), CancellationToken.None);
        clamped.ExpiresIn.Should().Be(48 * 3600);
    }
}
