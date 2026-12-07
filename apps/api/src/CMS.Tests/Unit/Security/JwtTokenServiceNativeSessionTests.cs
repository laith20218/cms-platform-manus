using System.IdentityModel.Tokens.Jwt;
using System.Security.Claims;
using FluentAssertions;
using Microsoft.Extensions.Configuration;
using Microsoft.IdentityModel.Tokens;
using CMS.Application.Interfaces;
using CMS.Infrastructure.Security;

namespace CMS.Tests.Unit.Security;

/// <summary>
/// JwtTokenService native-session surface (Owner decision, offline follow-up):
/// the access-only native token carries the SAME validated claim shape as a normal
/// access token (sub/sid/installation_id/tv) with the dedicated native lifetime
/// (default 24 hours, clamped 1–48), and ValidateIdentity returns the validated
/// identity — or null for invalid, malformed, or expired tokens.
/// </summary>
public class JwtTokenServiceNativeSessionTests
{
    private const string Secret = "unit-test-signing-key-0123456789abcdef";
    private const string Issuer = "CMS";
    private const string Audience = "CMS-Users";
    private static readonly Guid UserId = Guid.NewGuid();
    private static readonly Guid SessionId = Guid.NewGuid();
    private const string Installation = "shell-0123456789abcdef0123456789abcdef";

    private static IConfiguration Config(string? nativeHours = null)
    {
        var values = new Dictionary<string, string?>
        {
            ["Jwt:Secret"] = Secret,
            ["Jwt:Issuer"] = Issuer,
            ["Jwt:Audience"] = Audience
        };
        if (nativeHours is not null) values["Jwt:NativeSessionExpiryHours"] = nativeHours;
        return new ConfigurationBuilder().AddInMemoryCollection(values).Build();
    }

    private static JwtTokenService Service(string? nativeHours = null) => new(Config(nativeHours));

    [Fact]
    public void NativeSessionToken_IsValidAndCarriesTheSessionClaims()
    {
        var service = Service();
        var token = service.GenerateNativeSessionToken(UserId, "0991234567", Roles.Student, SessionId, Installation, 2);

        service.ValidateToken(token).Should().BeTrue("the native token is a fully valid bearer token");

        var identity = service.ValidateIdentity(token);
        identity.Should().NotBeNull();
        identity!.Subject.Should().Be(UserId.ToString());
        identity.SessionId.Should().Be(SessionId);
        identity.TokenVersion.Should().Be(2);
        identity.InstallationId.Should().Be(Installation);
    }

    [Fact]
    public void NativeSessionToken_DefaultLifetime_Is24Hours()
    {
        var token = Service().GenerateNativeSessionToken(UserId, "0991234567", Roles.Student, SessionId, Installation, 0);
        var jwt = new JwtSecurityTokenHandler().ReadJwtToken(token); // claims read for test inspection only

        var ttl = jwt.ValidTo - DateTime.UtcNow;
        ttl.Should().BeGreaterOrEqualTo(TimeSpan.FromHours(24).Subtract(TimeSpan.FromMinutes(1)))
            .And.BeLessOrEqualTo(TimeSpan.FromHours(24).Add(TimeSpan.FromMinutes(1)));
    }

    [Theory]
    [InlineData("1", 1)]
    [InlineData("48", 48)]
    [InlineData("100", 48)] // clamped up to the 48-hour ceiling
    [InlineData("0", 1)]    // clamped up to the 1-hour floor
    public void NativeSessionToken_LifetimeIsClamped(string configured, int expectedHours)
    {
        var token = Service(configured).GenerateNativeSessionToken(UserId, "0991234567", Roles.Student, SessionId, Installation, 0);
        var jwt = new JwtSecurityTokenHandler().ReadJwtToken(token);

        var ttl = jwt.ValidTo - DateTime.UtcNow;
        ttl.Should().BeGreaterOrEqualTo(TimeSpan.FromHours(expectedHours).Subtract(TimeSpan.FromMinutes(1)))
            .And.BeLessOrEqualTo(TimeSpan.FromHours(expectedHours).Add(TimeSpan.FromMinutes(1)));
    }

    [Fact]
    public void NativeSessionToken_DiffersFromTheShortWebAccessToken()
    {
        var service = Service();
        var web = service.GenerateAccessToken(UserId, "0991234567", Roles.Student, SessionId, Installation, 0);
        var native = service.GenerateNativeSessionToken(UserId, "0991234567", Roles.Student, SessionId, Installation, 0);
        web.Should().NotBe(native);

        var webTtl = new JwtSecurityTokenHandler().ReadJwtToken(web).ValidTo - DateTime.UtcNow;
        webTtl.Should().BeLessOrEqualTo(TimeSpan.FromHours(1), "the web access token stays short-lived (15 minutes default)");
    }

    [Fact]
    public void ValidateIdentity_ReturnsNull_ForGarbageTokens()
    {
        var service = Service();
        service.ValidateIdentity("not-a-jwt").Should().BeNull();
        service.ValidateIdentity("").Should().BeNull();
        service.ValidateIdentity(null!).Should().BeNull();
    }

    [Fact]
    public void ValidateIdentity_ReturnsNull_ForForeignSignatureTokens()
    {
        // A token signed by a DIFFERENT key must never pass as a web session.
        var foreignValues = new Dictionary<string, string?>
        {
            ["Jwt:Secret"] = "foreign-signing-key-0123456789abcdefghij",
            ["Jwt:Issuer"] = Issuer,
            ["Jwt:Audience"] = Audience
        };
        var foreignService = new JwtTokenService(new ConfigurationBuilder().AddInMemoryCollection(foreignValues).Build());
        var forged = foreignService.GenerateNativeSessionToken(UserId, "0991234567", Roles.Student, SessionId, Installation, 0);

        Service().ValidateIdentity(forged).Should().BeNull();
    }

    [Fact]
    public void ValidateIdentity_ReturnsNull_ForExpiredTokens()
    {
        // Hand-built expired token signed with the REAL key: lifetime validation must reject it.
        var key = new SymmetricSecurityKey(System.Text.Encoding.UTF8.GetBytes(Secret)) { KeyId = "v1" };
        var claims = new List<Claim>
        {
            new(JwtRegisteredClaimNames.Sub, UserId.ToString()),
            new("sid", SessionId.ToString()),
            new("tv", "1"),
            new("installation_id", Installation)
        };
        var expired = new JwtSecurityToken(
            issuer: Issuer, audience: Audience, claims: claims,
            notBefore: DateTime.UtcNow.AddHours(-2), expires: DateTime.UtcNow.AddHours(-1),
            signingCredentials: new SigningCredentials(key, SecurityAlgorithms.HmacSha256));
        var token = new JwtSecurityTokenHandler().WriteToken(expired);

        Service().ValidateIdentity(token).Should().BeNull();
    }

    [Fact]
    public void ValidateIdentity_ReturnsNull_WhenSessionClaimsAreMissing()
    {
        var key = new SymmetricSecurityKey(System.Text.Encoding.UTF8.GetBytes(Secret)) { KeyId = "v1" };
        var claims = new List<Claim> { new(JwtRegisteredClaimNames.Sub, UserId.ToString()) };
        var noSession = new JwtSecurityToken(
            issuer: Issuer, audience: Audience, claims: claims,
            expires: DateTime.UtcNow.AddHours(1),
            signingCredentials: new SigningCredentials(key, SecurityAlgorithms.HmacSha256));
        var token = new JwtSecurityTokenHandler().WriteToken(noSession);

        Service().ValidateIdentity(token).Should().BeNull("a token without sid/tv/installation claims is not an exchangeable web session");
    }
}
