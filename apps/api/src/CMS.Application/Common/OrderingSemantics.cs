using System.Text;
using System.Text.Json;

namespace CMS.Application.Common;

/// <summary>
/// Decision A (2026-12, owner-approved) — Ordering questions: the student's selected
/// SEQUENCE is the answer. These shared semantics keep every grading surface
/// (offline sync, the exam engine, practice, the question player) and every
/// student-facing payload builder in lockstep:
///
///  - The EXPECTED sequence is the question's options in AUTHORING order
///    (<see cref="Entities.QuestionOption.SortOrder"/>, Id tie-break). Per-option
///    IsCorrect flags are NOT part of the Ordering contract — the arrangement of
///    ALL options is the answer — so no authoring change is needed for existing rows.
///  - A submitted answer is an ORDERED list of option ids. The parser preserves
///    order AND duplicates (so validation can reject duplicates instead of
///    silently corrupting a sequence — the set-graded types dedup deliberately;
///    Ordering must not).
///  - A VALID answer is a permutation of ALL of the question's option ids:
///    missing, duplicated, unknown or extra elements are INVALID and rejected
///    with a clear reason — never graded on a guessed shape.
///  - A valid answer in the WRONG order is graded INCORRECT (persisted as a
///    wrong attempt), never rejected — "the same items in a different order must
///    be graded differently".
///  - Student-facing payloads never ship the authoring order for an unanswered
///    Ordering question: the DISPLAY order is a deterministic shuffle
///    (FNV-1a of "<see cref="seed"/>:<optionId>", tie-break by option id), and
///    the payload letters are re-derived from the DISPLAY index — the bank
///    letter ('A'+SortOrder) IS the answer key otherwise. The shuffle is a pure
///    function of the seed, so it is stable across restarts/re-parses, and it is
///    independent of the expected sequence (knowing the shuffle reveals nothing
///    about the authoring order).
/// </summary>
public static class OrderingSemantics
{
    /// <summary>
    /// Parses a submitted Ordering answer into an ordered id list. Accepts the JSON
    /// array form ("["id","id"]") and the legacy comma-separated fallback, PRESERVING
    /// order and duplicates (validity is the caller's decision). Junk entries parse
    /// to <see cref="Guid.Empty"/> and are kept in place so the caller rejects them.
    /// </summary>
    public static List<Guid> ParseOrderedIds(string submitted)
    {
        if (string.IsNullOrWhiteSpace(submitted)) return new List<Guid>();
        List<string>? raw = null;
        try
        {
            raw = JsonSerializer.Deserialize<List<string>>(submitted.Trim());
        }
        catch (JsonException)
        {
            // Existing client contracts submit one GUID directly (or a comma list) — parse below.
        }
        if (raw is null)
        {
            raw = submitted.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).ToList();
        }
        return raw.Select(value => Guid.TryParse(value.Trim(), out var id) ? id : Guid.Empty).ToList();
    }

    /// <summary>Serializes an ordered id list to the stored/transmitted JSON array form (order preserved).</summary>
    public static string SerializeOrderedIds(IEnumerable<Guid> ids, JsonSerializerOptions? options = null) =>
        JsonSerializer.Serialize(ids.Select(id => id.ToString()).ToList(), options);

    /// <summary>
    /// True when the submitted list is a PERMUTATION of the available ids: same
    /// count, no duplicates, no unknown ids (missing and extra both fail here).
    /// </summary>
    public static bool IsValidPermutation(IReadOnlyList<Guid> submitted, IReadOnlyList<Guid> availableIds)
    {
        if (submitted.Count == 0 || submitted.Count != availableIds.Count) return false;
        var available = new HashSet<Guid>(availableIds);
        var seen = new HashSet<Guid>();
        foreach (var id in submitted)
        {
            if (id == Guid.Empty || !available.Contains(id) || !seen.Add(id)) return false;
        }
        return true;
    }

    /// <summary>
    /// Grades a submitted sequence against the expected sequence. A non-permutation
    /// is NOT graded here (the caller rejects it first); a valid permutation grades
    /// by exact element-wise order.
    /// </summary>
    public static bool MatchesExpectedSequence(IReadOnlyList<Guid> submitted, IReadOnlyList<Guid> expected) =>
        submitted.Count == expected.Count && submitted.SequenceEqual(expected);

    /// <summary>
    /// The deterministic DISPLAY shuffle for student-facing payloads: a stable sort
    /// of the options by FNV-1a-32 of "<paramref name="seed"/>:<optionId>"
    /// (tie-break by option id string). Pure function of the seed — identical on
    /// every call, independent of the authoring order.
    /// </summary>
    public static List<T> ShuffledForDisplay<T>(string seed, IEnumerable<T> options, Func<T, Guid> idSelector) =>
        options
            .OrderBy(option => Fnv1a32($"{seed}:{idSelector(option)}"))
            .ThenBy(option => idSelector(option).ToString(), StringComparer.Ordinal)
            .ToList();

    /// <summary>The display letter for a payload position (A, B, C, …) — never the bank letter for Ordering.</summary>
    public static string DisplayLetter(int displayIndex) => ((char)('A' + displayIndex)).ToString();

    /// <summary>FNV-1a 32-bit (unsigned wrap-around, matching the Android client's shuffle hash).</summary>
    private static uint Fnv1a32(string value)
    {
        unchecked
        {
            uint hash = 0x811c9dc5;
            foreach (var b in Encoding.UTF8.GetBytes(value))
            {
                hash ^= b;
                hash *= 0x01000193;
            }
            return hash;
        }
    }
}
