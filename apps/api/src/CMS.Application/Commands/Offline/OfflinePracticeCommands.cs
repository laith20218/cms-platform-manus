using MediatR;
using CMS.Application.DTOs.Offline;

namespace CMS.Application.Commands.Offline;

/// <summary>
/// Download an offline PRACTICE package (contentVersion 3): the full subject
/// practice bank with answer keys + explanations inside the encrypted
/// envelope, anchored to the subject's practice anchor exam so synced
/// activity lands in PRACTICE history only.
/// </summary>
public record DownloadOfflinePracticePackageCommand(
    Guid StudentId,
    Guid SubjectId,
    string IdempotencyKey,
    string InstallationId,
    string? OfflinePackagePublicKeySpki
) : IRequest<OfflinePracticePackageDto>;

/// <summary>
/// Sync offline PRACTICE answers into practice history ONLY (PracticeSession /
/// PracticeAnswer upserts, latest-wins per question when newer than the
/// stored answer). NEVER writes ExamSession, AttemptLog, Question counters,
/// Student grade counters, or any official record — the tests prove it.
/// </summary>
public record SyncOfflinePracticeCommand(
    Guid StudentId,
    Guid PackageId,
    List<OfflinePracticeAnswerDto> Answers
) : IRequest<SyncOfflinePracticeResultDto>;

/// <summary>Offline sync of FLAT question favorites (non-destructive add/remove merge).</summary>
public record SyncFavoritesCommand(
    Guid StudentId,
    List<FavoriteQuestionOpDto> Ops
) : IRequest<SyncFavoritesResultDto>;

/// <summary>Offline sync of CUSTOM question lists (non-destructive merge + tombstones + conflict preservation).</summary>
public record SyncFavoriteListsCommand(
    Guid StudentId,
    List<FavoriteListOpDto> Ops
) : IRequest<SyncFavoriteListsResultDto>;
