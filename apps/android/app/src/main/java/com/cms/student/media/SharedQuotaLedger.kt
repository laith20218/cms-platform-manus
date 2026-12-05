package com.cms.student.media

import java.io.FilterOutputStream
import java.io.OutputStream

/**
 * F5 (2026-12 remediation, audit C1) — the CENTRAL cross-store quota reservation
 * ledger for the owner-approved 10 GiB combined offline budget
 * ([CachePolicy.MAX_CACHE_BYTES] = 10,737,418,240 bytes across library media,
 * course-episode chunks, question-package envelopes, metadata/indexes and every
 * temporary/staged replacement file).
 *
 * WHY it exists: the three offline stores run on three independent single-thread
 * executors and previously enforced the cap only AFTER a full download (post-hoc
 * trim), each against its own slice — two concurrent downloads could jointly
 * overshoot the combined cap (and the disk) before any trim ran, and an
 * unknown-length stream was never re-checked mid-flight. The ledger closes those
 * races with ONE lock:
 *
 *  - RESERVATION-BEFORE-WRITE: a download with a known expected length reserves
 *    it atomically before the first byte is written ([grow]); the reservation is
 *    released on abort, failure, or completion ([release]) — it never leaks.
 *  - INCREMENTAL accounting for unknown lengths: staged bytes are accounted
 *    incrementally through the quota-checked sinks ([QuotaCheckedDownloadOutput],
 *    [QuotaCheckedChunkWriter]) — the ledger re-checks the combined budget as
 *    bytes land, at most every [GROWTH_RECHECK_BYTES].
 *  - ATOMIC across stores: `reserve`/`grow`/`release` are serialized on the
 *    ledger's own monitor, so a media download, a course episode and a package
 *    download racing their checks cannot jointly pass and overshoot.
 *
 * [usedBytes] answers the COMBINED on-disk usage of every offline store (real
 * directory walks — ciphertext, indexes, metas and staged temp files — not a
 * single store's index). The disk floor ([CachePolicy.DISK_FLOOR_BYTES]) is
 * re-checked on every growth: staged bytes consume real device storage.
 *
 * JVM-testable: every dependency is a lambda.
 */
class SharedQuotaLedger(
    private val maxBytes: Long = CachePolicy.MAX_CACHE_BYTES,
    private val usedBytes: () -> Long,
    private val availableDiskBytes: () -> Long = { Long.MAX_VALUE },
    private val diskFloorBytes: Long = CachePolicy.DISK_FLOOR_BYTES,
) {
    private val lock = Any()

    /** reservationId → reserved-but-not-yet-written bytes (always ≥ 0). */
    private val reservations = mutableMapOf<String, Long>()

    /**
     * Registers a new reservation with zero bytes and applies the disk-floor gate.
     * False when the device is already below the floor (nothing is written, the
     * caller refuses with the honest QUOTA answer).
     */
    fun begin(reservationId: String): Boolean = synchronized(lock) {
        if (availableDiskBytes() < diskFloorBytes) return false
        reservations[reservationId] = (reservations[reservationId] ?: 0L)
        true
    }

    /**
     * Atomically grows [reservationId] by [deltaBytes] (a known expected length,
     * or staged bytes as they land). False when `used + EVERY store's reserved
     * bytes + delta` would exceed the combined cap or drop the device below the
     * disk floor — the caller must ABORT its transfer (the reservation stays
     * held until [release]; abort releases it).
     */
    fun grow(reservationId: String, deltaBytes: Long): Boolean = synchronized(lock) {
        if (deltaBytes < 0) return false
        val current = reservations[reservationId] ?: return false
        // CROSS-STORE projection: every live reservation counts, not just this
        // one — that is the whole point of the shared ledger (audit C1).
        val totalReserved = reservations.values.sum()
        val projected = usedBytes() + totalReserved + deltaBytes
        if (projected > maxBytes) return false
        if (availableDiskBytes() - deltaBytes < diskFloorBytes) return false
        reservations[reservationId] = current + deltaBytes
        true
    }

    /** Releases the reservation (completion, abort, failure — idempotent). */
    fun release(reservationId: String) = synchronized(lock) {
        reservations.remove(reservationId)
    }

    /** Total reserved-but-not-yet-written bytes across every store. */
    fun reservedBytes(): Long = synchronized(lock) {
        reservations.values.sum()
    }

    /** Number of live reservations (diagnostics/tests). */
    fun reservationCount(): Int = synchronized(lock) {
        reservations.size
    }

    companion object {
        /** Re-check cadence of the incremental sinks: 1 MiB of staged bytes. */
        const val GROWTH_RECHECK_BYTES: Long = 1024L * 1024L
    }
}

/**
 * F5 — [MediaDownloadOutput] decorator whose stream re-checks the shared quota
 * ledger as bytes land (covers known Content-Length up front via the transport's
 * first grow and unknown lengths incrementally every
 * [SharedQuotaLedger.GROWTH_RECHECK_BYTES]). A breach throws
 * [MediaQuotaExceededException] from `write` — the transport rethrows it
 * unwrapped, so the owning service surfaces its honest QUOTA outcome and ABORTS
 * the staged target (the previous good object survives). [abort] releases the
 * reservation; [commit] leaves it to the caller's finally-release (the bytes are
 * then on disk and counted by [SharedQuotaLedger.usedBytes]).
 */
class QuotaCheckedDownloadOutput(
    private val delegate: MediaDownloadOutput,
    private val ledger: SharedQuotaLedger,
    private val reservationId: String,
) : MediaDownloadOutput {

    override val stream: OutputStream = QuotaCheckedStream(delegate.stream)

    override fun commit(): Boolean = delegate.commit()

    override fun abort() {
        ledger.release(reservationId)
        delegate.abort()
    }

    private inner class QuotaCheckedStream(target: OutputStream) : FilterOutputStream(target) {
        /** Total bytes written through this stream so far. */
        private var staged = 0L

        /** Bytes already reserved through the ledger (review finding 8: exact accounting — the pre-fix bookkeeping re-added the just-grown write every cycle and over-reserved by up to a buffer per recheck). */
        private var reserved = 0L

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(source: ByteArray, offset: Int, length: Int) {
            if (length <= 0) return
            // Reserve BEFORE the bytes land: the first write reserves its full
            // length; afterwards every GROWTH_RECHECK_BYTES of UNRESERVED staged
            // bytes triggers the next incremental growth. `staged + length -
            // reserved` is exactly the not-yet-reserved share of this write —
            // never double-counted.
            val unreserved = staged + length - reserved
            val checkNow = staged == 0L || unreserved >= SharedQuotaLedger.GROWTH_RECHECK_BYTES
            if (checkNow && !ledger.grow(reservationId, unreserved)) {
                throw MediaQuotaExceededException()
            }
            if (checkNow) reserved = staged + length
            out.write(source, offset, length)
            staged += length
        }
    }
}

/**
 * F5 — [ChunkWriter] decorator with the same incremental ledger re-checks for
 * course-episode transfers (each staged chunk byte is accounted; a breach throws
 * [MediaQuotaExceededException], the service deletes the staged sequence and
 * reports the honest QUOTA outcome — the previous good episode survives).
 */
class QuotaCheckedChunkWriter(
    private val delegate: ChunkWriter,
    private val ledger: SharedQuotaLedger,
    private val reservationId: String,
) : ChunkWriter {

    /** Total bytes written so far / already reserved (review finding 8: exact accounting). */
    private var staged = 0L
    private var reserved = 0L

    override fun write(buffer: ByteArray, length: Int) {
        if (length <= 0) return
        val unreserved = staged + length - reserved
        val checkNow = staged == 0L || unreserved >= SharedQuotaLedger.GROWTH_RECHECK_BYTES
        if (checkNow && !ledger.grow(reservationId, unreserved)) {
            throw MediaQuotaExceededException()
        }
        if (checkNow) reserved = staged + length
        delegate.write(buffer, length)
        staged += length
    }

    override fun finish(): ChunkSequenceMeta? = delegate.finish()

    /** Releases the reservation and discards the staged chunks. */
    fun abort() {
        ledger.release(reservationId)
    }
}
