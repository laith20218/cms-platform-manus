namespace CMS.Application.DTOs.Offline;

// ============================================================================
// Offline favorites / custom-lists sync (Owner decision: NON-DESTRUCTIVE merge).
//
// Model (the tests prove every clause):
//  - ADDITIONS from online and offline MERGE (a union — never a snapshot
//    replace; an offline list is never pushed as "the whole list").
//  - Deletion is an EXPLICIT operation with a tombstone (FavoriteList.DeletedAt
//    soft-delete); a delete never wipes other lists and never cascades into
//    question data.
//  - Metadata conflicts (the same list edited BOTH online and offline) are
//    detected by comparing the client's BASE snapshot against the server's
//    CURRENT row: when they differ, NOTHING is overwritten — the response
//    carries BOTH versions and the client UI offers the resolution path
//    (choose server / choose client / edit a merge). Resolution is a normal
//    authenticated update call. NEVER timestamp-only last-write-wins.
//  - Item add/remove ops are idempotent and stable-id keyed (list GUIDs +
//    question GUIDs; create ops carry a client-generated list GUID reserved
//    through the sync so offline-added items in the same batch attach to it).
// ============================================================================

/// <summary>Offline sync request for FLAT question favorites (add/remove marks).</summary>
public record SyncFavoritesDto(
    List<FavoriteQuestionOpDto> Ops
);

/// <summary>One desired favorite state transition. [ClientOpId] is the client's stable op identity (idempotency + ack mapping); latest-wins per question in-batch.</summary>
public record FavoriteQuestionOpDto(
    string ClientOpId,
    bool Add,
    Guid QuestionId
);

/// <summary>Per-op acknowledgment in submission order.</summary>
public record SyncFavoritesResultDto(
    List<FavoriteOpAckDto> Results
);

public record FavoriteOpAckDto(
    string ClientOpId,
    bool Accepted,
    string? Reason
);

/// <summary>Offline sync request for CUSTOM question lists (the non-destructive merge batch).</summary>
public record SyncFavoriteListsDto(
    List<FavoriteListOpDto> Ops
);

/// <summary>
/// ONE list operation, discriminator by <see cref="Op"/>:
///  - "create-list": offline-created list; <see cref="ClientListId"/> is the
///    client's stable GUID (created offline, never clashing with server ids);
///    later ops in the SAME batch may reference it via <see cref="ClientListId"/>.
///  - "update-list": metadata edit against the client's BASE snapshot of the
///    list (what it last knew the server to hold) + the NEXT values it wants.
///  - "delete-list": explicit deletion → server tombstone (DeletedAt).
///  - "add-question" / "remove-question": item membership ops (idempotent).
/// </summary>
public record FavoriteListOpDto(
    string Op,
    /// <summary>create-list only: the client-generated stable list id.</summary>
    Guid? ClientListId,
    /// <summary>update/delete/item ops: the server-issued list id (or a clientListId created earlier in this batch).</summary>
    Guid? ListId,
    string? Name,
    string? Description,
    string? Color,
    /// <summary>update-list only: the client's base snapshot of the metadata (conflict detection).</summary>
    FavoriteListBaseDto? Base,
    Guid? QuestionId,
    /// <summary>Stable op identity for idempotency + ack mapping.</summary>
    string? ClientOpId
);

/// <summary>The client's snapshot of the list metadata it is editing (update-list conflict detection).</summary>
public record FavoriteListBaseDto(
    string? Name,
    string? Description,
    string? Color
);

/// <summary>
/// The sync verdict: per-op acks + the METADATA CONFLICTS that were NOT
/// applied. A conflict row carries BOTH versions (server + client) and NOTHING
/// was overwritten for it — the client UI surfaces the choice; resolution is
/// a subsequent authenticated update. Deleted-list item ops are acknowledged
/// with the honest Arabic reason (the list no longer exists).
/// </summary>
public record SyncFavoriteListsResultDto(
    List<FavoriteListOpAckDto> Results,
    List<FavoriteListConflictDto> Conflicts
);

public record FavoriteListOpAckDto(
    string? ClientOpId,
    bool Accepted,
    /// <summary>For create-list: the SERVER list id the client GUID mapped to (so offline items attach to it).</summary>
    Guid? ListId,
    string? Reason
);

/// <summary>A same-list metadata conflict: both versions preserved, nothing overwritten.</summary>
public record FavoriteListConflictDto(
    Guid ListId,
    FavoriteListVersionDto ServerVersion,
    FavoriteListVersionDto ClientVersion
);

/// <summary>One side of a conflicting metadata version.</summary>
public record FavoriteListVersionDto(
    string Name,
    string? Description,
    string? Color,
    DateTime UpdatedAt
);
