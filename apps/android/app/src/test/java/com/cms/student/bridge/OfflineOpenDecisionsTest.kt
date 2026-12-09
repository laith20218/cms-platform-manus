package com.cms.student.bridge

import com.cms.student.security.RevocationStatus
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline completion follow-up — the PURE decisions behind the native offline
 * surfaces: the stored-package open fallback (Owner decision 12), the logout
 * wipe warning (Owner decision 9) and the watermark identity (Owner decision 10).
 */
class OfflineOpenDecisionsTest {

    private val packageId = UUID.fromString("55555555-5555-4555-8555-555555555555")
    private val subjectId = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private val otherSubjectId = UUID.fromString("33333333-3333-4333-8333-333333333333")
    private val now = Instant.parse("2026-12-01T12:00:00Z")

    // --- Owner decision 12: the stored-package open fallback ---

    @Test
    fun `a stored unexpired active package opens the native player for its first subject`() {
        val decision = OfflineOpenDecisions.openFallback(
            packageId, RevocationStatus.ACTIVE, now.plusSeconds(600), listOf(subjectId, otherSubjectId), now
        )
        assertEquals(OfflineOpenDecisions.StoredPackageOpenFallback.OpenOffline(packageId, subjectId), decision)
    }

    @Test
    fun `an expired package is refused with the honest expired reason`() {
        val decision = OfflineOpenDecisions.openFallback(
            packageId, RevocationStatus.ACTIVE, now.minusSeconds(1), listOf(subjectId), now
        )
        assertEquals(
            OfflineOpenDecisions.StoredPackageOpenFallback.Refused(OfflineOpenDecisions.StoredPackageOpenFallback.Reason.EXPIRED),
            decision
        )
    }

    @Test
    fun `a server-confirmed revoked package is refused even while unexpired`() {
        val decision = OfflineOpenDecisions.openFallback(
            packageId, RevocationStatus.REVOKED, now.plusSeconds(600), listOf(subjectId), now
        )
        assertEquals(
            OfflineOpenDecisions.StoredPackageOpenFallback.Refused(OfflineOpenDecisions.StoredPackageOpenFallback.Reason.REVOKED),
            decision
        )
    }

    @Test
    fun `a package without a subject scope cannot be opened natively`() {
        val decision = OfflineOpenDecisions.openFallback(
            packageId, RevocationStatus.ACTIVE, now.plusSeconds(600), emptyList(), now
        )
        assertEquals(
            OfflineOpenDecisions.StoredPackageOpenFallback.Refused(OfflineOpenDecisions.StoredPackageOpenFallback.Reason.NO_SUBJECT_SCOPE),
            decision
        )
    }

    // --- Owner decision 9: the logout wipe warning ---

    @Test
    fun `nothing saved needs no confirmation`() {
        val counts = OfflineOpenDecisions.WipeImpactCounts(0, 0, 0, 0)
        assertFalse(counts.needsConfirmation)
        assertEquals("لن يُحذف أي محتوى محفوظ.", OfflineOpenDecisions.logoutWipeMessage(counts))
    }

    @Test
    fun `saved content or pending answers require the explicit confirmation`() {
        assertTrue(OfflineOpenDecisions.WipeImpactCounts(1, 0, 0, 0).needsConfirmation)
        assertTrue(OfflineOpenDecisions.WipeImpactCounts(0, 2, 0, 0).needsConfirmation)
        assertTrue(OfflineOpenDecisions.WipeImpactCounts(0, 0, 3, 0).needsConfirmation)
        assertTrue(OfflineOpenDecisions.WipeImpactCounts(0, 0, 0, 4).needsConfirmation)
    }

    @Test
    fun `the wipe message names every counted loss`() {
        val message = OfflineOpenDecisions.logoutWipeMessage(
            OfflineOpenDecisions.WipeImpactCounts(savedPackages = 2, pendingAnswers = 5, cachedFiles = 7, downloadedEpisodes = 1)
        )
        assertTrue(message.contains("إجابات بانتظار المزامنة: 5"))
        assertTrue(message.contains("حزم أسئلة محفوظة: 2"))
        assertTrue(message.contains("ملفات مكتبة محفوظة: 7"))
        assertTrue(message.contains("حلقات كورسات محفوظة: 1"))
    }

    // --- Owner decision 10: the watermark identity ---

    @Test
    fun `the identity publish parses the name and number fail-closed`() {
        assertEquals(
            OfflineOpenDecisions.StudentIdentity("طالب التجربة", "2026123"),
            OfflineOpenDecisions.StudentIdentity.fromJson("""{"fullName":"طالب التجربة","studentNumber":"2026123"}""")
        )
        // Optional student number.
        assertEquals(
            OfflineOpenDecisions.StudentIdentity("طالب التجربة", null),
            OfflineOpenDecisions.StudentIdentity.fromJson("""{"fullName":"طالب التجربة"}""")
        )
        // Malformed / oversized / blank payloads never stamp an identity.
        assertNull(OfflineOpenDecisions.StudentIdentity.fromJson("not-json"))
        assertNull(OfflineOpenDecisions.StudentIdentity.fromJson(null))
        assertNull(OfflineOpenDecisions.StudentIdentity.fromJson("  "))
        assertNull(OfflineOpenDecisions.StudentIdentity.fromJson("""{"fullName":""}"""))
        assertNull(OfflineOpenDecisions.StudentIdentity.fromJson("""{"fullName":"   "}"""))
        assertNull(OfflineOpenDecisions.StudentIdentity.fromJson("""{"studentNumber":"2026123"}"""))
        assertNull(
            OfflineOpenDecisions.StudentIdentity.fromJson("""{"fullName":"${"x".repeat(257)}"}""")
        )
        assertNull(OfflineOpenDecisions.StudentIdentity.fromJson("""[{"fullName":"array"}]"""))
    }

    @Test
    fun `the watermark line carries the name and number with the honest fallback`() {
        assertEquals(
            "طالب التجربة - 2026123 - CMS",
            OfflineOpenDecisions.watermarkLine(OfflineOpenDecisions.StudentIdentity("طالب التجربة", "2026123"))
        )
        assertEquals(
            "طالب التجربة - غير متوفر - CMS",
            OfflineOpenDecisions.watermarkLine(OfflineOpenDecisions.StudentIdentity("طالب التجربة", null))
        )
    }
}
