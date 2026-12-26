// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import android.content.Context
import android.os.Build
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

internal class GuestDiskLock private constructor(
    private val channel: FileChannel,
    private val lock: FileLock
) : Closeable {
    override fun close() {
        try {
            lock.release()
        } finally {
            channel.close()
        }
    }

    companion object {
        fun acquire(disk: File): GuestDiskLock {
            val lockFile = File(disk.parentFile, "${disk.name}.lock")
            val channel = FileChannel.open(
                lockFile.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE
            )
            try {
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                checkNotNull(lock) { "Guest disk is already being provisioned or used by a VM." }
                return GuestDiskLock(channel, lock)
            } catch (failure: Exception) {
                channel.close()
                throw failure
            }
        }
    }
}

internal fun fileMatchesPinnedDigest(file: File, expectedBytes: Long, expectedSha256: String): Boolean {
    if (!file.isFile || file.length() != expectedBytes) return false
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) } == expectedSha256
}

internal fun promoteCompletedPinnedDownload(
    partial: File,
    destination: File,
    expectedBytes: Long,
    expectedSha256: String
): Boolean {
    if (!partial.isFile || partial.length() != expectedBytes) return false
    if (!fileMatchesPinnedDigest(partial, expectedBytes, expectedSha256)) {
        check(partial.delete()) { "Unable to remove invalid completed download." }
        return false
    }
    check(partial.renameTo(destination)) { "Unable to promote completed download." }
    return true
}

class VmProvisioner(private val context: Context) {
    data class Progress(val component: String, val downloaded: Long, val total: Long)

    data class RuntimeFiles(
        val kernel: File,
        val initramfs: File,
        val modloop: File,
        val disk: File
    )

    fun provision(onProgress: (Progress) -> Unit): RuntimeFiles {
        check(Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }) {
            "This build supports ARM64 Android devices only."
        }
        val directory = File(context.filesDir, "vm/alpine-$ALPINE_VERSION")
        check(directory.isDirectory || directory.mkdirs()) {
            "Unable to create runtime directory ${directory.absolutePath}"
        }
        val kernel = download(directory, KERNEL, onProgress)
        val initramfs = download(directory, INITRAMFS, onProgress)
        val modloop = download(directory, MODLOOP, onProgress)
        val disk = provisionPersistentDisk(directory, DISK_SIZE_BYTES)
        return RuntimeFiles(kernel, initramfs, modloop, disk)
    }

    private fun download(
        directory: File,
        component: Component,
        onProgress: (Progress) -> Unit
    ): File {
        val destination = File(directory, component.filename)
        if (fileMatchesPinnedDigest(destination, component.expectedBytes, component.sha256)) {
            onProgress(Progress(component.filename, component.expectedBytes, component.expectedBytes))
            return destination
        }
        if (destination.exists()) check(destination.delete()) {
            "Unable to replace invalid ${component.filename}."
        }

        val partial = File(directory, "${component.filename}.part")
        if (promoteCompletedPinnedDownload(
                partial,
                destination,
                component.expectedBytes,
                component.sha256
            )
        ) {
            onProgress(Progress(component.filename, component.expectedBytes, component.expectedBytes))
            return destination
        }
        var offset = partial.takeIf(File::isFile)?.length() ?: 0L
        if (offset > component.expectedBytes) {
            check(partial.delete()) { "Unable to discard oversized partial ${component.filename}." }
            offset = 0
        }
        val connection = URL(component.url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
            connection.connect()
            val status = connection.responseCode
            val append = offset > 0 && status == HttpURLConnection.HTTP_PARTIAL &&
                connection.getHeaderField("Content-Range")?.startsWith("bytes $offset-") == true
            if (status != HttpURLConnection.HTTP_OK && !append) {
                if (status == HttpURLConnection.HTTP_PARTIAL) {
                    error("Invalid partial response while downloading ${component.filename}.")
                }
                error("Download of ${component.filename} failed with HTTP $status.")
            }
            if (offset > 0 && !append) {
                check(partial.delete()) { "Unable to restart ${component.filename} download." }
                offset = 0
            }
            val initialOffset = offset
            FileOutputStream(partial, append).use { output ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    var downloaded = initialOffset
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        downloaded += count
                        check(downloaded <= component.expectedBytes) {
                            "Downloaded ${component.filename} exceeds its pinned size."
                        }
                        output.write(buffer, 0, count)
                        onProgress(
                            Progress(
                                component.filename,
                                downloaded,
                                component.expectedBytes
                            )
                        )
                    }
                    output.fd.sync()
                }
            }
        } finally {
            connection.disconnect()
        }

        check(partial.length() == component.expectedBytes) {
            "Incomplete ${component.filename}; retry provisioning to resume."
        }
        check(fileMatchesPinnedDigest(partial, component.expectedBytes, component.sha256)) {
            check(partial.delete()) { "Unable to remove invalid ${component.filename}." }
            "Checksum verification failed for ${component.filename}."
        }
        check(partial.renameTo(destination)) { "Unable to install ${component.filename}." }
        return destination
    }

    private data class Component(
        val filename: String,
        val url: String,
        val expectedBytes: Long,
        val sha256: String
    )

    companion object {
        const val ALPINE_VERSION = "3.22.8"
        const val DISK_SIZE_BYTES = 512L * 1024 * 1024
        private const val BUFFER_BYTES = 64 * 1024
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val BASE_URL =
            "https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/netboot-$ALPINE_VERSION"
        private val KERNEL = Component(
            "vmlinuz-virt",
            "$BASE_URL/vmlinuz-virt",
            9_642_496,
            "ebf299aa6829b15166008db24b076ac0a8b3e778c72ed66be488742aaf05d741"
        )
        private val INITRAMFS = Component(
            "initramfs-virt",
            "$BASE_URL/initramfs-virt",
            8_922_335,
            "0f7da92ca19e6b87b8f0a250e3ce84cc8335c16b2369b18d96f68cc486d638b8"
        )
        private val MODLOOP = Component(
            "modloop-virt",
            "$BASE_URL/modloop-virt",
            16_412_672,
            "fb554a7704d5abbb7a8f2dcd8d6b09f67ceaef86a1ffa5576a9dc6a1a65ec320"
        )
    }
}

internal fun provisionPersistentDisk(directory: File, expectedBytes: Long): File {
    require(expectedBytes > 0) { "Guest disk capacity must be positive." }
    val disk = File(directory, "guest-data.raw")
    GuestDiskLock.acquire(disk).use {
        if (disk.exists()) {
            check(disk.isFile && disk.length() == expectedBytes) {
                "Existing guest disk has an unexpected size; it was preserved. " +
                    "Back it up or remove it explicitly before provisioning another disk."
            }
            return disk
        }

        val partial = File(directory, "${disk.name}.part")
        if (partial.exists()) {
            check(partial.isFile && partial.delete()) {
                "Unable to remove incomplete guest disk provisioning data."
            }
        }
        try {
            RandomAccessFile(partial, "rw").use { file ->
                file.setLength(expectedBytes)
                file.fd.sync()
            }
            check(partial.length() == expectedBytes) {
                "Unable to provision the requested guest disk capacity."
            }
            check(!disk.exists()) { "An existing guest disk was preserved." }
            Files.move(partial.toPath(), disk.toPath())
        } catch (failure: Exception) {
            partial.delete()
            throw failure
        }
    }
    return disk
}
