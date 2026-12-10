using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Mvc;
using System.Security.Claims;
using CMS.Application.Commands.Offline;
using CMS.Application.DTOs.Offline;
using CMS.Application.Interfaces;
using Microsoft.AspNetCore.RateLimiting;
using Microsoft.EntityFrameworkCore;

namespace CMS.Api.Controllers;

/// <summary>
/// Offline controller - manages offline content packages and sync.
/// Students can download question packages, solve offline, then sync when online.
/// </summary>
[ApiController]
[Route("api/v1/offline")]
[Authorize]
[EnableRateLimiting("offline-package")]
public class OfflineController : ControllerBase
{
    private readonly MediatR.ISender _mediator;
    private readonly ISignedEntitlementService _signedEntitlements;
    public OfflineController(MediatR.ISender mediator, ISignedEntitlementService signedEntitlements)
    {
        _mediator = mediator;
        _signedEntitlements = signedEntitlements;
    }

    private Guid GetStudentId() =>
        Guid.TryParse(User.FindFirst("sub")?.Value, out var id) ? id :
        throw new UnauthorizedAccessException();

    /// <summary>
    /// Download a package of questions for offline use.
    /// Package includes questions + options but NOT correct answers.
    /// Correct answers are stored server-side and verified on sync.
    ///
    /// F8 (recon fix, 2026-12): the request may carry a SUBJECT scope, an EXAM
    /// scope, or both. An exam-only request (the exam-page CTA knows only the
    /// exam id) resolves its subject SERVER-SIDE from the exam — derived from
    /// a PUBLISHED, non-deleted exam only, and the entitlement check runs on
    /// the resolved subject. Unknown/draft/deleted exams are rejected; the
    /// scope never widens silently to the whole subject.
    /// </summary>
    [HttpPost("download")]
    public async Task<IActionResult> DownloadPackage(
        [FromBody] DownloadPackageRequestDto request, CancellationToken ct)
    {
        var studentId = GetStudentId();
        if (request.SubjectId == Guid.Empty) request = request with { SubjectId = null };
        if (request.ExamId == Guid.Empty) request = request with { ExamId = null };
        if (request.SubjectId is null && request.ExamId is null)
            return BadRequest("SubjectId or ExamId is required");

        Guid subjectId;
        if (request.SubjectId is null)
        {
            // Exam-only request: derive the subject from a PUBLISHED, non-deleted
            // exam. Unknown or unpublished exams fail closed (404) — never a silent
            // whole-subject download.
            var derived = await SubjectIdForExamAsync(request.ExamId!.Value, ct);
            if (derived is null) return NotFound("الاختبار غير موجود أو غير منشور");
            subjectId = derived.Value;
        }
        else
        {
            subjectId = request.SubjectId.Value;
        }

        var installationId = Request.Headers["X-Installation-Id"].FirstOrDefault()
            ?? Request.Headers["X-Device-Fingerprint"].FirstOrDefault();
        var idempotencyKey = Request.Headers["X-Idempotency-Key"].FirstOrDefault();
        var offlinePackagePublicKeySpki = Request.Headers["X-Offline-Package-Public-Key"].FirstOrDefault();
        if (string.IsNullOrWhiteSpace(installationId) || string.IsNullOrWhiteSpace(idempotencyKey)) return BadRequest("X-Installation-Id and X-Idempotency-Key are required");
        var rejection = await RequireEntitlementAsync(studentId, subjectId, ct);
        if (rejection is not null) return rejection;
        var result = await _mediator.Send(new DownloadOfflinePackageCommand(
            studentId, subjectId, request.ExamId, idempotencyKey, installationId, offlinePackagePublicKeySpki
        ), ct);
        return Ok(result);
    }

    /// <summary>
    /// The subject of a PUBLISHED, non-deleted exam (fail-closed null otherwise) —
    /// the same rule ExamsController applies before starting an exam.
    /// </summary>
    private async Task<Guid?> SubjectIdForExamAsync(Guid examId, CancellationToken ct)
    {
        var db = HttpContext.RequestServices.GetRequiredService<IApplicationDbContext>();
        return await db.Exams.AsNoTracking()
            .Where(exam => exam.Id == examId && exam.Status == CMS.Domain.Enums.ContentStatus.Published && exam.DeletedAt == null)
            .Select(exam => (Guid?)exam.SubjectId)
            .FirstOrDefaultAsync(ct);
    }

    private async Task<IActionResult?> RequireEntitlementAsync(Guid studentId, Guid subjectId, CancellationToken ct)
    {
        var token = Request.Headers["X-Entitlement"].FirstOrDefault();
        var installationId = Request.Headers["X-Installation-Id"].FirstOrDefault()
            ?? Request.Headers["X-Device-Fingerprint"].FirstOrDefault();
        if (string.IsNullOrWhiteSpace(token) || string.IsNullOrWhiteSpace(installationId)) return Unauthorized();
        var validation = await _signedEntitlements.ValidateAsync(token, studentId, installationId, subjectId, ct);
        // W14.2 A.2 (R75 G-2 P1): ProblemDetails-with-detail 403 instead of a bare Forbid().
        return validation.IsValid
            ? null
            : Problem(statusCode: StatusCodes.Status403Forbidden,
                detail: validation.FailureReason ?? "الاشتراك لا يغطي محتوى هذه المادة");
    }

    /// <summary>
    /// Download an offline PRACTICE package (contentVersion 3 — the offline
    /// question-bank learning contract): the full published practice bank of
    /// the subject with the answer key + explanations inside the SAME
    /// AES-256-GCM encrypted envelope, anchored to the subject's practice
    /// anchor exam. Correctness feedback is IMMEDIATE on the device; the
    /// synced activity lands in PRACTICE history only — never an official
    /// exam attempt, grade, or score.
    /// </summary>
    [HttpPost("practice/download")]
    public async Task<IActionResult> DownloadPracticePackage(
        [FromBody] DownloadPracticePackageRequestDto request, CancellationToken ct)
    {
        var studentId = GetStudentId();
        if (request.SubjectId == Guid.Empty) return BadRequest("SubjectId is required");
        var installationId = Request.Headers["X-Installation-Id"].FirstOrDefault()
            ?? Request.Headers["X-Device-Fingerprint"].FirstOrDefault();
        var idempotencyKey = Request.Headers["X-Idempotency-Key"].FirstOrDefault();
        var offlinePackagePublicKeySpki = Request.Headers["X-Offline-Package-Public-Key"].FirstOrDefault();
        if (string.IsNullOrWhiteSpace(installationId) || string.IsNullOrWhiteSpace(idempotencyKey))
            return BadRequest("X-Installation-Id and X-Idempotency-Key are required");
        var rejection = await RequireEntitlementAsync(studentId, request.SubjectId, ct);
        if (rejection is not null) return rejection;
        var result = await _mediator.Send(new DownloadOfflinePracticePackageCommand(
            studentId, request.SubjectId, idempotencyKey, installationId, offlinePackagePublicKeySpki), ct);
        return Ok(result);
    }

    /// <summary>
    /// Sync offline PRACTICE answers into practice history ONLY —
    /// PracticeSession/PracticeAnswer upserts (latest-wins per question when
    /// newer than the stored answer). NEVER an official exam attempt, grade,
    /// or score write; the tests prove the isolation.
    /// </summary>
    [HttpPost("practice/sync")]
    public async Task<ActionResult<SyncOfflinePracticeResultDto>> SyncPracticeAnswers(
        [FromBody] SyncOfflinePracticeDto request, CancellationToken ct)
    {
        var result = await _mediator.Send(new SyncOfflinePracticeCommand(
            GetStudentId(), request.PackageId, request.Answers), ct);
        return Ok(result);
    }

    /// <summary>
    /// Sync offline answers when back online.
    /// Server verifies each answer and records attempt logs.
    /// </summary>
    [HttpPost("sync")]
    public async Task<ActionResult<SyncResultDto>> SyncAnswers(
    [FromBody] SyncOfflineAnswersDto request, CancellationToken ct)
    {
        var result = await _mediator.Send(new SyncOfflineAnswersCommand(
            GetStudentId(), request.PackageId, request.ExamSessionId, request.Answers
        ), ct);
        return Ok(result);
    }

    /// <summary>
    /// Get list of downloaded offline packages.
    /// </summary>
    [HttpGet("packages")]
    public async Task<ActionResult<List<OfflinePackageListItemDto>>> GetPackages(CancellationToken ct)
    {
        var result = await _mediator.Send(new GetOfflinePackagesQuery(GetStudentId()), ct);
        return Ok(result);
    }

    /// <summary>Get minimal ownership- and installation-bound package status for revocation confirmation.</summary>
    [HttpGet("packages/{packageId:guid}/status")]
    public async Task<ActionResult<OfflinePackageStatusDto>> GetPackageStatus(Guid packageId, CancellationToken ct)
    {
        var installationId = Request.Headers["X-Installation-Id"].FirstOrDefault()
            ?? Request.Headers["X-Device-Fingerprint"].FirstOrDefault();
        if (string.IsNullOrWhiteSpace(installationId)) return BadRequest("X-Installation-Id is required");
        var result = await _mediator.Send(new GetOfflinePackageStatusQuery(GetStudentId(), packageId, installationId), ct);
        return Ok(result);
    }

    /// <summary>
    /// Delete/invalidate an offline package.
    /// </summary>
    [HttpDelete("packages/{packageId:guid}")]
    public async Task<IActionResult> DeletePackage(Guid packageId, CancellationToken ct)
    {
        await _mediator.Send(new DeleteOfflinePackageCommand(GetStudentId(), packageId), ct);
        return NoContent();
    }
}

/// <summary>Request DTO for downloading an offline PRACTICE package (subject-scoped).</summary>
public record DownloadPracticePackageRequestDto(Guid SubjectId);

/// <summary>
/// Request DTO for downloading an offline package.
/// F8 (recon fix): SubjectId is OPTIONAL when ExamId is present — the server
/// derives the subject from the (published) exam. At least one scope id is
/// required; an exam-only request must never widen to a whole subject.
/// </summary>
public record DownloadPackageRequestDto(
    Guid? SubjectId,
    Guid? ExamId
);
