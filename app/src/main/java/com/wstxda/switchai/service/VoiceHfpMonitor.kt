package com.wstxda.switchai.service

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import rikka.shizuku.Shizuku

/** Own a shell log monitor only for the lifetime of an actual ChatGPT Voice notification. */
internal class VoiceHfpMonitor(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private var binding: ServiceConnection? = null
    private var serviceArgs: Shizuku.UserServiceArgs? = null
    private var generation = 0L

    fun start(onSpeakerVolume: () -> Unit, onHangUp: () -> Unit) {
        stop()
        val ready = runCatching {
            Shizuku.pingBinder() && !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!ready) {
            Log.w(TAG, "HFP monitor unavailable: Shizuku not running or not authorized")
            return
        }
        val token = ++generation
        val startedAt = System.currentTimeMillis()
        val args = Shizuku.UserServiceArgs(ComponentName(context, VoiceHfpShellService::class.java))
            .daemon(false).processNameSuffix("voice_hfp").tag("voicefix_hfp_v24").version(3)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (generation != token || binding !== this) return
                val callback = object : IVoiceHfpCallback.Stub() {
                    override fun onReady(ok: Boolean) {
                        handler.post {
                            if (generation != token) return@post
                            Log.i(TAG, "HFP shell monitor ready=$ok")
                            if (!ok) stop()
                        }
                    }
                    override fun onHangUp(eventTimeMs: Long) {
                        handler.post {
                            if (generation != token || binding == null) return@post
                            val age = System.currentTimeMillis() - eventTimeMs
                            if (eventTimeMs < startedAt || age !in 0L..3000L) return@post
                            onHangUp()
                        }
                    }
                    override fun onSpeakerVolume(eventTimeMs: Long) {
                        handler.post {
                            if (generation != token || binding == null) return@post
                            val age = System.currentTimeMillis() - eventTimeMs
                            if (eventTimeMs < startedAt || age !in 0L..3000L) return@post
                            onSpeakerVolume()
                        }
                    }
                    override fun onStopped() {
                        handler.post {
                            if (generation == token) {
                                Log.w(TAG, "HFP shell monitor stopped")
                                stop()
                            }
                        }
                    }
                }
                runCatching { IVoiceHfpMonitor.Stub.asInterface(binder).start(callback) }
                    .onFailure { Log.w(TAG, "HFP monitor start failed", it); stop() }
            }
            override fun onServiceDisconnected(name: ComponentName) {
                if (generation == token && binding === this) {
                    Log.w(TAG, "HFP monitor disconnected")
                    stop()
                }
            }
        }
        binding = connection
        serviceArgs = args
        runCatching { Shizuku.bindUserService(args, connection) }
            .onFailure { Log.w(TAG, "HFP monitor bind failed", it); stop() }
    }

    fun stop() {
        ++generation // Discard queued callbacks from a previous Voice session.
        val connection = binding
        val args = serviceArgs
        binding = null
        serviceArgs = null
        if (connection != null && args != null) {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
                .onFailure { Log.w(TAG, "HFP monitor unbind failed", it) }
        }
    }

    private companion object { const val TAG = "VoiceFixControls" }
}
