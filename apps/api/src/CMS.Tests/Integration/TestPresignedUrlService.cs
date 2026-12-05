using CMS.Application.Interfaces;

namespace CMS.Tests.Integration;

/// <summary>
/// F3 (2026-12) — the offline-package integration tests' image service: every
/// fetch inlines a tiny deterministic PNG (a 1x1 transparent pixel) so the
/// content-completeness assertions can verify data: URL inlining end to end,
/// and per-image caps can be exercised by requesting a reference with the
/// "too-big" marker. Non-image-shaped references return null (omitted).
/// </summary>
public sealed class TestPresignedUrlService : IPresignedUrlService
{
    /// <summary>A real 1x1 transparent PNG (67 bytes) — decodable by any image tool.</summary>
    public static readonly byte[] TinyPng = Convert.FromBase64String(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==");

    /// <summary>References containing this marker exceed any cap (bytes.Length returns maxBytes+1).</summary>
    public const string TooBigMarker = "too-big";

    public Task<string> CreatePresignedUrlAsync(string objectKey, CancellationToken ct = default) =>
        Task.FromResult($"https://presigned.test/{objectKey}");

    public Task<string?> ResolveImageUrlAsync(string? storedValue, CancellationToken ct = default) =>
        Task.FromResult<string?>(storedValue);

    public Task<OfflineImageBytes?> FetchImageBytesAsync(string? storedValue, long maxBytes, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(storedValue)) return Task.FromResult<OfflineImageBytes?>(null);
        if (storedValue.Contains(TooBigMarker, StringComparison.Ordinal))
            return Task.FromResult<OfflineImageBytes?>(new OfflineImageBytes(new byte[maxBytes + 1], "image/png")); // over budget
        if (storedValue.StartsWith("data:", StringComparison.OrdinalIgnoreCase))
            return Task.FromResult<OfflineImageBytes?>(null); // passthrough handled by the real service; tests use keys
        return Task.FromResult<OfflineImageBytes?>(new OfflineImageBytes(TinyPng, "image/png"));
    }
}
