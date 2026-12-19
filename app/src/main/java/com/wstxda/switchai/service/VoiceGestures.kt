package com.wstxda.switchai.service

import android.app.Notification
import java.util.Locale

/** True means the action will mute. Unknown or contradictory metadata is unsafe to send. */
internal fun muteTarget(title: CharSequence?, semantic: Int): Boolean? {
    val label = when (title?.toString()?.trim()?.lowercase(Locale.ROOT)) {
        "mute", "mute microphone", "mute mic" -> true
        "unmute", "unmute microphone", "unmute mic" -> false
        else -> null
    }
    val target = when (semantic) {
        Notification.Action.SEMANTIC_ACTION_MUTE -> true
        Notification.Action.SEMANTIC_ACTION_UNMUTE -> false
        Notification.Action.SEMANTIC_ACTION_NONE -> return label
        else -> return null
    }
    return target.takeIf { label == null || label == target }
}

/** All times use elapsedRealtime. A speaker command is stronger evidence than a gain delta. */
internal class MuteGestures {
    private var settleUntil = 0L
    private var speakerAfter = 0L
    private var deltaAfter = 0L
    private var pendingSince: Long? = null
    private var explicit = false
    val pending get() = pendingSince != null

    fun reset(now: Long) {
        settleUntil = now + 1800
        speakerAfter = now + 400
        deltaAfter = now + 1800
        pendingSince = null
        explicit = false
    }

    fun settling(now: Long) = now < settleUntil
    fun suppressDelta(now: Long) = !pending && now < deltaAfter

    fun speaker(now: Long): Boolean {
        if (now < speakerAfter) return false
        settleUntil = 0L
        if (!pending) pendingSince = now
        explicit = true
        return true
    }

    fun delta(now: Long) {
        if (!pending && now >= deltaAfter) pendingSince = now
    }

    fun feedback(now: Long) {
        // A delayed confirmation for the last request must not erase a new command.
        deltaAfter = maxOf(deltaAfter, now + 400)
    }

    fun dispatch(now: Long, send: (Boolean) -> Boolean): Boolean? {
        val start = pendingSince ?: return null
        if (now - start < 120) return null
        pendingSince = null
        val sent = send(explicit)
        explicit = false
        speakerAfter = now + if (sent) 600 else 300
        deltaAfter = maxOf(deltaAfter, now + if (sent) 900 else 300)
        return sent
    }
}
