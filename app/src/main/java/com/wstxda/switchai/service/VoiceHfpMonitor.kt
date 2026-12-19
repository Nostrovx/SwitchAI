package com.wstxda.switchai.service

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import rikka.shizuku.Shizuku

/** Own a shell log monitor only for the lifetime of an actual ChatGPT Voice notification. */
internal class VoiceHfpMonitor(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private var binding: ServiceConnection? = null
    private var serviceArgs: Shizuku.UserServiceArgs? = null
    private var generation = 0L
    private var startedElapsed = 0L
    private var heartbeatElapsed = 0L
    private var ready = false
    private var acceptFrom = 0L

    fun discardEarlierEvents() { acceptFrom = System.currentTimeMillis() }

    fun healthy(): Boolean {
        if (binding == null) return false
        val now = SystemClock.elapsedRealtime()
        return if (ready) now - heartbeatElapsed < 8000L else now - startedElapsed < 10000L
    }
    fun status(): String = when {
        binding == null -> "not bound"
        !ready -> "connecting"
        healthy() -> "alive · heartbeat ${SystemClock.elapsedRealtime() - heartbeatElapsed} ms ago"
        else -> "heartbeat overdue"
    }

    fun start(onSpeakerVolume: () -> Unit, onHangUp: () -> Unit) {
        stop()
        val authorized = runCatching {
            Shizuku.pingBinder() && !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!authorized) {
            VoiceDiagnostics.w(context, TAG, "HFP monitor unavailable: Shizuku not running or not authorized")
            return
        }
        val token = ++generation
        startedElapsed = SystemClock.elapsedRealtime()
        VoiceDiagnostics.i(context, TAG, "HFP monitor binding")
        discardEarlierEvents()
        val args = Shizuku.UserServiceArgs(ComponentName(context, VoiceHfpShellService::class.java))
            .daemon(false).processNameSuffix("voice_hfp").tag("voicefix_hfp_v24").version(5)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (generation != token || binding !== this) return
                val callback = object : IVoiceHfpCallback.Stub() {
                    override fun onReady(ok: Boolean) {
                        val received = SystemClock.elapsedRealtime()
                        handler.post {
                            if (generation != token) return@post
                            if (!ok) {
                                VoiceDiagnostics.w(context, TAG, "HFP shell monitor failed")
                                stop()
                            } else {
                                if (!ready) VoiceDiagnostics.i(context, TAG, "HFP shell monitor ready=true")
                                ready = true
                                heartbeatElapsed = received
                            }
                        }
                    }
                    override fun onHangUp(eventTimeMs: Long) {
                        handler.post {
                            if (generation != token || binding == null) return@post
                            val now = System.currentTimeMillis()
                            val age = now - eventTimeMs
                            if (!HfpEvent.HANG_UP.fresh(eventTimeMs, acceptFrom, now)) {
                                VoiceDiagnostics.d(context, TAG, "HFP hang-up rejected: stale event age=$age")
                                return@post
                            }
                            VoiceDiagnostics.i(context, TAG, "HFP hang-up callback age=$age ms")
                            onHangUp()
                        }
                    }
                    override fun onSpeakerVolume(eventTimeMs: Long) {
                        handler.post {
                            if (generation != token || binding == null) return@post
                            val now = System.currentTimeMillis()
                            val age = now - eventTimeMs
                            if (!HfpEvent.SPEAKER.fresh(eventTimeMs, acceptFrom, now)) {
                                VoiceDiagnostics.d(context, TAG, "HFP speaker event rejected: stale event age=$age")
                                return@post
                            }
                            VoiceDiagnostics.i(context, TAG, "HFP speaker callback age=$age ms")
                            onSpeakerVolume()
                        }
                    }
                    override fun onStopped() {
                        handler.post {
                            if (generation == token) {
                                VoiceDiagnostics.w(context, TAG, "HFP shell monitor stopped")
                                stop()
                            }
                        }
                    }
                }
                runCatching { IVoiceHfpMonitor.Stub.asInterface(binder).start(callback) }
                    .onFailure { VoiceDiagnostics.w(context, TAG, "HFP monitor start failed", it); stop() }
            }
            override fun onBindingDied(name: ComponentName) {
                if (generation == token && binding === this) {
                    VoiceDiagnostics.w(context, TAG, "HFP binding died")
                    stop()
                }
            }
            override fun onNullBinding(name: ComponentName) {
                if (generation == token && binding === this) {
                    VoiceDiagnostics.w(context, TAG, "HFP null binding")
                    stop()
                }
            }
            override fun onServiceDisconnected(name: ComponentName) {
                if (generation == token && binding === this) {
                    VoiceDiagnostics.w(context, TAG, "HFP monitor disconnected")
                    stop()
                }
            }
        }
        binding = connection
        serviceArgs = args
        runCatching { Shizuku.bindUserService(args, connection) }
            .onFailure { VoiceDiagnostics.w(context, TAG, "HFP monitor bind failed", it); stop() }
    }

    fun stop() {
        ++generation // Discard queued callbacks from a previous Voice session.
        val connection = binding
        val args = serviceArgs
        binding = null
        serviceArgs = null
        ready = false
        startedElapsed = 0L
        heartbeatElapsed = 0L
        if (connection != null && args != null) {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
                .onFailure { VoiceDiagnostics.w(context, TAG, "HFP monitor unbind failed", it) }
        }
    }

    private companion object { const val TAG = "VoiceFixControls" }
}
