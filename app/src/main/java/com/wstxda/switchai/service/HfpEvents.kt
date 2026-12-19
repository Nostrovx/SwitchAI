package com.wstxda.switchai.service

internal enum class HfpEvent(val debounceMs: Long, val maxAgeMs: Long) {
    HANG_UP(1000, 5000), SPEAKER(500, 3000);

    fun fresh(time: Long, start: Long, now: Long) =
        time >= start && now - time in 0L..maxAgeMs
}

/** Parse only incoming headset commands. Never retain raw log lines. */
internal class HfpEvents(private val start: Long) {
    private val last = mutableMapOf<HfpEvent, Long>()
    private val speaker = Regex("""EVENT_TYPE_VOLUME_CHANGED(?:\[\d+\])?,\s*valInt=0(?:,|\s|$)""")
    private val hangUp = Regex("""\bEVENT_TYPE_HANGUP_CALL(?:\[\d+\])?(?:,|\s|$)""")

    fun read(line: String, now: Long): Pair<HfpEvent, Long>? {
        val native = line.contains(" bt_btif_hf:") || line.contains(" oplus_btif_hf:")
        val stack = line.contains(" HeadsetStateMachine:") && line.contains("STACK_EVENT:")
        val event = when {
            native && (line.contains("HF Upstream event:BTA_AG_AT_CHUP_EVT(") ||
                line.contains("event = BTA_AG_AT_CHUP_EVT(")) -> HfpEvent.HANG_UP
            stack && hangUp.containsMatchIn(line) -> HfpEvent.HANG_UP
            native && (line.contains("HF Upstream event:") || line.contains("event = BTA_AG_")) &&
                (line.contains("BTA_AG_SPK_EVT(") || line.contains("BTA_AG_AT_VGS_EVT(")) -> HfpEvent.SPEAKER
            stack && speaker.containsMatchIn(line) -> HfpEvent.SPEAKER
            else -> return null
        }
        val stamp = line.trimStart().substringBefore(' ').toDoubleOrNull() ?: return null
        val time = (stamp * 1000).toLong()
        if (!event.fresh(time, start, now)) return null
        val previous = last[event]
        if (previous != null && time - previous < event.debounceMs) return null
        last[event] = time
        return event to time
    }
}

/** A heartbeat must pass through the same logcat pipe and reader as headset events. */
internal class HfpProbe(private val id: Long) {
    private val prefix = "VoiceFixProbe: check-$id-"
    fun message(now: Long) = "check-$id-$now"

    fun received(line: String, now: Long): Boolean {
        val sent = line.substringAfter(prefix, "").trim().toLongOrNull() ?: return false
        return now - sent in 0L..3000L
    }
}
