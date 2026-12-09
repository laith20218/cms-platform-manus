using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using CMS.Application.Interfaces;
using CMS.Domain.Entities;
using Microsoft.EntityFrameworkCore;

namespace CMS.Infrastructure.Services;

public sealed class OfflinePackageLifecycleService : IOfflinePackageLifecycleService
{
    private readonly IApplicationDbContext _db;
    private readonly IOfflinePackageCryptoService _crypto;

    public OfflinePackageLifecycleService(IApplicationDbContext db, IOfflinePackageCryptoService crypto)
    {
        _db = db;
        _crypto = crypto;
    }

    public async Task<OfflineEncryptedPackage> IssueAsync(
        Guid studentId,
        string installationId,
        int contentVersion,
        string idempotencyKey,
        IReadOnlyList<Guid> allowedSubjects,
        DateTime expiresAt,
        ReadOnlyMemory<byte> plaintext,
        string? devicePublicKeySpki = null,
        CancellationToken ct = default)
    {
        if (studentId == Guid.Empty || string.IsNullOrWhiteSpace(installationId) || string.IsNullOrWhiteSpace(idempotencyKey))
            throw new ArgumentException("Student, installation and idempotency key are required");
        var idempotencyHash = HashIdempotency(studentId, installationId, contentVersion, idempotencyKey);
        var existing = await _db.OfflinePackageRecords.AsNoTracking()
            .SingleOrDefaultAsync(x => x.StudentId == studentId && x.IdempotencyHash == idempotencyHash, ct);
        if (existing is not null)
        {
            if (existing.Status != "active" || existing.ExpiresAt <= DateTime.UtcNow) throw new InvalidOperationException("Offline package is revoked or expired");
            return Deserialize(existing);
        }

        var issuedAt = DateTime.UtcNow;
        var envelope = _crypto.Encrypt(studentId, installationId, contentVersion, allowedSubjects, issuedAt, expiresAt, plaintext.Span, devicePublicKeySpki);
        var record = new OfflinePackageRecord(envelope.Manifest.PackageId)
        {
            StudentId = studentId,
            InstallationId = installationId,
            ContentVersion = contentVersion,
            IdempotencyHash = idempotencyHash,
            ManifestJson = JsonSerializer.Serialize(envelope.Manifest),
            CiphertextBase64Url = envelope.CiphertextBase64Url,
            TagBase64Url = envelope.TagBase64Url,
            WrappedKeyBase64Url = envelope.WrappedKeyBase64Url,
            KeyReleaseToken = envelope.KeyReleaseToken,
            IssuedAt = envelope.Manifest.IssuedAt,
            ExpiresAt = envelope.Manifest.ExpiresAt,
            Status = "active"
        };
        await _db.OfflinePackageRecords.AddAsync(record, ct);
        await _db.OfflineKeyReleaseLogs.AddAsync(new OfflineKeyReleaseLog
        {
            PackageId = record.Id, StudentId = studentId, InstallationId = installationId,
            Action = "issued", Succeeded = true, OccurredAt = DateTime.UtcNow
        }, ct);
        await _db.SaveChangesAsync(ct);
        return envelope;
    }

    /// <summary>
    /// Marks the owner-bound package REVOKED with the CANONICAL ledger semantics the
    /// production call sites use: Status = "revoked" (never "revoked:&lt;reason&gt;" — a
    /// concatenated status is invisible to every <c>Status == "revoked"</c> consumer),
    /// RevokedAt set, and RevokedBy carrying the revocation SOURCE (student/admin) so
    /// the status surface can distinguish an ordinary student revocation from the
    /// administrator exception that authorizes immediate client-side lock+delete.
    /// The reason is recorded on the key-release log only. Idempotent: an unknown or
    /// foreign-owner package is a no-op, exactly like the production paths.
    /// </summary>
    public async Task RevokeAsync(Guid studentId, Guid packageId, string reason, string revokedBy = CMS.Domain.Entities.OfflinePackageRevocation.Student, CancellationToken ct = default)
    {
        var record = await _db.OfflinePackageRecords.SingleOrDefaultAsync(x => x.Id == packageId && x.StudentId == studentId, ct);
        if (record is null) return;
        record.Status = "revoked";
        record.RevokedAt = DateTime.UtcNow;
        record.RevokedBy = string.IsNullOrWhiteSpace(revokedBy) ? CMS.Domain.Entities.OfflinePackageRevocation.Student : revokedBy;
        await _db.OfflineKeyReleaseLogs.AddAsync(new OfflineKeyReleaseLog
        {
            PackageId = record.Id, StudentId = studentId, InstallationId = record.InstallationId,
            Action = "revoked", Succeeded = true, Reason = reason, OccurredAt = DateTime.UtcNow
        }, ct);
        await _db.SaveChangesAsync(ct);
    }

    private static string HashIdempotency(Guid studentId, string installationId, int version, string key) =>
        Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes($"{studentId:N}|{installationId}|{version}|{key}"))).ToLowerInvariant();

    private static OfflineEncryptedPackage Deserialize(OfflinePackageRecord record)
    {
        var manifest = JsonSerializer.Deserialize<OfflinePackageManifest>(record.ManifestJson)
            ?? throw new InvalidOperationException("Stored offline manifest is invalid");
        return new OfflineEncryptedPackage(manifest, record.CiphertextBase64Url, record.TagBase64Url, record.WrappedKeyBase64Url, record.KeyReleaseToken);
    }
}
