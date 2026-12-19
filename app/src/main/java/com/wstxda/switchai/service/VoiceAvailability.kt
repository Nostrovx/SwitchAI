package com.wstxda.switchai.service

/** Grace period starts at the first removal and cannot be extended by duplicate callbacks. */
internal class VoiceAbsence {
    private var since: Long? = null
    val pending get() = since != null

    fun begin(now: Long) {
        if (since == null) since = now
    }

    fun cancel() { since = null }

    fun confirmed(now: Long, communicating: Boolean, requestedEnd: Boolean): Boolean {
        val start = since ?: return false
        val grace = when {
            requestedEnd -> 400L
            communicating -> 8000L
            else -> 1500L
        }
        return now - start >= grace
    }
}

/** Only a new, explicit headset command can supersede an unconfirmed mute request. */
internal fun canRequestMute(explicit: Boolean, sinceLast: Long, pending: Boolean): Boolean =
    sinceLast >= 600L && (!pending || sinceLast >= 2500L || (explicit && sinceLast >= 1100L))

/** A key may be reused after removal, so the generation and deadline must also match. */
internal data class HangUpAttempt(val key: String, val generation: Long, val started: Long) {
    fun current(key: String?, generation: Long, now: Long): Boolean =
        key == this.key && generation == this.generation && now - started in 0L..3000L
}
