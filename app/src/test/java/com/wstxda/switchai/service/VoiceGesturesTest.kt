package com.wstxda.switchai.service

import android.app.Notification.Action
import org.junit.Assert.*
import org.junit.Test

class VoiceGesturesTest {
    private val gestures = MuteGestures().apply { reset(0) }

    @Test fun speakerAtVolumeLimitArmsBeforeDeltaFallback() {
        assertFalse(gestures.speaker(399))
        gestures.delta(400)
        assertFalse(gestures.pending)
        assertTrue(gestures.speaker(400))
        assertFalse(gestures.settling(450))
        assertNull(gestures.dispatch(519) { error("too early") })
        assertEquals(true, gestures.dispatch(520) { it })
        assertNull(gestures.dispatch(900) { error("duplicate") })
    }

    @Test fun coalescesDeltaAndSpeakerAndIgnoresRestoreEcho() {
        gestures.delta(1800)
        assertTrue(gestures.speaker(1850))
        assertEquals(true, gestures.dispatch(1920) { it })
        assertFalse(gestures.speaker(2100))
        gestures.delta(2600)
        assertFalse(gestures.pending)
        gestures.delta(2820)
        assertEquals(true, gestures.dispatch(2940) { !it })
    }

    @Test fun failedSendDoesNotBlockNextCommandForFullEchoWindow() {
        gestures.speaker(2000)
        assertEquals(false, gestures.dispatch(2120) { false })
        assertFalse(gestures.speaker(2350))
        assertTrue(gestures.speaker(2550))
        assertEquals(true, gestures.dispatch(2670) { it })
    }

    @Test fun lateFeedbackDoesNotErasePendingGesture() {
        gestures.speaker(2000)
        gestures.feedback(2050)
        assertFalse(gestures.suppressDelta(2100))
        assertEquals(true, gestures.dispatch(2120) { it })
        assertTrue(gestures.suppressDelta(2200))
    }

    @Test fun routeLossDropsGestureAndRestartsArming() {
        gestures.speaker(2000)
        gestures.reset(2080)
        assertNull(gestures.dispatch(2300) { error("wrong headset") })
        assertFalse(gestures.speaker(2300))
        assertTrue(gestures.settling(3000))
    }

    @Test fun onlyDeliberateGestureCanRetryUnconfirmedRequestEarly() {
        assertFalse(canRequestMute(true, 599, false))
        assertFalse(canRequestMute(true, 1099, true))
        assertTrue(canRequestMute(true, 1100, true))
        assertFalse(canRequestMute(false, 1800, true))
        assertTrue(canRequestMute(false, 2500, true))
    }

    @Test fun recognizesSemanticAndLegacyMuteActionsWithoutGuessing() {
        assertEquals(true, muteTarget("Silenciar", Action.SEMANTIC_ACTION_MUTE))
        assertEquals(false, muteTarget(null, Action.SEMANTIC_ACTION_UNMUTE))
        assertEquals(false, muteTarget(" Unmute MIC ", Action.SEMANTIC_ACTION_NONE))
        assertEquals(true, muteTarget("Mute microphone", Action.SEMANTIC_ACTION_NONE))
        assertNull(muteTarget("Mute", Action.SEMANTIC_ACTION_UNMUTE))
        assertNull(muteTarget("Mute", Action.SEMANTIC_ACTION_STOP))
        assertNull(muteTarget("Mute notifications", Action.SEMANTIC_ACTION_NONE))
    }
}
