using CMS.Application.Common;
using FluentAssertions;

namespace CMS.Tests.Unit.Common;

/// <summary>
/// Decision A (2026-12) — the shared Ordering semantics every grading surface and
/// payload builder consumes. Pure-function tests: determinism, permutation
/// validity, order preservation, and the display-shuffle/letter contract.
/// </summary>
public sealed class OrderingSemanticsTests
{
    private static readonly Guid QuestionId = Guid.Parse("11111111-1111-1111-1111-111111111111");

    [Fact]
    public void ParseOrderedIds_JsonArray_PreservesOrderAndDuplicates()
    {
        var a = Guid.NewGuid();
        var b = Guid.NewGuid();
        var parsed = OrderingSemantics.ParseOrderedIds($"[\"{a}\",\"{b}\",\"{a}\"]");
        parsed.Should().Equal(a, b, a); // order AND duplicates preserved — validity is the caller's decision
    }

    [Fact]
    public void ParseOrderedIds_CommaFallback_PreservesOrder_AndJunkBecomesEmpty()
    {
        var a = Guid.NewGuid();
        var b = Guid.NewGuid();
        OrderingSemantics.ParseOrderedIds($"{a}, {b}").Should().Equal(a, b);
        OrderingSemantics.ParseOrderedIds("not-a-guid").Should().Equal(Guid.Empty); // kept in place so the caller rejects it
        OrderingSemantics.ParseOrderedIds("").Should().BeEmpty();
    }

    [Fact]
    public void IsValidPermutation_RejectsMissing_Duplicate_Unknown_AndExtraElements()
    {
        var ids = new List<Guid> { Guid.NewGuid(), Guid.NewGuid(), Guid.NewGuid() };
        OrderingSemantics.IsValidPermutation(ids, ids).Should().BeTrue();
        OrderingSemantics.IsValidPermutation(ids.Take(2).ToList(), ids).Should().BeFalse(); // missing
        OrderingSemantics.IsValidPermutation(new List<Guid> { ids[0], ids[0], ids[1] }, ids).Should().BeFalse(); // duplicated
        OrderingSemantics.IsValidPermutation(new List<Guid> { ids[0], ids[1], Guid.NewGuid() }, ids).Should().BeFalse(); // unknown/extra
        OrderingSemantics.IsValidPermutation(new List<Guid>(), ids).Should().BeFalse(); // empty
    }

    [Fact]
    public void MatchesExpectedSequence_ExactOrderWins_AnyRearrangementLoses()
    {
        var expected = new List<Guid> { Guid.NewGuid(), Guid.NewGuid(), Guid.NewGuid() };
        OrderingSemantics.MatchesExpectedSequence(expected, expected).Should().BeTrue();
        OrderingSemantics.MatchesExpectedSequence(new List<Guid> { expected[1], expected[0], expected[2] }, expected).Should().BeFalse();
        // Same items, different order — the Decision A invariant.
        OrderingSemantics.MatchesExpectedSequence(expected.AsEnumerable().Reverse().ToList(), expected).Should().BeFalse();
    }

    [Fact]
    public void ShuffledForDisplay_IsDeterministic_APurePermutation_AndNotTheInputOrder()
    {
        // Six fixed ids whose FNV-1a display order differs from the authoring order.
        var options = new List<(Guid Id, string Text)>
        {
            (Guid.Parse("10000000-0000-0000-0000-000000000001"), "خطوة 1"),
            (Guid.Parse("20000000-0000-0000-0000-000000000002"), "خطوة 2"),
            (Guid.Parse("30000000-0000-0000-0000-000000000003"), "خطوة 3"),
            (Guid.Parse("40000000-0000-0000-0000-000000000004"), "خطوة 4"),
            (Guid.Parse("50000000-0000-0000-0000-000000000005"), "خطوة 5"),
            (Guid.Parse("60000000-0000-0000-0000-000000000006"), "خطوة 6"),
        };

        var first = OrderingSemantics.ShuffledForDisplay(QuestionId.ToString(), options, option => option.Id);
        var second = OrderingSemantics.ShuffledForDisplay(QuestionId.ToString(), options, option => option.Id);

        first.Should().Equal(second); // deterministic — stable across calls (restarts, re-parses)
        first.Select(option => option.Id).Should().NotEqual(options.Select(option => option.Id)); // not the authoring order
        first.Select(option => option.Id).OrderBy(id => id).Should().Equal(options.Select(option => option.Id).OrderBy(id => id)); // a permutation
        // A different seed may legitimately produce a different order — the shuffle
        // is seed-scoped, so two surfaces never share a presentation by accident.
        var otherSeed = OrderingSemantics.ShuffledForDisplay("99999999-9999-9999-9999-999999999999", options, option => option.Id);
        otherSeed.Select(option => option.Id).Should().NotEqual(first.Select(option => option.Id));
    }

    [Fact]
    public void DisplayLetter_IsThePayloadIndexLetter_NeverTheBankLetter()
    {
        OrderingSemantics.DisplayLetter(0).Should().Be("A");
        OrderingSemantics.DisplayLetter(3).Should().Be("D");
    }
}
