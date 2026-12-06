package com.cms.student.bridge

import java.util.UUID

/**
 * W1a (2026-12) — the pure ordering-arrangement logic of the Ordering question
 * type (ترتيب). The student's selected SEQUENCE is the answer: the exact order
 * is captured, persisted, restored, and transmitted unchanged, and the server
 * grades it against the expected sequence (the same items in a different order
 * are a DIFFERENT answer). This object holds every arrangement decision so the
 * JVM tests can pin it without Android types:
 *
 *  - [initialDisplayOrder] — the deterministic initial-display shuffle of an
 *    UNANSWERED Ordering question. The offline package payload ships its
 *    options already deterministically shuffled server-side, but older app
 *    builds downloaded packages whose payload options were in BANK order — the
 *    payload order is never the answer, so the client applies its OWN
 *    deterministic shuffle as defense in depth: a stable sort of the options by
 *    FNV-1a of `"questionId:optionId"` (tie-break by the optionId string). The
 *    function is PURE (never [Math.random], never [System.currentTimeMillis]),
 *    so the same question always renders the same initial order across process
 *    death and restarts;
 *  - [restoredOrInitial] — a restored pending answer's ordered sequence WINS
 *    over the shuffle (the student's own arrangement must render back exactly as
 *    they left it), but only when it is a valid arrangement of the question's
 *    CURRENT options (a stale/partial sequence from an older package falls back
 *    to the deterministic initial display);
 *  - [moveOption] — one up/down move. Moves never ADD or REMOVE an option, so
 *    a partial arrangement can never exist (and never be captured).
 */
object OrderingArrangement {

    private const val FNV_OFFSET_BASIS = 0x811c9dc5L
    private const val FNV_PRIME = 0x01000193L
    private const val FNV_32_MASK = 0xffffffffL

    /**
     * FNV-1a (32-bit) of the string `"questionId:optionId"` — the stable
     * per-option ordering key of the deterministic initial display. Public
     * surface for the JVM test that pins the exact hash values (computed
     * independently of this implementation).
     */
    fun stableOptionHash(questionId: UUID, optionId: UUID): Long {
        var hash = FNV_OFFSET_BASIS
        for (byte in "$questionId:$optionId".toByteArray(Charsets.UTF_8)) {
            hash = ((hash xor (byte.toLong() and 0xffL)) * FNV_PRIME) and FNV_32_MASK
        }
        return hash
    }

    /**
     * The deterministic initial-display order of an unanswered Ordering
     * question: a stable sort of [optionIds] by [stableOptionHash] (tie-break:
     * the optionId string, lexicographic). Pure — identical across invocations,
     * processes, and devices for the same (questionId, optionIds).
     */
    fun initialDisplayOrder(questionId: UUID, optionIds: List<UUID>): List<UUID> =
        optionIds.sortedWith(compareBy({ stableOptionHash(questionId, it) }, { it.toString() }))

    /**
     * The arrangement to render: the restored pending sequence when it is a
     * valid arrangement of the question's current options (a permutation —
     * same ids, same count, no duplicates by construction), else the
     * deterministic initial display. The restored sequence is returned VERBATIM
     * (the student's order is the answer — never re-sorted).
     */
    fun restoredOrInitial(questionId: UUID, optionIds: List<UUID>, restored: List<UUID>?): List<UUID> {
        if (restored != null && restored.isNotEmpty() &&
            restored.size == optionIds.size && restored.toSet() == optionIds.toSet()
        ) {
            return restored.toList()
        }
        return initialDisplayOrder(questionId, optionIds)
    }

    /**
     * One up/down move of the option at [position] ([delta] is -1 for up, +1
     * for down). Out-of-bounds positions or targets return the arrangement
     * unchanged — a move never removes, adds, or reorders anything but the two
     * adjacent neighbors, so the arrangement always stays a permutation of the
     * question's options.
     */
    fun moveOption(arrangement: List<UUID>, position: Int, delta: Int): List<UUID> {
        if (arrangement.isEmpty() || delta == 0) return arrangement.toList()
        val target = position + delta
        if (position !in arrangement.indices || target !in arrangement.indices) return arrangement.toList()
        val updated = arrangement.toMutableList()
        val moved = updated.removeAt(position)
        updated.add(target, moved)
        return updated
    }
}
