// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process

internal class NativeProbeBridge {
    external fun nativeDeterministicResult(): Int
    external fun nativeMemoryProbe(directory: String): String
    external fun nativePtraceProbe(): String
    external fun nativeRun(arguments: Array<String>, timeoutMs: Int): String
    external fun nativeChmod(path: String, mode: Int): String

    companion object {
        init {
            System.loadLibrary("nomadprobe")
        }
    }
}

class NativeProbeService : Service() {
    private lateinit var thread: HandlerThread
    private lateinit var messenger: Messenger
    private val bridge by lazy { NativeProbeBridge() }

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("nomad-native-probes").apply { start() }
        messenger = Messenger(Handler(thread.looper, ::handleMessage))
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun handleMessage(message: Message): Boolean {
        val reply = message.replyTo ?: return true
        val result = Bundle().apply { putInt("pid", Process.myPid()) }
        try {
            when (message.what) {
                ProbeProtocol.HELLO -> Unit
                ProbeProtocol.DETERMINISTIC ->
                    result.putInt("integer", bridge.nativeDeterministicResult())
                ProbeProtocol.MEMORY ->
                    result.putString(
                        "result",
                        bridge.nativeMemoryProbe(message.data.getString("directory").orEmpty())
                    )
                ProbeProtocol.PTRACE ->
                    result.putString("result", bridge.nativePtraceProbe())
                ProbeProtocol.RUN ->
                    result.putString(
                        "result",
                        bridge.nativeRun(
                            message.data.getStringArray("arguments") ?: emptyArray(),
                            message.data.getInt("timeoutMs")
                        )
                    )
                ProbeProtocol.CHMOD ->
                    result.putString(
                        "result",
                        bridge.nativeChmod(
                            message.data.getString("path").orEmpty(),
                            message.data.getInt("mode")
                        )
                    )
                else -> error("Unknown native probe operation: ${message.what}")
            }
        } catch (failure: Throwable) {
            result.putString(
                "error",
                "${failure.javaClass.name}: ${failure.message ?: "<no message>"}"
            )
        }
        return try {
            reply.send(Message.obtain(null, message.what).apply { data = result })
            true
        } catch (_: android.os.RemoteException) {
            false
        }
    }

    override fun onDestroy() {
        thread.quitSafely()
        super.onDestroy()
    }
}
