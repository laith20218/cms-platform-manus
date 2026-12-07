namespace CMS.Application.DTOs.Auth;

/// <summary>
/// Request DTOs for authentication.
/// </summary>
public record RegisterRequest(
    string Phone,
    string Password,
    string FullName,
    Guid UniversityId,
    Guid CollegeId,
    Guid AcademicYearId,
    bool AcceptTerms,
    string InstallationId
);

public record VerifyOtpRequest(
    string Phone,
    string OtpCode,
    string InstallationId
);

public record ResendOtpRequest(
    string Phone,
    string InstallationId
);

public record LoginRequest(
    string Phone,
    string Password,
    string DeviceFingerprint,
    string? DeviceName
);

public record AdminLoginRequest(
    string Email,
    string Password,
    string? TwoFactorCode,
    string? InstallationId = null
);

public record RefreshTokenRequest(
    string RefreshToken
);

public record ForgotPasswordRequest(
    string Phone
);

public record ResetPasswordRequest(
    string Phone,
    string OtpCode,
    string NewPassword
);

public record ChangePasswordRequest(
    string CurrentPassword,
    string NewPassword
);

/// <summary>
/// Response DTOs for authentication.
/// </summary>
public record AuthResponse(
    string AccessToken,
    string RefreshToken,
    string TokenType,
    int ExpiresIn,
    UserDto User,
    // PR-6 (Student Center): true when an admin force-reset the password and the student
    // must change it at next login. Optional so existing constructions (admin login, OTP
    // verify) keep compiling and default to false.
    bool MustChangePassword = false
);

public record RegisterResponse(
    Guid StudentId,
    string Phone,
    bool OtpRequired,
    int OtpExpiresIn
);

public record UserDto(
    Guid Id,
    string Phone,
    string FullName,
    string Role,
    string? AvatarUrl,
    // Offline follow-up (req. 19): the institutional student number — the watermark
    // identity clients render next to the name («غير متوفر» when null; never the phone).
    string? StudentNumber = null,
    UniversityDto? University = null,
    CollegeDto? College = null
);

public record UniversityDto(Guid Id, string NameAr);
public record CollegeDto(Guid Id, string NameAr);

public record TokenResponse(
    string AccessToken,
    string RefreshToken,
    string TokenType,
    int ExpiresIn
);
