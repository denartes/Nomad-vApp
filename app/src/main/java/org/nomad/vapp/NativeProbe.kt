// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class NativeProbe(private val context: Context) {
    @Volatile
    var lastPid: Int = -1
        private set

    fun nativeDeterministicResult(): Int =
        request(ProbeProtocol.DETERMINISTIC).getInt("integer")

    fun nativeMemoryProbe(directory: String): String =
        request(ProbeProtocol.MEMORY, Bundle().apply { putString("directory", directory) })
            .getString("result").orEmpty()

    fun nativePtraceProbe(): String =
        request(ProbeProtocol.PTRACE).getString("result").orEmpty()

    fun nativeRun(arguments: Array<String>, timeoutMs: Int): String =
        request(
            ProbeProtocol.RUN,
            Bundle().apply {
                putStringArray("arguments", arguments)
                putInt("timeoutMs", timeoutMs)
            }
        ).getString("result").orEmpty()

    fun nativeChmod(path: String, mode: Int): String =
        request(
            ProbeProtocol.CHMOD,
            Bundle().apply {
                putString("path", path)
                putInt("mode", mode)
            }
        ).getString("result").orEmpty()

    private fun request(operation: Int, arguments: Bundle = Bundle()): Bundle {
        val connected = java.util.concurrent.CountDownLatch(1)
        val remote = AtomicReference<Messenger?>()
        val failure = AtomicReference<String?>()
        val responses = LinkedBlockingQueue<Bundle>()
        val replyMessenger = Messenger(Handler(Looper.getMainLooper()) { message ->
            responses.offer(message.data)
            true
        })
        val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: android.os.IBinder) {
                remote.set(Messenger(binder))
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                failure.set("Native probe service disconnected")
                responses.offer(Bundle().apply { putString("error", failure.get()) })
                connected.countDown()
            }

            override fun onBindingDied(name: ComponentName) {
                failure.set("Native probe service binding died")
                responses.offer(Bundle().apply { putString("error", failure.get()) })
                connected.countDown()
            }

            override fun onNullBinding(name: ComponentName) {
                failure.set("Native probe service returned a null binding")
                responses.offer(Bundle().apply { putString("error", failure.get()) })
                connected.countDown()
            }
        }
        val intent = Intent(context, NativeProbeService::class.java)
        check(context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)) {
            "Unable to bind the isolated native probe service"
        }
        var servicePid = -1
        try {
            check(connected.await(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                "Timed out connecting to native probe service"
            }
            failure.get()?.let { error -> error(error) }
            val service = checkNotNull(remote.get()) { "Native probe service is unavailable" }
            service.send(Message.obtain(null, ProbeProtocol.HELLO).apply { replyTo = replyMessenger })
            val hello = checkNotNull(responses.poll(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                "Timed out receiving native probe service handshake"
            }
            servicePid = hello.getInt("pid", -1)
            lastPid = servicePid

            service.send(Message.obtain(null, operation).apply {
                data = arguments
                replyTo = replyMessenger
            })
            val response = responses.poll(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (response == null) {
                if (servicePid > 0 && helperProcessStillOwned(servicePid)) {
                    Process.killProcess(servicePid)
                }
                error("Native probe service PID=$servicePid timed out after " +
                    "$RESPONSE_TIMEOUT_SECONDS seconds")
            }
            response.getString("error")?.let(::error)
            return response
        } finally {
            context.unbindService(serviceConnection)
        }
    }

    private fun helperProcessStillOwned(pid: Int): Boolean = try {
        val command = java.io.File("/proc/$pid/cmdline").readBytes()
            .toString(Charsets.UTF_8)
            .substringBefore('\u0000')
        command.startsWith(context.packageName) && command != context.packageName
    } catch (_: Exception) {
        false
    }

    companion object {
        private const val CONNECT_TIMEOUT_SECONDS = 10L
        private const val RESPONSE_TIMEOUT_SECONDS = 15L
    }
}

internal object ProbeProtocol {
    const val HELLO = 0
    const val DETERMINISTIC = 1
    const val MEMORY = 2
    const val PTRACE = 3
    const val RUN = 4
    const val CHMOD = 5
}
