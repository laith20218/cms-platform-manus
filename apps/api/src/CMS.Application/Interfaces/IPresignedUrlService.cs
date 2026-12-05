namespace CMS.Application.Interfaces;

/// <summary>
/// W14.5 (Phase A) — temporary presigned URLs for question images stored in Backblaze B2.
/// </summary>
public interface IPresignedUrlService
{
    /// <summary>
    /// Generates a temporary presigned GET URL for a B2 object key in the configured
    /// bucket. Presigning is computed locally (SigV4) — there is no network round-trip.
    /// </summary>
    /// <exception cref="ArgumentException">Thrown when <paramref name="objectKey"/> is empty.</exception>
    /// <exception cref="InvalidOperationException">Thrown when Storage:S3 configuration is absent.</exception>
    Task<string> CreatePresignedUrlAsync(string objectKey, CancellationToken ct = default);

    /// <summary>
    /// Resolves a stored image reference during DTO mapping:
    /// absolute <c>http(s)://</c> URLs (the current production contract — public bucket
    /// URLs composed client-side by admin-web) and inline <c>data:</c>/<c>blob:</c> values
    /// pass through unchanged; bare object keys and <c>b2://bucket/key</c> URIs are replaced
    /// with a freshly generated presigned URL. Unresolvable values degrade to the ORIGINAL
    /// value — resolution must never fail a read request.
    /// </summary>
    Task<string?> ResolveImageUrlAsync(string? storedValue, CancellationToken ct = default);

    /// <summary>
    /// F3 (2026-12) — fetches the raw bytes of a stored image reference for offline
    /// inlining (the offline package must render images with NO network, so presigned
    /// URLs — which expire — are useless inside the envelope). Returns null when the
    /// reference cannot be fetched, is not an image (unknown MIME), or exceeds
    /// <paramref name="maxBytes"/>: inlining degrades to OMITTING that image, never to
    /// failing the package download.
    /// </summary>
    Task<OfflineImageBytes?> FetchImageBytesAsync(string? storedValue, long maxBytes, CancellationToken ct = default);
}

/// <summary>The fetched image: bytes + resolved MIME type (both required for a data: URL).</summary>
public sealed record OfflineImageBytes(byte[] Bytes, string MediaType);
