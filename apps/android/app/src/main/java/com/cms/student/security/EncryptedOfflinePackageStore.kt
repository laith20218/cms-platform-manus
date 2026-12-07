package com.cms.student.security

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * Envelope-at-rest store backed by Android Keystore AES-256-GCM
 * ([KeystoreSecureFile], AAD "cms-offline-envelope-v1:<packageId>"). The
 * plaintext JSON only exists transiently while reading or writing. Each record
 * carries both user and installation binding and is rejected if either value
 * changes.
 *
 * F10 (recon fix, 2026-12): this store previously used androidx security-crypto's
 * `EncryptedFile`, which binds the ABSOLUTE FILE PATH into the AEAD associated
 * data — its tmp-then-rename publish discipline meant every read failed GCM
 * verification (diagnosed on the CI emulator matrix: the store had NEVER
 * round-tripped on any device; the connected tests were red since they were
 * introduced). The secure-file engine writes with a path-independent AAD and
 * the staged publish discipline (fsync + atomic rename + parent-directory
 * fsync), keeping the previous good record until the new one is durable.
 * No legacy data exists to migrate — the old format was never readable.
 */
class EncryptedOfflinePackageStore(
    context: Context,
    /**
     * F12 remediation (audit M1): the answer-capture expiry gate consumes
     * TRUSTED time, not the raw wall clock — the production wiring injects
     * `trustedClock().now()` (nullable: an uncertain clock DENIES capture, fail
     * closed), while the default keeps the legacy wall-clock behavior for the
     * JVM fakes that construct the store without a clock.
     */
    private val clock: () -> Instant? = { Instant.now() }
) : IOfflinePackageStore {
    private val appContext = context.applicationContext
    private val directory = File(appContext.filesDir, "offline-envelopes").apply { mkdirs() }
    private val gson = Gson()

    override fun saveEnvelope(envelope: OfflinePackageEnvelope, userId: UUID, installationId: String) {
        require(envelope.manifest.userId == userId) { "Envelope owner mismatch" }
        require(envelope.manifest.installationId == installationId) { "Envelope installation mismatch" }
        write(
            packageFile(envelope.manifest.packageId),
            envelope.manifest.packageId,
            StoredRecord.from(
                envelope = envelope,
                userId = userId,
                installationId = installationId,
                status = RevocationStatus.UNKNOWN,
                confirmedAt = null,
                answers = emptyList()
            )
        )
    }

    override fun load(packageId: UUID, userId: UUID, installationId: String): StoredOfflinePackage? {
        val record = read(packageFile(packageId), packageId) ?: return null
        if (record.version != FORMAT_VERSION || record.packageId != packageId.toString() || record.userId != userId.toString() || record.installationId != installationId) {
            return null
        }
        return record.toDomainOrNull()
    }

    override fun listAll(userId: UUID, installationId: String): List<StoredOfflinePackage> {
        val files = directory.listFiles { file -> file.isFile && file.name.endsWith(".bin") } ?: return emptyList()
        return files
            .mapNotNull { file ->
                // packageId parsed from the filename stem; unparseable names are skipped silently.
                val packageId = runCatching { UUID.fromString(file.name.removeSuffix(".bin")) }.getOrNull()
                    ?: return@mapNotNull null
                load(packageId, userId, installationId)
            }
            .sortedByDescending { it.envelope.manifest.issuedAt }
    }

    override fun replaceQuestionIndex(packageId: UUID, questionIds: Collection<UUID>, userId: UUID, installationId: String) {
        val record = read(packageFile(packageId), packageId) ?: return
        if (record.userId != userId.toString() || record.installationId != installationId) return
        write(packageFile(packageId), packageId, record.copy(questionIds = questionIds.map(UUID::toString).distinct().sorted()))
    }

    /**
     * W3 (incomplete images) — mirrors [replaceQuestionIndex]'s shape/guards:
     * read, verify the user + installation binding, write back. The aggregate is
     * nullable on the record (absent field in a legacy record parses to NULL =
     * "not computed yet" — FORMAT_VERSION stays 1, Gson/Unsafe leaves the absent
     * field null), so a summary write only ever REPLACES a value on a bound
     * record, never resurrects a deleted one.
     */
    override fun recordImageOmissionSummary(packageId: UUID, omittedImageCount: Int, userId: UUID, installationId: String) {
        val record = read(packageFile(packageId), packageId) ?: return
        if (record.userId != userId.toString() || record.installationId != installationId) return
        write(packageFile(packageId), packageId, record.copy(omittedImageCount = omittedImageCount.coerceAtLeast(0)))
    }

    override fun recordAnswer(answer: OfflineAnswer, userId: UUID, installationId: String): Boolean {
        val record = read(packageFile(answer.packageId), answer.packageId) ?: return false
        val packageRecord = record.toDomainOrNull() ?: return false
        // F12 (M1): an UNCERTAIN clock (null) fails closed — no capture past a
        // window whose validity cannot be established; a rewound wall clock can
        // no longer keep accepting answers past the trusted expiry.
        val trustedNow = clock() ?: return false
        if (
            record.userId != userId.toString() ||
            record.installationId != installationId ||
            answer.installationId != installationId ||
            answer.packageId != packageRecord.envelope.manifest.packageId ||
            answer.questionId.toString() !in record.questionIds ||
            !packageRecord.envelope.manifest.expiresAt.isAfter(trustedNow) ||
            packageRecord.lastConfirmedStatus != RevocationStatus.ACTIVE ||
            // F4 — the server's exactly-one-shape contract: a draft with NO payload
            // shape is a client bug, fail closed instead of persisting an empty answer.
            !answer.hasPayload()
        ) return false

        // F4 LATEST-WINS — an unsynced draft with the SAME effective attempt key
        // (same attempt + question) REPLACES the earlier draft; never a duplicate.
        // The pure semantics live in OfflineAnswerListOps (one implementation, tested
        // on the JVM — the keystore-bound store itself cannot run off-device).
        write(
            packageFile(answer.packageId),
            answer.packageId,
            record.copy(answers = StoredAnswer.listFrom(OfflineAnswerListOps.mergeAnswerDraft(packageRecord.answers, answer)))
        )
        return true
    }

    override fun pendingAnswers(packageId: UUID, userId: UUID, installationId: String): List<OfflineAnswer> =
        load(packageId, userId, installationId)?.answers?.filterNot { it.synced } ?: emptyList()

    /** Offline follow-up (req. 25): at-rest bytes of the store directory — shared quota + truthful summary. */
    override fun totalBytes(): Long =
        directory.listFiles { file -> file.isFile && (file.name.endsWith(".bin") || file.name.endsWith(".tmp")) }
            ?.sumOf { it.length() }
            ?: 0L

    override fun markAnswersSynced(packageId: UUID, localAttemptIds: Collection<UUID>, userId: UUID, installationId: String) {
        val record = read(packageFile(packageId), packageId) ?: return
        if (record.userId != userId.toString() || record.installationId != installationId) return
        val completed = localAttemptIds.map { it.toString() }.toSet()
        write(packageFile(packageId), packageId, record.copy(answers = record.answers.map { answer ->
            if (answer.localAttemptId in completed) answer.copy(synced = true) else answer
        }))
    }

    override fun acknowledgeAnswers(accepted: List<OfflineAnswer>, userId: UUID, installationId: String) {
        if (accepted.isEmpty()) return
        // F4 — group the acknowledged answers by their package file, then remove ONLY
        // the acknowledged ones from each (the rejected/ambiguous stay pending). An
        // unreadable or unbound package file is left untouched (fail closed).
        accepted
            .groupBy(OfflineAnswer::packageId)
            .forEach { (packageId, acknowledged) ->
                val record = read(packageFile(packageId), packageId) ?: return@forEach
                if (record.userId != userId.toString() || record.installationId != installationId) return@forEach
                val current = record.toDomainOrNull()?.answers ?: return@forEach
                val remaining = OfflineAnswerListOps.removeAcknowledged(current, acknowledged)
                if (remaining.size != current.size) {
                    write(packageFile(packageId), packageId, record.copy(answers = StoredAnswer.listFrom(remaining)))
                }
            }
    }

    override fun updateConfirmedStatus(packageId: UUID, status: RevocationStatus, confirmedAt: Instant?, userId: UUID, installationId: String) {
        val record = read(packageFile(packageId), packageId) ?: return
        if (record.userId != userId.toString() || record.installationId != installationId) return
        write(packageFile(packageId), packageId, record.copy(lastConfirmedStatus = status.name, lastConfirmedAt = confirmedAt?.toString()))
    }

    override fun invalidate(packageId: UUID, userId: UUID, installationId: String) {
        val record = read(packageFile(packageId), packageId) ?: return
        if (record.userId == userId.toString() && record.installationId == installationId) {
            // F7 remediation (review finding 2): the FULL set of store-owned names
            // goes — .bin plus the .tmp/.aside a crashed publish may have left.
            // (The startup orphan sweeper otherwise RESURRECTS a surviving .aside
            // whose final is missing, defeating the wipe.)
            deletePackageFiles(packageId)
        }
    }

    private fun deletePackageFiles(packageId: UUID) {
        val base = packageFile(packageId)
        runCatching {
            base.delete()
            File(directory, "${base.name}.tmp").delete()
            File(directory, "${base.name}.aside").delete()
        }
    }

    /**
     * Phase P (containment) — the full offline wipe: every store-owned file in
     * the directory goes (each `.bin` envelope plus any interrupted `.tmp`
     * write leftover). Store-owned names only — anything unexpected in the
     * directory is left untouched. Per-file failures never abort the sweep and
     * never throw: the wipe is best-effort fail-closed (an undeletable file is
     * also an unreadable one on the next pass, because its record no longer
     * resolves through the surviving bindings).
     */
    override fun wipeAll() {
        val files = directory.listFiles { file -> file.isFile } ?: return
        files.forEach { file ->
            // F7 remediation (review finding 2): .aside copies join the wipe —
            // otherwise the startup orphan sweeper restores them after the wipe
            // (an aside whose final is missing IS restorable by design).
            if (file.name.endsWith(".bin") || file.name.endsWith(".tmp") || file.name.endsWith(".aside")) {
                runCatching { file.delete() }
            }
        }
    }

    private fun packageFile(packageId: UUID): File = File(directory, "$packageId.bin")

    private fun aad(packageId: UUID): String = "cms-offline-envelope-v1:$packageId"

    private fun read(file: File, packageId: UUID): StoredRecord? = runCatching {
        KeystoreSecureFile.readAll(file, aad(packageId))?.toString(Charsets.UTF_8)?.let { json ->
            gson.fromJson(json, StoredRecord::class.java)
        }
    }.getOrNull()

    private fun write(file: File, packageId: UUID, record: StoredRecord) {
        val published = KeystoreSecureFile.atomicWrite(file, aad(packageId)) { output ->
            output.write(gson.toJson(record).toByteArray(Charsets.UTF_8))
        }
        if (!published) {
            // Attach the engine's captured root cause (class/message/stack only —
            // never key material) so the connected diagnostics see WHY, not just
            // THAT, persistence failed (the 76053ad matrix hid the real cause).
            throw IllegalStateException(
                "Encrypted offline envelope persistence failed",
                KeystoreSecureFile.lastWriteFailure
            )
        }
    }

    private data class StoredRecord(
        val version: Int,
        val packageId: String,
        val userId: String,
        val installationId: String,
        val manifest: StoredManifest,
        val ciphertextBase64Url: String,
        val tagBase64Url: String,
        val wrappedKeyBase64Url: String,
        val keyReleaseToken: String,
        val lastConfirmedStatus: String,
        val lastConfirmedAt: String?,
        val questionIds: List<String>,
        val answers: List<StoredAnswer>,
        /**
         * W3 (incomplete images) — the package-level omission aggregate. Nullable
         * WITHOUT a format bump: Gson (Unsafe, no no-arg constructor) leaves the
         * field NULL in records written before this field existed — NULL means
         * "not computed yet", never 0 (a legacy row must not look complete).
         */
        val omittedImageCount: Int? = null
    ) {
        fun toDomainOrNull(): StoredOfflinePackage? = runCatching {
            val domainManifest = OfflinePackageManifest(
                packageId = UUID.fromString(manifest.packageId),
                userId = UUID.fromString(manifest.userId),
                installationId = manifest.installationId,
                contentVersion = manifest.contentVersion,
                allowedSubjects = manifest.allowedSubjects.map(UUID::fromString),
                issuedAt = Instant.parse(manifest.issuedAt),
                expiresAt = Instant.parse(manifest.expiresAt),
                nonceBase64Url = manifest.nonceBase64Url,
                aadHashBase64Url = manifest.aadHashBase64Url,
                signatureBase64Url = manifest.signatureBase64Url
            )
            if (domainManifest.packageId.toString() != packageId || domainManifest.userId.toString() != userId || domainManifest.installationId != installationId) return null
            StoredOfflinePackage(
                version = version,
                envelope = OfflinePackageEnvelope(domainManifest, ciphertextBase64Url, tagBase64Url, wrappedKeyBase64Url, keyReleaseToken),
                lastConfirmedStatus = RevocationStatus.valueOf(lastConfirmedStatus),
                lastConfirmedAt = lastConfirmedAt?.let(Instant::parse),
                answers = answers.map { it.toDomain() },
                questionIds = questionIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() },
                omittedImageCount = omittedImageCount
            )
        }.getOrNull()


        companion object {
            fun from(
                envelope: OfflinePackageEnvelope,
                userId: UUID,
                installationId: String,
                status: RevocationStatus,
                confirmedAt: Instant?,
                answers: List<OfflineAnswer>
            ): StoredRecord = StoredRecord(
                version = FORMAT_VERSION,
                packageId = envelope.manifest.packageId.toString(),
                userId = userId.toString(),
                installationId = installationId,
                manifest = StoredManifest.from(envelope.manifest),
                ciphertextBase64Url = envelope.ciphertextBase64Url,
                tagBase64Url = envelope.tagBase64Url,
                wrappedKeyBase64Url = envelope.wrappedKeyBase64Url,
                keyReleaseToken = envelope.keyReleaseToken,
                lastConfirmedStatus = status.name,
                lastConfirmedAt = confirmedAt?.toString(),
                questionIds = emptyList(),
                // W3: a freshly saved envelope has not been parsed yet — the
                // aggregate stays NULL ("not computed") until the first parse.
                omittedImageCount = null,
                answers = answers.map(StoredAnswer::from)
            )
        }
    }

    private data class StoredManifest(
        val packageId: String,
        val userId: String,
        val installationId: String,
        val contentVersion: Int,
        val allowedSubjects: List<String>,
        val issuedAt: String,
        val expiresAt: String,
        val nonceBase64Url: String,
        val aadHashBase64Url: String,
        val signatureBase64Url: String
    ) {
        companion object {
            fun from(manifest: OfflinePackageManifest) = StoredManifest(
                manifest.packageId.toString(), manifest.userId.toString(), manifest.installationId,
                manifest.contentVersion, manifest.allowedSubjects.map(UUID::toString), manifest.issuedAt.toString(),
                manifest.expiresAt.toString(), manifest.nonceBase64Url, manifest.aadHashBase64Url, manifest.signatureBase64Url
            )
        }
    }

    private data class StoredAnswer(
        val localAttemptId: String,
        val packageId: String,
        val questionId: String,
        val selectedOptionId: String?,
        val answeredAt: String,
        val durationSeconds: Int,
        val installationId: String,
        val synced: Boolean,
        val attemptKey: String? = null,
        val selectedOptionIds: List<String>? = null,
        val matchingPairs: List<StoredPair>? = null,
        val essayText: String? = null,
        /**
         * W1a — the ordered option-id SEQUENCE of an Ordering answer, in THE
         * STUDENT'S ORDER (order IS the answer). Mapped BOTH WAYS exactly like
         * [selectedOptionIds] — including the null-silent per-element UUID parse
         * (a corrupted id drops out; the arrangement restore then falls back to
         * the deterministic initial display, so a shortened sequence never
         * renders as a valid arrangement).
         */
        val orderedOptionIds: List<String>? = null
    ) {
        fun toDomain() = OfflineAnswer(
            localAttemptId = UUID.fromString(localAttemptId),
            packageId = UUID.fromString(packageId),
            questionId = UUID.fromString(questionId),
            selectedOptionId = selectedOptionId?.let(UUID::fromString),
            answeredAt = Instant.parse(answeredAt),
            durationSeconds = durationSeconds,
            installationId = installationId,
            synced = synced,
            attemptKey = attemptKey,
            selectedOptionIds = selectedOptionIds?.mapNotNull { id -> runCatching { UUID.fromString(id) }.getOrNull() },
            matchingPairs = matchingPairs?.mapNotNull { it.toDomainOrNull() },
            essayText = essayText,
            orderedOptionIds = orderedOptionIds?.mapNotNull { id -> runCatching { UUID.fromString(id) }.getOrNull() }
        )

        companion object {
            fun from(answer: OfflineAnswer) = StoredAnswer(
                answer.localAttemptId.toString(), answer.packageId.toString(), answer.questionId.toString(),
                answer.selectedOptionId?.toString(), answer.answeredAt.toString(), answer.durationSeconds,
                answer.installationId, answer.synced, answer.attemptKey,
                answer.selectedOptionIds?.map(UUID::toString),
                answer.matchingPairs?.map { StoredPair.from(it) },
                answer.essayText,
                answer.orderedOptionIds?.map(UUID::toString)
            )

            fun listFrom(answers: List<OfflineAnswer>) = answers.map(::from)
        }
    }

    /** One persisted prompt→target pair of a structured Matching answer (F4). */
    private data class StoredPair(val promptId: String, val targetId: String) {
        fun toDomainOrNull(): OfflineAnswerPair? = runCatching {
            OfflineAnswerPair(UUID.fromString(promptId), UUID.fromString(targetId))
        }.getOrNull()

        companion object {
            fun from(pair: OfflineAnswerPair) = StoredPair(pair.promptId.toString(), pair.targetId.toString())
        }
    }

    private companion object { const val FORMAT_VERSION = 1 }
}
