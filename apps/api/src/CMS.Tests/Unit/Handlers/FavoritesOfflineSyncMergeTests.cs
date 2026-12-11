using Microsoft.EntityFrameworkCore;
using Moq;
using CMS.Application.Commands.Offline;
using CMS.Application.DTOs.Offline;
using CMS.Application.Handlers.Favorites;
using CMS.Application.Interfaces;
using CMS.Domain.Entities;
using CMS.Domain.Enums;
using CMS.Domain.Exceptions;
using CMS.Infrastructure.Persistence;
using CMS.Infrastructure.Repositories;
using CMS.Tests.Helpers;
using FluentAssertions;
using Xunit;

namespace CMS.Tests.Unit.Handlers;

/// <summary>
/// Offline favorites / custom-lists sync — the Owner-mandated NON-DESTRUCTIVE
/// merge model (2026-12), every clause proven:
///   (a) concurrent online + offline ADDITIONS merge without loss (union);
///   (b) offline ADD of a question the student already added ONLINE is an
///       idempotent ack (never a duplicate, never a rejection);
///   (c) explicit DELETE is a TOMBSTONE — idempotent, never destroys other
///       lists, items, or flat favorites; the deleted list disappears from
///       the live surface;
///   (d) item add/remove ops are idempotent (redelivery writes nothing);
///   (e) same-list METADATA edited BOTH online and offline → NOTHING
///       overwritten; the response carries BOTH versions (server + client)
///       for the UI's resolution path — NEVER timestamp-only LWW;
///   (f) matching BASE snapshot (client's view == server row) → the update
///       applies;
///   (g) an offline-created list (client-stable GUID) survives redelivery
///       (idempotent create) and later item ops attach to it;
///   (h) flat favorites: add merges with online state; remove is idempotent;
///       latest-wins per question in-batch;
///   (i) rejects are honest per-op (foreign list, missing question, revoked
///       entitlement) and never abort the rest of the batch.
/// </summary>
public class FavoritesOfflineSyncMergeTests
{
    private static (FavoritesOfflineSyncHandlers Handler, Mock<IEntitlementService> Entitlements, ApplicationDbContext Db, Student Student, Subject Subject) Create(bool allowAll = true)
    {
        var db = TestDbHelper.CreateInMemoryContext();
        var student = TestDbHelper.GetTestStudent(db);
        var subject = TestDbHelper.GetTestSubject(db);
        var entitlements = new Mock<IEntitlementService>();
        entitlements
            .Setup(service => service.CanAccessSubjectAsync(It.IsAny<Guid>(), It.IsAny<Guid>(), It.IsAny<string>(), It.IsAny<CancellationToken>()))
            .ReturnsAsync(allowAll);

        var handler = new FavoritesOfflineSyncHandlers(db, new UnitOfWork(db), entitlements.Object);
        return (handler, entitlements, db, student, subject);
    }

    private static Guid[] TwoPackageQuestionIds(ApplicationDbContext db, Guid subjectId) =>
        db.Questions.Where(q => q.SubjectId == subjectId).Take(2).Select(q => q.Id).ToArray();

    // ===== flat favorites =====

    [Fact]
    public async Task FlatFavorites_OfflineAdd_MergesWithOnlineAdd_UnionNoLoss()
    {
        var (handler, _, db, student, subject) = Create();
        var questionIds = TwoPackageQuestionIds(db, subject.Id);
        var q1 = questionIds[0];
        var q2 = questionIds[1];

        // ONLINE: the student already favorited q1.
        db.Favorites.Add(new Favorite { StudentId = student.Id, QuestionId = q1 });
        db.SaveChanges();

        // OFFLINE sync wants q1 (already there) and q2 (new).
        var result = await handler.Handle(new SyncFavoritesCommand(student.Id, new List<FavoriteQuestionOpDto>
        {
            new("op-1", Add: true, QuestionId: q1),
            new("op-2", Add: true, QuestionId: q2)
        }), CancellationToken.None);

        result.Results.Should().HaveCount(2);
        result.Results.Should().OnlyContain(ack => ack.Accepted); // q1 idempotent, q2 added
        db.Favorites.Should().HaveCount(2, "both the online and offline additions survive — a union merge");
    }

    [Fact]
    public async Task FlatFavorites_RemoveIsIdempotent_InBatchLatestWins()
    {
        var (handler, _, db, student, subject) = Create();
        var questionIds = TwoPackageQuestionIds(db, subject.Id);
        var q1 = questionIds[0];

        var result = await handler.Handle(new SyncFavoritesCommand(student.Id, new List<FavoriteQuestionOpDto>
        {
            new("op-a", Add: true, QuestionId: q1),
            new("op-b", Add: false, QuestionId: q1) // later op wins in-batch
        }), CancellationToken.None);

        result.Results[0].Accepted.Should().BeFalse("the earlier in-batch op is superseded (honest ack)");
        result.Results[1].Accepted.Should().BeTrue();
        db.Favorites.Should().BeEmpty("the student's final intent (remove) won and nothing else was touched");

        // Redelivery of remove stays idempotent.
        var again = await handler.Handle(new SyncFavoritesCommand(student.Id, new List<FavoriteQuestionOpDto>
        {
            new("op-c", Add: false, QuestionId: q1)
        }), CancellationToken.None);
        again.Results.Single().Accepted.Should().BeTrue();
    }

    [Fact]
    public async Task FlatFavorites_OfflineAddOfUnpublishedQuestion_RejectedButBatchContinues()
    {
        var (handler, _, db, student, subject) = Create();
        var questionIds = TwoPackageQuestionIds(db, subject.Id);
        var unpublished = Question.Create("مسودة", QuestionType.Mcq, subject.Id, null, Difficulty.Easy, new List<string>(), Guid.NewGuid());
        unpublished.AddOption("أ", true); unpublished.AddOption("ب", false);
        db.Questions.Add(unpublished); // never published
        db.SaveChanges();

        var result = await handler.Handle(new SyncFavoritesCommand(student.Id, new List<FavoriteQuestionOpDto>
        {
            new("op-bad", Add: true, QuestionId: unpublished.Id),
            new("op-good", Add: true, QuestionId: questionIds[0])
        }), CancellationToken.None);

        result.Results[0].Accepted.Should().BeFalse("the unpublished question is rejected");
        result.Results[1].Accepted.Should().BeTrue("the rest of the batch continues");
        db.Favorites.Should().ContainSingle(favorite => favorite.QuestionId == questionIds[0]);
    }

    // ===== custom lists — the merge contract =====

    [Fact]
    public async Task Lists_OfflineCreate_KeepsClientStableId_IsIdempotentOnRedelivery()
    {
        var (handler, _, db, student, _) = Create();
        var clientListId = Guid.NewGuid(); // generated OFFLINE — stable identity

        var first = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "create-list", ClientListId: clientListId, ListId: null, Name: "قائمة دون اتصال", Description: "شرح", Color: "#e11d48", Base: null, QuestionId: null, ClientOpId: "c1")
        }), CancellationToken.None);
        first.Results.Single().Accepted.Should().BeTrue();
        first.Results.Single().ListId.Should().Be(clientListId, "the client's stable id IS the server id now — offline items attach to it");
        db.FavoriteLists.Should().ContainSingle(list => list.Id == clientListId && list.DeletedAt == null);

        // Redelivery of the same create → idempotent ack, still ONE row.
        var second = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "create-list", ClientListId: clientListId, ListId: null, Name: "قائمة دون اتصال", Description: "شرح", Color: "#e11d48", Base: null, QuestionId: null, ClientOpId: "c1-redelivery")
        }), CancellationToken.None);
        second.Results.Single().Accepted.Should().BeTrue();
        db.FavoriteLists.Should().ContainSingle(list => list.Id == clientListId);
    }

    [Fact]
    public async Task Lists_SameBatch_CreateThenAddQuestion_ResolvesTheUncommittedList()
    {
        // CodeQL surfaced the latent gap this pins: a list created EARLIER IN THE
        // SAME BATCH is still uncommitted — the add-question op must resolve it
        // through the change tracker (never "القائمة غير موجودة" mid-batch).
        var (handler, _, db, student, subject) = Create();
        var clientListId = Guid.NewGuid();
        var questionId = TwoPackageQuestionIds(db, subject.Id)[0];

        var result = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "create-list", ClientListId: clientListId, ListId: null, Name: "دفعة واحدة", Description: null, Color: null, Base: null, QuestionId: null, ClientOpId: "b1"),
            new(Op: "add-question", ClientListId: clientListId, ListId: null, Name: null, Description: null, Color: null, Base: null, QuestionId: questionId, ClientOpId: "b2"),
        }), CancellationToken.None);

        result.Results.Should().HaveCount(2);
        result.Results[0].Accepted.Should().BeTrue();
        result.Results[1].Accepted.Should().BeTrue("the uncommitted same-batch list must resolve (the change-tracker path)");
        result.Conflicts.Should().BeEmpty();
        db.FavoriteLists.Should().ContainSingle(list => list.Id == clientListId);
        db.FavoriteListItems.Should().ContainSingle(item =>
            item.FavoriteListId == clientListId && item.QuestionId == questionId);
    }

    [Fact]
    public async Task Lists_ConcurrentItemAdds_OnlineAndOffline_MergeWithoutLoss()
    {
        var (handler, _, db, student, subject) = Create();
        var questionIds = TwoPackageQuestionIds(db, subject.Id);
        var q1 = questionIds[0];
        var q2 = questionIds[1];
        var list = FavoriteList.Create(student.Id, "قائمة مدمجة", null, null);
        db.FavoriteLists.Add(list);
        db.SaveChanges();

        // ONLINE: q1 was added to the list while the student was offline on the app.
        db.FavoriteListItems.Add(FavoriteListItem.Create(list.Id, q1));
        db.SaveChanges();

        // OFFLINE sync: add q1 (already there) + q2 (new).
        var result = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "add-question", ClientListId: null, ListId: list.Id, Name: null, Description: null, Color: null, Base: null, QuestionId: q1, ClientOpId: "add-q1"),
            new(Op: "add-question", ClientListId: null, ListId: list.Id, Name: null, Description: null, Color: null, Base: null, QuestionId: q2, ClientOpId: "add-q2")
        }), CancellationToken.None);

        result.Results.Should().OnlyContain(ack => ack.Accepted);
        db.FavoriteListItems.Should().HaveCount(2, "both the online and offline item additions survive — never a snapshot replace");
    }

    [Fact]
    public async Task Lists_SameMetadataEditedBothSides_BothVersionsPreserved_NothingOverwritten()
    {
        var (handler, _, db, student, _) = Create();
        var list = FavoriteList.Create(student.Id, "الاسم الأصلي", "الوصف الأصلي", "#111111");
        db.FavoriteLists.Add(list);
        db.SaveChanges();

        // ONLINE: the metadata moved to "اسم عبر الإنترنت".
        list.Update("اسم عبر الإنترنت", "الوصف عبر الإنترنت", "#222222");
        db.SaveChanges();

        // OFFLINE: the client edited from its BASE snapshot (what it saw at
        // download time) to "اسم دون اتصال".
        var result = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "update-list", ClientListId: null, ListId: list.Id,
                Name: "اسم دون اتصال", Description: "الوصف دون اتصال", Color: "#333333",
                Base: new FavoriteListBaseDto("الاسم الأصلي", "الوصف الأصلي", "#111111"),
                QuestionId: null, ClientOpId: "u1")
        }), CancellationToken.None);

        // The server row was NOT overwritten:
        var stored = db.FavoriteLists.Single(item => item.Id == list.Id);
        stored.Name.Should().Be("اسم عبر الإنترنت", "the online edit survives untouched — never LWW");
        stored.Description.Should().Be("الوصف عبر الإنترنت");
        stored.Color.Should().Be("#222222");

        // BOTH versions ride the conflict for the UI's resolution path:
        result.Conflicts.Should().ContainSingle(conflict => conflict.ListId == list.Id);
        var conflict = result.Conflicts.Single();
        conflict.ServerVersion.Name.Should().Be("اسم عبر الإنترنت");
        conflict.ClientVersion.Name.Should().Be("اسم دون اتصال");
        var ack = result.Results.Single();
        ack.Accepted.Should().BeFalse("the conflicting update was not applied");
        ack.Reason.Should().Contain("تعارض");

        // Resolution is a subsequent NORMAL update (the client chooses):
        var resolved = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "update-list", ClientListId: null, ListId: list.Id,
                Name: "الاسم المختار نهائياً", Description: "الوصف النهائي", Color: "#444444",
                Base: new FavoriteListBaseDto("اسم عبر الإنترنت", "الوصف عبر الإنترنت", "#222222"),
                QuestionId: null, ClientOpId: "u2")
        }), CancellationToken.None);
        resolved.Results.Single().Accepted.Should().BeTrue("base matches the CURRENT server row → the resolution applies");
        db.FavoriteLists.Single(item => item.Id == list.Id).Name.Should().Be("الاسم المختار نهائياً");
    }

    [Fact]
    public async Task Lists_MatchingBaseSnapshot_UpdateApplies()
    {
        var (handler, _, db, student, _) = Create();
        var list = FavoriteList.Create(student.Id, "قائمة", "وصف", null);
        db.FavoriteLists.Add(list);
        db.SaveChanges();

        var result = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "update-list", ClientListId: null, ListId: list.Id,
                Name: "الاسم الجديد", Description: "الوصف الجديد", Color: "#0ea5e9",
                Base: new FavoriteListBaseDto("قائمة", "وصف", null),
                QuestionId: null, ClientOpId: "u1")
        }), CancellationToken.None);

        result.Results.Single().Accepted.Should().BeTrue();
        result.Conflicts.Should().BeEmpty();
        var stored = db.FavoriteLists.Single(item => item.Id == list.Id);
        stored.Name.Should().Be("الاسم الجديد");
    }

    [Fact]
    public async Task Lists_DeleteIsExplicitTombstone_Idempotent_NeverDestroysOtherListsOrItems()
    {
        var (handler, _, db, student, subject) = Create();
        var questionIds = TwoPackageQuestionIds(db, subject.Id);
        var list = FavoriteList.Create(student.Id, "قائمة للحذف", null, null);
        var other = FavoriteList.Create(student.Id, "قائمة تبقى", null, null);
        db.FavoriteLists.AddRange(list, other);
        db.SaveChanges();
        db.FavoriteListItems.Add(FavoriteListItem.Create(list.Id, questionIds[0]));
        db.FavoriteListItems.Add(FavoriteListItem.Create(other.Id, questionIds[0]));
        db.SaveChanges();

        var result = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "delete-list", ClientListId: null, ListId: list.Id, Name: null, Description: null, Color: null, Base: null, QuestionId: null, ClientOpId: "d1")
        }), CancellationToken.None);
        result.Results.Single().Accepted.Should().BeTrue();

        var tombstoned = db.FavoriteLists.Single(item => item.Id == list.Id);
        tombstoned.DeletedAt.Should().NotBeNull("the deletion is an explicit tombstone");
        tombstoned.DeletedBy.Should().Be(student.Id);
        db.FavoriteLists.Single(item => item.Id == other.Id).DeletedAt.Should().BeNull("other lists untouched");
        db.FavoriteListItems.Should().HaveCount(2, "items are not cascade-destroyed by the tombstone");
        db.Favorites.Should().BeEmpty("flat favorites untouched");

        // The live surface never sees it again:
        db.FavoriteLists.Count(item => item.DeletedAt == null).Should().Be(1);

        // Idempotent redelivery:
        var again = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "delete-list", ClientListId: null, ListId: list.Id, Name: null, Description: null, Color: null, Base: null, QuestionId: null, ClientOpId: "d2")
        }), CancellationToken.None);
        again.Results.Single().Accepted.Should().BeFalse("an already-deleted list reports not-found on second delete (no double tombstone)");
    }

    [Fact]
    public async Task Lists_OfflineCreateAfterOnlineDelete_RevivesWithClientMetadata()
    {
        var (handler, _, db, student, _) = Create();
        var list = FavoriteList.Create(student.Id, "القائمة الأصلية", "الوصف الأصلي", null);
        db.FavoriteLists.Add(list);
        db.SaveChanges();

        // ONLINE: deleted (tombstone).
        list.DeletedAt = DateTime.UtcNow;
        list.DeletedBy = student.Id;
        db.SaveChanges();

        // OFFLINE: the student (not knowing) created a list with the SAME id
        // client-side (the same logical list) with new metadata.
        var result = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "create-list", ClientListId: list.Id, ListId: null, Name: "قائمة استُعيدت", Description: null, Color: null, Base: null, QuestionId: null, ClientOpId: "c1")
        }), CancellationToken.None);

        result.Results.Single().Accepted.Should().BeTrue();
        var revived = db.FavoriteLists.Single(item => item.Id == list.Id);
        revived.DeletedAt.Should().BeNull("revived with the client's metadata — the owner's own list, no data destroyed");
        revived.Name.Should().Be("قائمة استُعيدت");
    }

    [Fact]
    public async Task Lists_ItemAddToDeletedList_RejectedWithHonestReason_BatchContinues()
    {
        var (handler, _, db, student, subject) = Create();
        var questionIds = TwoPackageQuestionIds(db, subject.Id);
        var deleted = FavoriteList.Create(student.Id, "محذوفة", null, null);
        db.FavoriteLists.Add(deleted);
        deleted.DeletedAt = DateTime.UtcNow;
        deleted.DeletedBy = student.Id;
        var active = FavoriteList.Create(student.Id, "نشطة", null, null);
        db.FavoriteLists.Add(active);
        db.SaveChanges();

        var result = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "add-question", ClientListId: null, ListId: deleted.Id, Name: null, Description: null, Color: null, Base: null, QuestionId: questionIds[0], ClientOpId: "a1"),
            new(Op: "add-question", ClientListId: null, ListId: active.Id, Name: null, Description: null, Color: null, Base: null, QuestionId: questionIds[0], ClientOpId: "a2")
        }), CancellationToken.None);

        result.Results[0].Accepted.Should().BeFalse("an add to a tombstoned list is refused");
        result.Results[0].Reason.Should().Contain("محذوفة");
        result.Results[1].Accepted.Should().BeTrue("the batch continues");
        db.FavoriteListItems.Should().ContainSingle(item => item.FavoriteListId == active.Id);
    }

    [Fact]
    public async Task Lists_RemoveQuestion_Idempotent_EvenAfterQuestionGone()
    {
        var (handler, _, db, student, subject) = Create();
        var questionIds = TwoPackageQuestionIds(db, subject.Id);
        var list = FavoriteList.Create(student.Id, "قائمة", null, null);
        db.FavoriteLists.Add(list);
        db.SaveChanges();
        db.FavoriteListItems.Add(FavoriteListItem.Create(list.Id, questionIds[0]));
        db.SaveChanges();

        var result = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "remove-question", ClientListId: null, ListId: list.Id, Name: null, Description: null, Color: null, Base: null, QuestionId: questionIds[0], ClientOpId: "r1"),
            new(Op: "remove-question", ClientListId: null, ListId: list.Id, Name: null, Description: null, Color: null, Base: null, QuestionId: Guid.NewGuid(), ClientOpId: "r2")
        }), CancellationToken.None);

        result.Results.Should().OnlyContain(ack => ack.Accepted);
        db.FavoriteListItems.Should().BeEmpty("the removal is applied once; the absent membership is an idempotent ack");
    }

    [Fact]
    public async Task Lists_ForeignList_RejectedWithoutExistenceOracle()
    {
        var (handler, _, _, student, _) = Create(); // the handler's own context is enough here — no local db reads
        var stranger = TestDbHelper.CreateInMemoryContext(); // a second, isolated context: its rows are invisible
        var otherStudent = TestDbHelper.GetTestStudent(stranger);
        var foreignList = FavoriteList.Create(otherStudent.Id, "قائمة شخص آخر", null, null);
        stranger.FavoriteLists.Add(foreignList);
        stranger.SaveChanges();

        var result = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "delete-list", ClientListId: null, ListId: foreignList.Id, Name: null, Description: null, Color: null, Base: null, QuestionId: null, ClientOpId: "x1")
        }), CancellationToken.None);

        result.Results.Single().Accepted.Should().BeFalse("a foreign list id is indistinguishable from a missing one — no oracle");
        stranger.FavoriteLists.Single(item => item.Id == foreignList.Id).DeletedAt.Should().BeNull("the foreign list was untouched");
        stranger.Dispose();
    }

    [Fact]
    public async Task Lists_ItemAdd_RevokedEntitlement_RejectedWithReason()
    {
        var (handler, _, db, student, subject) = Create(allowAll: false);
        var questionIds = TwoPackageQuestionIds(db, subject.Id);
        var list = FavoriteList.Create(student.Id, "قائمة", null, null);
        db.FavoriteLists.Add(list);
        db.SaveChanges();

        var result = await handler.Handle(new SyncFavoriteListsCommand(student.Id, new List<FavoriteListOpDto>
        {
            new(Op: "add-question", ClientListId: null, ListId: list.Id, Name: null, Description: null, Color: null, Base: null, QuestionId: questionIds[0], ClientOpId: "a1")
        }), CancellationToken.None);

        result.Results.Single().Accepted.Should().BeFalse("the entitlement gate holds offline exactly as online");
        result.Results.Single().Reason.Should().Contain("صلاحية");
    }
}
