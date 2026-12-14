package com.wstxda.switchai.activity

import kotlin.math.log10

/** Energy-based adaptive VAD with a rolling low-percentile floor and hysteresis.
 *  It is not a neural speech classifier; other nearby voices can trigger it. */
internal class AdaptiveVoiceGate(silenceMs: Int) {
    enum class State { CALIBRATING, IDLE, START, VOICE, QUIET, END, REJECT }
    private val quietFramesNeeded = (silenceMs.coerceIn(300, 1500) + 19) / 20
    private val window = DoubleArray(75)
    private var pos = 0
    private var used = 0
    private var frames = 0
    private var onset = 0
    private var voiced = 0
    private var quiet = 0
    private var active = false
    var noise = 70.0
        private set
    var lastVoiceFrame = 0
        private set
    val threshold: Double get() = maxOf(if (active) 105.0 else 150.0, noise * if (active) 1.65 else 2.4)
    fun dbfs(rms: Double) = (20.0 * log10(maxOf(1.0, rms) / 32768.0)).coerceIn(-90.0, 0.0)

    fun update(rms: Double): State {
        frames++
        window[pos] = rms; pos = (pos + 1) % window.size; used = minOf(used + 1, window.size)
        // Calibrate with 300 ms of ambient audio on each recording. Pre-roll is retained.
        if (frames <= 15) {
            if (frames == 15) noise = maxOf(20.0, window.copyOf(used).sorted()[used / 5])
            return State.CALIBRATING
        }
        if (frames % 5 == 0) {
            val sorted = window.copyOf(used).sorted()
            val low = maxOf(20.0, sorted[used / 5])
            val high = sorted[(used * 9 / 10).coerceAtMost(used - 1)]
            // Follow rising stationary noise even during a segment, but resist
            // raising the threshold into varying-energy speech. Decrease slowly.
            val steady = used >= 60 && high / low < 1.45
            val alpha = when {
                low < noise -> 0.12
                !active -> 0.22
                steady -> 0.25
                else -> 0.015
            }
            noise = (noise + alpha * (low - noise)).coerceIn(20.0, 12000.0)
        }
        val loud = rms > threshold
        if (!active) {
            onset = if (loud) onset + 1 else 0
            if (onset < 3) return State.IDLE
            active = true; voiced = onset; quiet = 0; lastVoiceFrame = frames
            return State.START
        }
        if (loud) {
            voiced++; quiet = 0; lastVoiceFrame = frames
            return State.VOICE
        }
        quiet++
        if (quiet < quietFramesNeeded) return State.QUIET
        val valid = voiced >= 7
        active = false; onset = 0; voiced = 0; quiet = 0
        return if (valid) State.END else State.REJECT
    }
}
