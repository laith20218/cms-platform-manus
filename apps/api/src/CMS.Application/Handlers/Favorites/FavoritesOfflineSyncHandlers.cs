using MediatR;
using Microsoft.EntityFrameworkCore;
using CMS.Application.Commands.Offline;
using CMS.Application.DTOs.Offline;
using CMS.Domain.Entities;
using CMS.Domain.Enums;
using CMS.Domain.Exceptions;
using CMS.Application.Interfaces;

namespace CMS.Application.Handlers.Favorites;

/// <summary>
/// Offline favorites / custom-lists sync (Owner decision 2026-12 —
/// NON-DESTRUCTIVE merge). One batch endpoint pair:
///
///  - <see cref="SyncFavoritesCommand"/> — FLAT question favorite marks:
///    idempotent add/remove per question; additions made online and offline
///    MERGE (union), removals are explicit ops. Latest-wins per question
///    within one batch.
///
///  - <see cref="SyncFavoriteListsCommand"/> — CUSTOM lists:
///    create (client-stable GUID ids), metadata update with CONFLICT
///    DETECTION (the client's BASE snapshot vs the server's CURRENT row —
///    on mismatch NOTHING is overwritten and BOTH versions ride the
///    response for the UI's resolution path; never timestamp-only LWW),
///    explicit delete = TOMBSTONE (DeletedAt — the list disappears from
///    every live surface, the row is retained for the merge contract; other
///    lists and question content are untouched), and idempotent
///    add-question / remove-question membership ops.
///
/// Tests (FavoritesOfflineSyncMergeTests + integration) prove: concurrent
/// online+offline additions merge without loss; concurrent metadata edits
/// conflict → both versions preserved; deletes tombstone; deletes never
/// destroy other lists' items; item ops are idempotent on redelivery.
/// </summary>
public sealed class FavoritesOfflineSyncHandlers :
    IRequestHandler<SyncFavoritesCommand, SyncFavoritesResultDto>,
    IRequestHandler<SyncFavoriteListsCommand, SyncFavoriteListsResultDto>
{
    private const int NameMaxLength = 100;
    private const int DescriptionMaxLength = 500;
    private const int ColorMaxLength = 20;
    private const int MaxOpsPerBatch = 500;

    private readonly IApplicationDbContext _db;
    private readonly IUnitOfWork _unitOfWork;
    private readonly IEntitlementService _entitlements;

    public FavoritesOfflineSyncHandlers(IApplicationDbContext db, IUnitOfWork unitOfWork, IEntitlementService entitlements)
    {
        _db = db;
        _unitOfWork = unitOfWork;
        _entitlements = entitlements;
    }

    // =====================================================================
    // Flat favorites sync
    // =====================================================================

    public async Task<SyncFavoritesResultDto> Handle(SyncFavoritesCommand req, CancellationToken ct)
    {
        if (req.Ops.Count == 0) return new SyncFavoritesResultDto(new List<FavoriteOpAckDto>());
        if (req.Ops.Count > MaxOpsPerBatch)
            throw new DomainException("دفعة المزامنة كبيرة جداً", "FAVORITES_SYNC_BATCH_TOO_LARGE");

        // Latest-wins per question inside one batch (A→B: B is the final intent).
        var authoritative = new Dictionary<Guid, FavoriteQuestionOpDto>();
        foreach (var op in req.Ops)
            authoritative[op.QuestionId] = op;

        var results = new List<FavoriteOpAckDto>(req.Ops.Count);
        var dirty = false;

        foreach (var op in req.Ops)
        {
            if (!ReferenceEquals(op, authoritative[op.QuestionId]))
            {
                results.Add(new FavoriteOpAckDto(op.ClientOpId, false, "نسخة مكررة داخل الدفعة — اعتُمدت العملية الأحدث"));
                continue;
            }

            // The question must be published in an entitled subject (the same gate
            // as the online add); removal is permitted for ANY question id (the
            // online remove path is idempotent and never 404s on content).
            if (op.Add)
            {
                var question = await _db.Questions.AsNoTracking()
                    .Where(item => item.Id == op.QuestionId && item.Status == ContentStatus.Published)
                    .Select(item => new { item.Id, item.SubjectId })
                    .SingleOrDefaultAsync(ct);
                if (question is null)
                {
                    results.Add(new FavoriteOpAckDto(op.ClientOpId, false, "السؤال غير متاح"));
                    continue;
                }
                if (!await _entitlements.CanAccessSubjectAsync(req.StudentId, question.SubjectId, "read", ct))
                {
                    results.Add(new FavoriteOpAckDto(op.ClientOpId, false, "لا تملك صلاحية على مادة السؤال"));
                    continue;
                }
                var existing = await _db.Favorites
                    .SingleOrDefaultAsync(favorite => favorite.StudentId == req.StudentId && favorite.QuestionId == question.Id, ct);
                if (existing is not null)
                {
                    results.Add(new FavoriteOpAckDto(op.ClientOpId, true, null)); // already favorite — idempotent
                    continue;
                }
                _db.Favorites.Add(new Favorite { StudentId = req.StudentId, QuestionId = question.Id });
                dirty = true;
                results.Add(new FavoriteOpAckDto(op.ClientOpId, true, null));
            }
            else
            {
                var existing = await _db.Favorites
                    .SingleOrDefaultAsync(favorite => favorite.StudentId == req.StudentId && favorite.QuestionId == op.QuestionId, ct);
                if (existing is not null)
                {
                    _db.Favorites.Remove(existing);
                    dirty = true;
                }
                results.Add(new FavoriteOpAckDto(op.ClientOpId, true, null)); // absent = already removed — idempotent
            }
        }

        if (dirty)
            await _unitOfWork.SaveChangesAsync(ct);
        return new SyncFavoritesResultDto(results);
    }

    // =====================================================================
    // Custom lists sync — the non-destructive merge
    // =====================================================================

    public async Task<SyncFavoriteListsResultDto> Handle(SyncFavoriteListsCommand req, CancellationToken ct)
    {
        if (req.Ops.Count == 0) return new SyncFavoriteListsResultDto(new List<FavoriteListOpAckDto>(), new List<FavoriteListConflictDto>());
        if (req.Ops.Count > MaxOpsPerBatch)
            throw new DomainException("دفعة المزامنة كبيرة جداً", "FAVORITE_LISTS_SYNC_BATCH_TOO_LARGE");

        var results = new List<FavoriteListOpAckDto>(req.Ops.Count);
        var conflicts = new List<FavoriteListConflictDto>();
        var dirty = false;

        foreach (var op in req.Ops)
        {
            var clientOpId = op.ClientOpId ?? Guid.NewGuid().ToString("N");
            var targetListId = op.ListId ?? op.ClientListId ?? Guid.Empty;

            switch (op.Op)
            {
                case "create-list":
                {
                    if (op.ClientListId is null || op.ClientListId == Guid.Empty)
                    {
                        results.Add(new FavoriteListOpAckDto(clientOpId, false, null, "معرّف القائمة غير صالح"));
                        break;
                    }
                    var name = ValidateName(op.Name);
                    var description = ValidateOptional(op.Description, DescriptionMaxLength, "FAVORITE_LIST_DESCRIPTION_TOO_LONG");
                    var color = ValidateOptional(op.Color, ColorMaxLength, "FAVORITE_LIST_COLOR_TOO_LONG");

                    var colliding = await _db.FavoriteLists
                        .SingleOrDefaultAsync(list => list.Id == op.ClientListId.Value, ct);
                    if (colliding is not null)
                    {
                        if (colliding.StudentId != req.StudentId)
                        {
                            results.Add(new FavoriteListOpAckDto(clientOpId, false, null, "معرّف القائمة مستخدم بالفعل"));
                            break;
                        }
                        if (colliding.DeletedAt.HasValue)
                        {
                            // The same logical list the client re-created offline — REVIVE
                            // it with the client's metadata (non-destructive: no other
                            // student work is affected; the row is the owner's own).
                            colliding.DeletedAt = null;
                            colliding.DeletedBy = null;
                            colliding.Update(name, description, color);
                            dirty = true;
                            results.Add(new FavoriteListOpAckDto(clientOpId, true, colliding.Id, null));
                            break;
                        }
                        // Active duplicate delivery — idempotent ack (never a second list).
                        results.Add(new FavoriteListOpAckDto(clientOpId, true, colliding.Id, null));
                        break;
                    }

                    if (!await EnsureNameIsFreeAsync(req.StudentId, name, excludeListId: null, ct))
                    {
                        results.Add(new FavoriteListOpAckDto(clientOpId, false, null, "يوجد قائمة بهذا الاسم"));
                        break;
                    }

                    // The CLIENT's stable id — identity survives the offline/online boundary.
                    var list = FavoriteList.CreateWithId(op.ClientListId.Value, req.StudentId, name, description, color);
                    _db.FavoriteLists.Add(list);
                    dirty = true;
                    results.Add(new FavoriteListOpAckDto(clientOpId, true, list.Id, null));
                    break;
                }

                case "update-list":
                {
                    var list = await FindOwnedActiveListAsync(req.StudentId, targetListId, ct);
                    if (list is null)
                    {
                        results.Add(new FavoriteListOpAckDto(clientOpId, false, null, "القائمة غير موجودة"));
                        break;
                    }

                    var name = ValidateName(op.Name);
                    var description = ValidateOptional(op.Description, DescriptionMaxLength, "FAVORITE_LIST_DESCRIPTION_TOO_LONG");
                    var color = ValidateOptional(op.Color, ColorMaxLength, "FAVORITE_LIST_COLOR_TOO_LONG");

                    // CONFLICT DETECTION — the client's BASE snapshot vs the server's
                    // CURRENT row. Matching base → safe apply. Mismatch → NOTHING is
                    // overwritten; BOTH versions ride the response for the UI's
                    // resolution path (never timestamp-only last-write-wins).
                    if (op.Base is { } baseSnapshot && !BaseMatches(baseSnapshot, list))
                    {
                        conflicts.Add(new FavoriteListConflictDto(
                            list.Id,
                            new FavoriteListVersionDto(list.Name, list.Description, list.Color, list.UpdatedAt),
                            new FavoriteListVersionDto(name, description, color, DateTime.UtcNow)));
                        results.Add(new FavoriteListOpAckDto(clientOpId, false, list.Id, "تعارض — حُفظ النسختان ولم تُستبدل أي منهما"));
                        break;
                    }

                    if (name != list.Name && !await EnsureNameIsFreeAsync(req.StudentId, name, excludeListId: list.Id, ct))
                    {
                        results.Add(new FavoriteListOpAckDto(clientOpId, false, list.Id, "يوجد قائمة بهذا الاسم"));
                        break;
                    }

                    list.Update(name, description, color);
                    dirty = true;
                    results.Add(new FavoriteListOpAckDto(clientOpId, true, list.Id, null));
                    break;
                }

                case "delete-list":
                {
                    var list = await FindOwnedActiveListAsync(req.StudentId, targetListId, ct);
                    if (list is null)
                    {
                        results.Add(new FavoriteListOpAckDto(clientOpId, false, null, "القائمة غير موجودة أو محذوفة"));
                        break;
                    }
                    // TOMBSTONE (the explicit deletion op — never a hard wipe): the
                    // row stays for the merge contract; every live surface already
                    // filters DeletedAt != null. Items are NOT cascade-deleted — a
                    // revived list keeps its content; flat favorites never touched.
                    list.DeletedAt = DateTime.UtcNow;
                    list.DeletedBy = req.StudentId;
                    dirty = true;
                    results.Add(new FavoriteListOpAckDto(clientOpId, true, list.Id, null));
                    break;
                }

                case "add-question":
                {
                    if (op.QuestionId is null || op.QuestionId == Guid.Empty)
                    {
                        results.Add(new FavoriteListOpAckDto(clientOpId, false, null, "السؤال غير صالح"));
                        break;
                    }
                    var list = await FindOwnedActiveListAsync(req.StudentId, targetListId, ct);
                    if (list is null)
                    {
                        results.Add(new FavoriteListOpAckDto(clientOpId, false, null, "القائمة غير موجودة أو محذوفة"));
                        break;
                    }
                    var question = await _db.Questions.AsNoTracking()
                        .Where(item => item.Id == op.QuestionId.Value && item.Status == ContentStatus.Published)
                        .Select(item => new { item.Id, item.SubjectId })
                        .SingleOrDefaultAsync(ct);
                    if (question is null)
                    {
                        results.Add(new FavoriteListOpAckDto(clientOpId, false, list.Id, "السؤال غير متاح"));
                        break;
                    }
                    if (!await _entitlements.CanAccessSubjectAsync(req.StudentId, question.SubjectId, "read", ct))
                    {
                        results.Add(new FavoriteListOpAckDto(clientOpId, false, list.Id, "لا تملك صلاحية على مادة السؤال"));
                        break;
                    }
                    var existing = await _db.FavoriteListItems
                        .AnyAsync(item => item.FavoriteListId == list.Id && item.QuestionId == question.Id, ct);
                    if (existing)
                    {
                        results.Add(new FavoriteListOpAckDto(clientOpId, true, list.Id, null)); // idempotent
                        break;
                    }
                    _db.FavoriteListItems.Add(FavoriteListItem.Create(list.Id, question.Id));
                    dirty = true;
                    results.Add(new FavoriteListOpAckDto(clientOpId, true, list.Id, null));
                    break;
                }

                case "remove-question":
                {
                    if (op.QuestionId is null || op.QuestionId == Guid.Empty)
                    {
                        results.Add(new FavoriteListOpAckDto(clientOpId, false, null, "السؤال غير صالح"));
                        break;
                    }
                    // Removing one's OWN membership rows must stay possible for a
                    // tombstoned list too (the online remove permits it on
                    // unpublished/deleted questions for the same reason).
                    var list = await FindOwnedListAsync(req.StudentId, targetListId, ct);
                    if (list is null)
                    {
                        results.Add(new FavoriteListOpAckDto(clientOpId, false, null, "القائمة غير موجودة"));
                        break;
                    }
                    var membership = await _db.FavoriteListItems
                        .SingleOrDefaultAsync(item => item.FavoriteListId == list.Id && item.QuestionId == op.QuestionId.Value, ct);
                    if (membership is not null)
                    {
                        _db.FavoriteListItems.Remove(membership);
                        dirty = true;
                    }
                    results.Add(new FavoriteListOpAckDto(clientOpId, true, list.Id, null)); // absent = idempotent
                    break;
                }

                default:
                    results.Add(new FavoriteListOpAckDto(clientOpId, false, null, "عملية غير معروفة"));
                    break;
            }
        }

        if (dirty)
            await _unitOfWork.SaveChangesAsync(ct);
        return new SyncFavoriteListsResultDto(results, conflicts);
    }

    // ===== shared helpers (semantics identical to FavoriteListsHandlers) =====

    private async Task<FavoriteList?> FindOwnedActiveListAsync(Guid studentId, Guid listId, CancellationToken ct)
    {
        // SAME-BATCH RESOLUTION (CodeQL caught the dead createdInBatch set here):
        // a list created earlier in THIS batch is still uncommitted — a DB query
        // cannot see it — so the change tracker's local entries resolve FIRST.
        // Local is a superset of the batch's created rows (any tracked row), and
        // the DB fallback stays authoritative for everything committed.
        var local = _db.FavoriteLists.Local
            .FirstOrDefault(list => list.Id == listId && list.StudentId == studentId && list.DeletedAt == null);
        if (local is not null) return local;
        return await _db.FavoriteLists
            .FirstOrDefaultAsync(list => list.Id == listId && list.StudentId == studentId && list.DeletedAt == null, ct);
    }

    private async Task<FavoriteList?> FindOwnedListAsync(Guid studentId, Guid listId, CancellationToken ct)
    {
        // Same-batch resolution, tombstone-inclusive variant (remove-question).
        var local = _db.FavoriteLists.Local
            .FirstOrDefault(list => list.Id == listId && list.StudentId == studentId);
        if (local is not null) return local;
        return await _db.FavoriteLists
            .FirstOrDefaultAsync(list => list.Id == listId && list.StudentId == studentId, ct);
    }

    /// <summary>Conflicting-base check: does the client's BASE snapshot match the server's CURRENT row?</summary>
    private static bool BaseMatches(FavoriteListBaseDto? clientBase, FavoriteList list) =>
        clientBase is not null &&
        string.Equals(clientBase.Name, list.Name, StringComparison.Ordinal) &&
        string.Equals(clientBase.Description ?? "", list.Description ?? "", StringComparison.Ordinal) &&
        string.Equals(clientBase.Color ?? "", list.Color ?? "", StringComparison.Ordinal);

    private async Task<bool> EnsureNameIsFreeAsync(Guid studentId, string name, Guid? excludeListId, CancellationToken ct) =>
        !await _db.FavoriteLists.AsNoTracking()
            .AnyAsync(list => list.StudentId == studentId && list.DeletedAt == null && list.Name == name && (excludeListId == null || list.Id != excludeListId), ct);

    private static string ValidateName(string? name)
    {
        var trimmed = (name ?? string.Empty).Trim();
        if (trimmed.Length == 0)
            throw new DomainException("اسم القائمة مطلوب", "FAVORITE_LIST_NAME_REQUIRED");
        if (trimmed.Length > NameMaxLength)
            throw new DomainException($"اسم القائمة طويل جداً — الحد الأقصى {NameMaxLength} محرفاً", "FAVORITE_LIST_NAME_TOO_LONG");
        return trimmed;
    }

    private static string? ValidateOptional(string? value, int maxLength, string errorCode)
    {
        if (value is null) return null;
        var trimmed = value.Trim();
        if (trimmed.Length > maxLength)
            throw new DomainException($"قيمة الحقل طويلة جداً — الحد الأقصى {maxLength} محرفاً", errorCode);
        return trimmed.Length == 0 ? null : trimmed;
    }
}
