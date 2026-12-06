package com.cms.student.security

/**
 * JVM-test fake for [TrustedClockAnchorStore] (test sources only — production
 * always uses [EncryptedTrustedClockAnchorStore]). [failWrites] simulates a
 * persistence failure: reads keep returning the last accepted anchor.
 * [corrupt] simulates an unreadable record (read() = absent → the clock fails closed).
 */
class FakeTrustedClockAnchorStore : TrustedClockAnchorStore {
    var anchor: TrustedClockAnchor? = null
        private set
    var failWrites = false
    var corrupted = false
    var writes = 0
        private set

    override fun read(): TrustedClockAnchor? = if (corrupted) null else anchor

    override fun write(anchor: TrustedClockAnchor): Boolean {
        if (failWrites) return false
        writes++
        this.anchor = anchor
        return true
    }

    /** Simulates a corrupted/undecipherable persisted record. */
    fun corrupt() {
        corrupted = true
    }
}
