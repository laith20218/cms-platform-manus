using Amazon.S3;
using Amazon.S3.Model;
using Amazon.Runtime;
using CMS.Application.Interfaces;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.Logging;

namespace CMS.Infrastructure.Services;

/// <summary>
/// W14.5 (Phase A) — B2 presigned URL service. Generates temporary presigned GET URLs
/// for Backblaze B2 object keys and resolves stored question-image references
/// (bare object keys or <c>b2://bucket/key</c> URIs) into fetchable URLs.
/// </summary>
/// <remarks>
/// Mirrors the S3StorageService client construction (same <c>Storage:S3:*</c> config,
/// path-style addressing for mixed-case B2 buckets, WHEN_REQUIRED checksums) but is
/// deliberately GRACEFUL where S3StorageService fails closed: presigned image URLs are
/// a read-path nicety, so a missing storage configuration must never fail a question
/// read (the exact incident class W14.5 fixes). Presigning is computed locally by the
/// AWS SDK (SigV4) — <see cref="CreatePresignedUrlAsync"/> performs no network I/O.
/// </remarks>
public sealed class B2PresignedUrlService : IPresignedUrlService
{
    private const string B2UriScheme = "b2://";
    private static readonly TimeSpan DefaultExpiry = TimeSpan.FromMinutes(60);
    private static readonly TimeSpan MaxExpiry = TimeSpan.FromDays(7);

    private readonly IAmazonS3? _client;
    private readonly string _bucketName;
    private readonly TimeSpan _expiry;
    private readonly ILogger<B2PresignedUrlService> _logger;
    private readonly System.Net.Http.HttpClient? _httpClient;
    private bool _warnedDisabled; // log-once guard (benign race: worst case a duplicate warning)

    public B2PresignedUrlService(
        IConfiguration configuration,
        ILogger<B2PresignedUrlService> logger,
        System.Net.Http.IHttpClientFactory? httpClientFactory = null)
    {
        _logger = logger;
        _httpClient = httpClientFactory?.CreateClient("offline-image-inline");
        _bucketName = configuration["Storage:S3:BucketName"] ?? string.Empty;
        var endpoint = configuration["Storage:S3:Endpoint"];
        var region = configuration["Storage:S3:Region"];
        var accessKey = configuration["Storage:S3:AccessKey"];
        var secretKey = configuration["Storage:S3:SecretKey"];

        _expiry = configuration["Storage:S3:PresignExpiryMinutes"] is { } rawMinutes
            && int.TryParse(rawMinutes, out var minutes)
            ? TimeSpan.FromMinutes(Math.Clamp(minutes, 1, (int)MaxExpiry.TotalMinutes))
            : DefaultExpiry;

        if (string.IsNullOrWhiteSpace(endpoint) ||
            string.IsNullOrWhiteSpace(region) ||
            string.IsNullOrWhiteSpace(accessKey) ||
            string.IsNullOrWhiteSpace(secretKey) ||
            string.IsNullOrWhiteSpace(_bucketName))
        {
            // Graceful by design (see class remarks): resolution degrades to passthrough
            // with a log-once warning instead of failing reads at construction time.
            _client = null;
            return;
        }

        _client = new AmazonS3Client(accessKey, secretKey, new AmazonS3Config
        {
            ServiceURL = endpoint.TrimEnd('/'),
            AuthenticationRegion = region,
            // B2 bucket names may be mixed-case (e.g. CMSmedia) — path-style addressing
            // is the correct (and B2-supported) form. Same rationale as S3StorageService.
            ForcePathStyle = true,
            // Same R2/B2 compatibility guard as S3StorageService: keeps the SDK from
            // emitting checksum headers some S3-compatible providers reject.
            RequestChecksumCalculation = RequestChecksumCalculation.WHEN_REQUIRED,
            ResponseChecksumValidation = ResponseChecksumValidation.WHEN_REQUIRED
        });
    }

    /// <inheritdoc />
    public Task<string> CreatePresignedUrlAsync(string objectKey, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(objectKey))
            throw new ArgumentException("Object key must be provided.", nameof(objectKey));
        if (_client is null)
            throw new InvalidOperationException(
                "Storage S3 configuration must be supplied for presigned URL generation");

        return Task.FromResult(_client.GetPreSignedURL(BuildGetRequest(_bucketName, objectKey.TrimStart('/'))));
    }

    /// <inheritdoc />
    public Task<string?> ResolveImageUrlAsync(string? storedValue, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(storedValue))
            return Task.FromResult(storedValue);

        // Absolute URLs (current production contract: public https bucket URLs) and
        // inline data/blob values pass through untouched.
        if (storedValue.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
            storedValue.StartsWith("https://", StringComparison.OrdinalIgnoreCase) ||
            storedValue.StartsWith("data:", StringComparison.OrdinalIgnoreCase) ||
            storedValue.StartsWith("blob:", StringComparison.OrdinalIgnoreCase))
            return Task.FromResult<string?>(storedValue);

        try
        {
            // b2://bucket/key — explicit bucket reference; anything else is a bare
            // object key resolved against the configured bucket.
            var bucket = _bucketName;
            var key = storedValue.Trim().TrimStart('/');
            if (storedValue.StartsWith(B2UriScheme, StringComparison.OrdinalIgnoreCase))
            {
                var remainder = storedValue[B2UriScheme.Length..].Trim('/');
                var separator = remainder.IndexOf('/');
                if (separator <= 0)
                {
                    _logger.LogWarning(
                        "W14.5: stored image value '{Value}' is an unresolvable b2:// URI (no object key) — returned unchanged",
                        storedValue);
                    return Task.FromResult<string?>(storedValue);
                }
                bucket = remainder[..separator];
                key = remainder[(separator + 1)..];
            }

            if (_client is null)
            {
                if (!_warnedDisabled)
                {
                    _warnedDisabled = true;
                    _logger.LogWarning(
                        "W14.5: Storage:S3 configuration is absent — image references such as '{Value}' cannot be presigned and are returned unchanged",
                        storedValue);
                }
                return Task.FromResult<string?>(storedValue);
            }

            return Task.FromResult<string?>(_client.GetPreSignedURL(BuildGetRequest(bucket, key)));
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex,
                "W14.5: presigned URL resolution failed for stored image value '{Value}' — returning the stored value unchanged",
                storedValue);
            return Task.FromResult<string?>(storedValue);
        }
    }

    private GetPreSignedUrlRequest BuildGetRequest(string bucket, string key) => new()
    {
        BucketName = bucket,
        Key = key,
        Expires = DateTime.UtcNow.Add(_expiry),
        Verb = HttpVerb.GET
    };

    /// <summary>
    /// F3 (2026-12) — the offline inlining fetch. Presigned URLs expire, so the
    /// offline envelope needs the actual bytes. Bare keys / b2:// URIs stream
    /// straight off the S3 client; absolute http(s) URLs go through HttpClient;
    /// data: URLs decode without any I/O. Unknown extensions (no MIME) and blobs
    /// return null — the caller omits the image instead of failing the package.
    /// </summary>
    public async Task<OfflineImageBytes?> FetchImageBytesAsync(string? storedValue, long maxBytes, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(storedValue) || maxBytes <= 0)
            return null;

        var value = storedValue.Trim();
        try
        {
            if (value.StartsWith("data:", StringComparison.OrdinalIgnoreCase))
            {
                // data:[&lt;mime&gt;][;base64],&lt;payload&gt; — the only unauthenticated-source form we accept
                // verbatim (it is already inline content, not a fetch).
                var comma = value.IndexOf(',');
                if (comma <= 5) return null;
                var meta = value[5..comma].Split(';', StringSplitOptions.RemoveEmptyEntries);
                var mime = meta.FirstOrDefault() ?? string.Empty;
                var isBase64 = meta.Any(static part => part.Equals("base64", StringComparison.OrdinalIgnoreCase));
                var payload = value[(comma + 1)..];
                byte[]? inlineBytes;
                try
                {
                    inlineBytes = isBase64 ? System.Convert.FromBase64String(payload) : System.Text.Encoding.UTF8.GetBytes(Uri.UnescapeDataString(payload));
                }
                catch (FormatException)
                {
                    return null; // malformed base64 payload — omit the image
                }
                if (inlineBytes is null || inlineBytes.Length == 0 || inlineBytes.Length > maxBytes) return null;
                return new OfflineImageBytes(inlineBytes, string.IsNullOrWhiteSpace(mime) ? "image/png" : mime);
            }

            var mimeType = ImageMimeTypeFor(value);
            if (mimeType is null) return null;

            byte[] bytes;
            if (value.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
                value.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
            {
                if (_httpClient is null) return null;
                // GetAsync with HttpCompletionOption.ResponseHeadersRead + a bounded
                // read: a huge object must never be buffered wholesale.
                using var response = await _httpClient.GetAsync(value, HttpCompletionOption.ResponseHeadersRead, ct);
                if (!response.IsSuccessStatusCode) return null;
                if (response.Content.Headers.ContentLength is { } length && length > maxBytes) return null;
                await using var stream = await response.Content.ReadAsStreamAsync(ct);
                bytes = await ReadBoundedAsync(stream, maxBytes, ct);
            }
            else if (TryResolveObjectReference(value, out var bucket, out var key))
            {
                if (_client is null) return null;
                using var response = await _client.GetObjectAsync(new GetObjectRequest
                {
                    BucketName = bucket,
                    Key = key,
                }, ct);
                if (response.ContentLength is > 0 and var size && size > maxBytes) return null;
                await using var stream = response.ResponseStream;
                bytes = await ReadBoundedAsync(stream, maxBytes, ct);
            }
            else
            {
                return null;
            }

            if (bytes.Length == 0 || bytes.Length > maxBytes) return null;
            return new OfflineImageBytes(bytes, mimeType);
        }
        catch (Exception ex)
        {
            // Graceful by design (mirrors ResolveImageUrlAsync): an unfetchable
            // image omits from the offline package; it never fails the download.
            _logger.LogWarning(ex,
                "F3: offline image inlining fetch failed for stored value '{Value}' — the image will be omitted from the package",
                storedValue);
            return null;
        }
    }

    /// <summary>Image MIME sniffing by reference extension; null = not an inlineable image.</summary>
    private static string? ImageMimeTypeFor(string reference)
    {
        var clean = reference.Split('?', '#')[0];
        var dot = clean.LastIndexOf('.');
        if (dot < 0) return null;
        return clean[dot..].ToLowerInvariant() switch
        {
            ".png" => "image/png",
            ".jpg" or ".jpeg" => "image/jpeg",
            ".gif" => "image/gif",
            ".webp" => "image/webp",
            ".svg" => "image/svg+xml",
            _ => null,
        };
    }

    /// <summary>Splits a bare object key or <c>b2://bucket/key</c> URI; false for anything else.</summary>
    private bool TryResolveObjectReference(string value, out string bucket, out string key)
    {
        bucket = _bucketName;
        key = value.TrimStart('/');
        if (value.StartsWith(B2UriScheme, StringComparison.OrdinalIgnoreCase))
        {
            var remainder = value[B2UriScheme.Length..].Trim('/');
            var separator = remainder.IndexOf('/');
            if (separator <= 0) return false;
            bucket = remainder[..separator];
            key = remainder[(separator + 1)..];
        }
        return !string.IsNullOrWhiteSpace(bucket) && !string.IsNullOrWhiteSpace(key);
    }

    /// <summary>Reads at most <paramref name="maxBytes"/>+1 bytes: the +1 makes an overrun detectable.</summary>
    private static async Task<byte[]> ReadBoundedAsync(System.IO.Stream stream, long maxBytes, CancellationToken ct)
    {
        var buffer = new byte[Math.Min(maxBytes + 1, 81920)];
        await using var output = new System.IO.MemoryStream();
        int read;
        while ((read = await stream.ReadAsync(buffer, ct)) > 0)
        {
            await output.WriteAsync(buffer.AsMemory(0, read), ct);
            if (output.Length > maxBytes) return Array.Empty<byte>(); // over budget — signal omit
        }
        return output.ToArray();
    }
}
