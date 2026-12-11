using CMS.Application.DTOs.Offline;
using CMS.Application.Interfaces;
using CMS.Domain.Entities;
using CMS.Domain.Enums;

namespace CMS.Application.Handlers.Offline;

/// <summary>
/// The ONE implementation of the offline question STUDENT-surface serialization
/// (F3 content-complete payload): text + HTML, options (+ their HTML/images,
/// Ordering display-shuffled with re-derived letters), explanation, matching
/// prompts/targets (pairs map stripped — grading key), reference, paragraph
/// tag, year, tags, and images INLINED as bounded, deduplicated data: URLs.
///
/// Extracted from <see cref="OfflineHandlers"/> (2026-12, offline practice
/// follow-up) so the contentVersion 2 exam package and the contentVersion 3
/// PRACTICE package share exactly one serializer for the student surface —
/// the practice handler layers the offline ANSWER KEY on top of this output.
/// Behavior is byte-identical to the previous private method (the existing
/// OfflinePackageContentTests keep passing unchanged).
/// </summary>
internal sealed class OfflineQuestionContentBuilder
{
    /// <summary>F3 — per-image inline cap (raw bytes, before base64): a question image is content, not a media file.</summary>
    internal const long MaxImageBytes = 1024 * 1024;

    /// <summary>F3 — per-question inline cap and per-package inline cap across all images.</summary>
    internal const long MaxImageBytesPerQuestion = 2 * 1024 * 1024;
    internal const long MaxImageBytesPerPackage = 8 * 1024 * 1024;

    private readonly IPresignedUrlService _presignedUrls;

    public OfflineQuestionContentBuilder(IPresignedUrlService presignedUrls)
    {
        _presignedUrls = presignedUrls;
    }

    /// <summary>
    /// Builds the content-complete student surface of the given questions.
    /// Images are deduplicated per package (one fetch per distinct reference —
    /// the fetch cache serves question AND option images) and bounded (per-image
    /// 1 MiB, per-question 2 MiB, per-package 8 MiB raw bytes, debited by EVERY
    /// embed — question images AND option images): an unfetchable or oversized
    /// image of either kind is OMITTED and counted in OmittedImageCount (the
    /// count covers option images too — an omission is never silent), and the
    /// package never fails because of a missing image.
    /// </summary>
    public async Task<List<OfflineQuestionDto>> BuildAsync(List<Question> questions, CancellationToken ct)
    {
        // Deduplicate image fetches per package: the same reference (question image
        // or option image) is fetched once; every EMBED still debits the budgets.
        var inlineCache = new Dictionary<string, string?>();

        var packageImageBudget = MaxImageBytesPerPackage;

        async Task<string?> InlineDataUrlAsync(string? reference, long budget)
        {
            if (string.IsNullOrWhiteSpace(reference)) return null;
            if (inlineCache.TryGetValue(reference, out var cached)) return cached;
            var fetchCap = Math.Min(budget, MaxImageBytes);
            var fetched = await _presignedUrls.FetchImageBytesAsync(reference, fetchCap, ct);
            var dataUrl = fetched is null
                ? null
                : $"data:{fetched.MediaType};base64,{Convert.ToBase64String(fetched.Bytes)}";
            // Only FULL-cap fetch results are cacheable: a null produced by a
            // budget-shrunk cap is a budget artifact, not a property of the
            // reference — a later embed with a fresh budget must re-fetch.
            if (fetchCap == MaxImageBytes)
            {
                inlineCache[reference] = dataUrl;
            }
            return dataUrl;
        }

        var result = new List<OfflineQuestionDto>(questions.Count);
        foreach (var q in questions)
        {
            var questionImageBudget = MaxImageBytesPerQuestion;
            var images = new List<OfflineImageDto>();
            var omittedImageCount = 0;

            foreach (var image in q.Images.OrderBy(i => i.SortOrder))
            {
                var budget = Math.Min(questionImageBudget, packageImageBudget);
                var dataUrl = await InlineDataUrlAsync(image.ImageUrl, budget);
                // A cached fetch is bounded by MaxImageBytes at fetch time; the
                // EMBED must still fit the remaining per-question/package budget.
                if (!TryEmbedInlineImage(dataUrl, budget, images, image, ref questionImageBudget, ref packageImageBudget))
                {
                    omittedImageCount++;
                }
            }

            OfflineMatchingDto? matching = null;
            if (q.Type == QuestionType.Matching && !string.IsNullOrWhiteSpace(q.MatchingJson))
            {
                try
                {
                    var payload = CMS.Domain.ValueObjects.MatchingPayload.Deserialize(q.MatchingJson);
                    if (payload is not null)
                    {
                        // STUDENT surface: prompts + targets; the pairs map is a grading
                        // key and is deliberately NOT mapped into the offline payload
                        // (the PRACTICE handler layers it back inside the encrypted
                        // answer key — the owner decision for immediate feedback).
                        matching = new OfflineMatchingDto(
                            payload.Prompts.OrderBy(p => p.SortOrder).Select(p => new OfflineMatchingItemDto(p.Id.ToString(), p.Text, p.SortOrder)).ToList(),
                            payload.Targets.OrderBy(t => t.SortOrder).Select(t => new OfflineMatchingItemDto(t.Id.ToString(), t.Text, t.SortOrder)).ToList(),
                            payload.AllowMultiMap,
                            payload.PromptNumbering,
                            payload.TargetNumbering);
                    }
                }
                catch (Exception)
                {
                    // A malformed MatchingJson omits the matching payload for THIS
                    // question only — the rest of the package stays valid.
                    matching = null;
                }
            }

            var optionDtos = new List<OfflineOptionDto>();
            // Decision A (2026-12, review finding C2) — an Ordering question's payload
            // options are serialized in the DETERMINISTIC DISPLAY SHUFFLE (seeded by
            // the question id), and the payload letters are re-derived from the DISPLAY
            // index: the bank order and the bank letters ARE the answer key, and the
            // decrypted payload is readable inside the exam WebView — shipping them
            // verbatim would leak the correct sequence exactly like shipping
            // IsCorrect would for MCQ (the Matching pairs map is stripped for the same
            // reason). The shuffle is a pure function of the question id, so the same
            // question always presents the same order, and knowing it reveals nothing
            // about the authoring order. Every other type keeps the bank order/letters.
            var isOrdering = q.Type == QuestionType.Ordering;
            var orderedOptions = isOrdering
                ? CMS.Application.Common.OrderingSemantics.ShuffledForDisplay(q.Id.ToString(), q.Options, option => option.Id)
                : q.Options.OrderBy(o => o.SortOrder).ToList();
            var displayIndex = 0;
            foreach (var option in orderedOptions)
            {
                var optionLetter = isOrdering
                    ? CMS.Application.Common.OrderingSemantics.DisplayLetter(displayIndex++)
                    : option.OptionLetter;
                // F3 — option images ride the SAME bounded inline pipeline as question
                // images: budgeted per question/package (every embed debits), fetched
                // once per reference, and an unfetchable/oversized/blank option image
                // is COUNTED in OmittedImageCount — never a silent null (a null value
                // means "no image intended" and stays uncounted, as before).
                string? optionImageUrl = null;
                if (option.ImageUrl is not null && string.IsNullOrWhiteSpace(option.ImageUrl))
                {
                    omittedImageCount++; // a whitespace-only reference is broken content, counted
                }
                else if (!string.IsNullOrWhiteSpace(option.ImageUrl))
                {
                    var budget = Math.Min(questionImageBudget, packageImageBudget);
                    var dataUrl = await InlineDataUrlAsync(option.ImageUrl, budget);
                    if (dataUrl is null || !TryMeasureInlineBytes(dataUrl, out var rawBytes) || rawBytes <= 0 || rawBytes > budget)
                    {
                        omittedImageCount++;
                    }
                    else
                    {
                        questionImageBudget -= rawBytes;
                        packageImageBudget -= rawBytes;
                        optionImageUrl = dataUrl;
                    }
                }
                optionDtos.Add(new OfflineOptionDto(
                    option.Id,
                    optionLetter,
                    option.Text,
                    option.TextHtml,
                    optionImageUrl));
            }

            result.Add(new OfflineQuestionDto(
                q.Id,
                q.Text,
                q.TextHtml,
                q.Type.ToString(),
                q.Difficulty.ToString(),
                q.Year,
                q.Tags,
                q.ParagraphTag,
                q.Reference,
                q.Explanation,
                q.ExplanationHtml,
                matching,
                optionDtos,
                images,
                omittedImageCount));
        }
        return result;
    }

    /// <summary>F3 — embeds one inline question image into the payload when it fits the remaining budgets; false → omit + count.</summary>
    private static bool TryEmbedInlineImage(
        string? dataUrl,
        long budget,
        List<OfflineImageDto> images,
        QuestionImage image,
        ref long questionImageBudget,
        ref long packageImageBudget)
    {
        if (dataUrl is null || !TryMeasureInlineBytes(dataUrl, out var rawBytes) || rawBytes <= 0 || rawBytes > budget)
            return false;
        questionImageBudget -= rawBytes;
        packageImageBudget -= rawBytes;
        images.Add(new OfflineImageDto(image.Id.ToString(), dataUrl, image.AltText, image.Caption, image.SortOrder));
        return true;
    }

    /// <summary>F3 — measures the raw byte count of a data: URL (the pre-base64 payload length).</summary>
    private static bool TryMeasureInlineBytes(string dataUrl, out long rawBytes)
    {
        rawBytes = 0;
        if (string.IsNullOrWhiteSpace(dataUrl)) return false;
        var comma = dataUrl.IndexOf(',', StringComparison.Ordinal);
        if (comma < 0 || !dataUrl.StartsWith("data:", StringComparison.Ordinal)) return false;
        var base64 = dataUrl[(comma + 1)..];
        // Base64 decodes to ~3 bytes per 4 characters (padding-tolerant).
        rawBytes = base64.Length / 4 * 3 - (base64.EndsWith("==", StringComparison.Ordinal) ? 2 : base64.EndsWith("=", StringComparison.Ordinal) ? 1 : 0);
        return rawBytes >= 0;
    }
}
