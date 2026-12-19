package com.wstxda.switchai.service

import org.junit.Assert.*
import org.junit.Test

class VoiceSessionTest {
    private val gap = VoiceAbsence().apply { begin(1000) }

    @Test fun notificationRepostCancelsTeardown() {
        assertFalse(gap.confirmed(2400, communicating = false, requestedEnd = false))
        gap.cancel()
        assertFalse(gap.pending)
        assertFalse(gap.confirmed(20000, false, false))
    }

    @Test fun repeatedRemovalDoesNotPostponeCleanup() {
        gap.begin(2200)
        assertTrue(gap.confirmed(2500, false, false))
    }

    @Test fun activeAudioExtendsOnlyUnexpectedRemoval() {
        assertFalse(gap.confirmed(8999, true, false))
        assertTrue(gap.confirmed(9000, true, false))
        assertFalse(gap.confirmed(1399, true, true))
        assertTrue(gap.confirmed(1400, true, true))
    }

    @Test fun delayedHangUpCannotCrossSessionOrDeadline() {
        val attempt = HangUpAttempt("voice", generation = 4, started = 5000)
        assertTrue(attempt.current("voice", 4, 6800))
        assertFalse(attempt.current("replacement", 4, 6800))
        assertFalse(attempt.current("voice", 5, 6800))
        assertFalse(attempt.current(null, 4, 6800))
        assertFalse(attempt.current("voice", 4, 8001))
    }

    @Test fun probeRequiresFreshEchoFromCurrentReader() {
        val probe = HfpProbe(123)
        val line = "1234.321 401 302 I VoiceFixProbe: ${probe.message(8000)}"
        assertTrue(probe.received(line, 8010))
        assertFalse(HfpProbe(124).received(line, 8010))
        assertFalse(probe.received(line, 12000))
        assertFalse(probe.received("unrelated", 8010))
    }

    @Test fun nativeAndStackHangupAreDeduplicatedAfterLongSession() {
        val events = HfpEvents(1000)
        val native = "7200.000 11 22 I bt_btif_hf: HF Upstream event:BTA_AG_AT_CHUP_EVT(1)"
        val oplus = "7200.100 11 22 D oplus_btif_hf: event = BTA_AG_AT_CHUP_EVT(1)"
        val stack = "7200.200 11 22 D HeadsetStateMachine: STACK_EVENT: EVENT_TYPE_HANGUP_CALL[9], valInt=0"
        assertEquals(HfpEvent.HANG_UP, events.read(native, 7204000)?.first)
        assertNull(events.read(oplus, 7204000))
        assertNull(events.read(stack, 7204000))
        assertEquals(HfpEvent.HANG_UP, HfpEvents(1000).read(stack, 7200300)?.first)
        assertNull(HfpEvents(1000).read(native, 7205001))
        assertNull(HfpEvents(7200001).read(native, 7200100))
    }

    @Test fun rejectsMicrophoneGainAndUnrelatedLogs() {
        val events = HfpEvents(1000)
        val prefix = "2.000 11 22 D HeadsetStateMachine: STACK_EVENT: EVENT_TYPE_VOLUME_CHANGED[6], valInt="
        assertNull(events.read(prefix + "1", 2001))
        assertNull(events.read(prefix + "01", 2001))
        assertNull(events.read("2.000 11 22 I unrelated: event = BTA_AG_AT_CHUP_EVT(1)", 2001))
        assertEquals(HfpEvent.SPEAKER, events.read(prefix + "0", 2001)?.first)
        assertNull(events.read("2.100 11 22 I bt_btif_hf: HF Upstream event:BTA_AG_SPK_EVT(0)", 2110))
    }
}
