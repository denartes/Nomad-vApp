// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import java.util.Base64
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal data class GuestCommandResult(
    val stdoutBytes: ByteArray,
    val stderrBytes: ByteArray,
    val exitCode: Int
) {
    val stdout: String get() = String(stdoutBytes, Charsets.UTF_8)
    val stderr: String get() = String(stderrBytes, Charsets.UTF_8)
}

internal data class GuestCommandTransport(
    val uploadPath: String?,
    val uploadRequests: List<String>,
    val verifyRequest: String?,
    val executeRequest: String
)

internal object AlpineInstallCommands {
    val blkidFieldParser = """
        nomad_blkid_field() {
            case "${'$'}1" in TYPE|UUID|LABEL) ;;
                *) return 2;;
            esac
            printf '%s\n' "${'$'}2" |
                sed -n "s/.*${'$'}1=\"\\([^\"]*\\)\".*/\\1/p"
        }
    """.trimIndent()

    val installSystem = """
        set -e
        cat > /etc/apk/repositories <<'NOMAD_REPOSITORIES'
        https://dl-cdn.alpinelinux.org/alpine/v3.22/main
        https://dl-cdn.alpinelinux.org/alpine/v3.22/community
        NOMAD_REPOSITORIES
        apk update
        apk add --no-cache alpine-conf
        cat > /etc/network/interfaces <<'NOMAD_INTERFACES'
        auto lo
        iface lo inet loopback
        auto eth0
        iface eth0 inet dhcp
        NOMAD_INTERFACES
        grep -q '^ttyAMA0:' /etc/inittab ||
            printf '%s\n' 'ttyAMA0::respawn:/bin/sh' >> /etc/inittab
        rc-update add networking boot
        ERASE_DISKS=/dev/vda BOOTLOADER=none setup-disk -m sys -k virt -s 0 /dev/vda
    """.trimIndent()

    val mountInstalledBoot = """
        set -e
        $blkidFieldParser
        modprobe ext4
        mkdir -p /mnt/nomad
        umount /mnt/nomad/boot 2>/dev/null || true
        umount /mnt/nomad 2>/dev/null || true
        if ! command -v blkid >/dev/null 2>&1; then
            echo 'Filesystem probe utility blkid is missing; preserving guest disk.' >&2
            exit 1
        fi
        rootdev=
        guest_partitions=0
        for part in /dev/vda[0-9]*; do
            [ -b "${'$'}part" ] || continue
            guest_partitions=${'$'}((guest_partitions + 1))
            if ! blkid_output=${'$'}(blkid "${'$'}part" 2>/dev/null); then
                echo "Filesystem probe failed for ${'$'}part; preserving guest disk." >&2
                exit 1
            fi
            filesystem_type=${'$'}(nomad_blkid_field TYPE "${'$'}blkid_output")
            if [ -z "${'$'}filesystem_type" ]; then
                echo "Filesystem type is unsupported or missing for ${'$'}part; preserving guest disk." >&2
                exit 1
            fi
            [ "${'$'}filesystem_type" = ext4 ] || continue
            if mount -t ext4 -o ro,noload "${'$'}part" /mnt/nomad 2>/dev/null &&
                [ -f /mnt/nomad/etc/alpine-release ]; then
                rootdev=${'$'}part
                break
            fi
            umount /mnt/nomad 2>/dev/null || true
        done
        if [ -z "${'$'}rootdev" ]; then
            [ "${'$'}guest_partitions" -eq 0 ] || {
                echo 'Existing guest partitions could not be identified as an installed Alpine system; refusing to format the guest disk.' >&2
                exit 1
            }
            echo 'INSTALLATION_FOUND=0'
            exit 0
        fi
        boot_spec=${'$'}(awk '${'$'}2 == "/boot" { print ${'$'}1; exit }' /mnt/nomad/etc/fstab)
        if [ -n "${'$'}boot_spec" ]; then
            bootdev=
            case "${'$'}boot_spec" in
                UUID=*|LABEL=*)
                    boot_key=${'$'}{boot_spec%%=*}
                    boot_value=${'$'}{boot_spec#*=}
                    for candidate in /dev/vda[0-9]*; do
                        [ -b "${'$'}candidate" ] || continue
                        if ! candidate_info=${'$'}(blkid "${'$'}candidate" 2>/dev/null); then
                            echo "Filesystem probe failed for ${'$'}candidate; preserving guest disk." >&2
                            exit 1
                        fi
                        candidate_value=${'$'}(nomad_blkid_field "${'$'}boot_key" "${'$'}candidate_info")
                        [ -n "${'$'}candidate_value" ] || continue
                        if [ "${'$'}candidate_value" = "${'$'}boot_value" ]; then
                            bootdev=${'$'}candidate
                            break
                        fi
                    done
                    ;;
                *) bootdev=${'$'}boot_spec;;
            esac
            [ -b "${'$'}bootdev" ] || { echo 'Installed /boot partition was not found' >&2; exit 1; }
            mkdir -p /mnt/nomad/boot
            mount -t ext4 -o ro,noload "${'$'}bootdev" /mnt/nomad/boot
        else
            bootdev=${'$'}rootdev
        fi
        root_info=${'$'}(blkid "${'$'}rootdev") || {
            echo 'Installed root filesystem probe failed; preserving guest disk.' >&2
            exit 1
        }
        root_uuid=${'$'}(nomad_blkid_field UUID "${'$'}root_info")
        [ -n "${'$'}root_uuid" ] || {
            echo 'Installed root UUID is missing or unsupported; preserving guest disk.' >&2
            exit 1
        }
        test -s /mnt/nomad/boot/vmlinuz-virt
        test -s /mnt/nomad/boot/initramfs-virt
        echo 'INSTALLATION_FOUND=1'
        printf 'ROOT_UUID=%s\n' "${'$'}root_uuid"
        printf 'KERNEL_BYTES=%s\n' "${'$'}(wc -c < /mnt/nomad/boot/vmlinuz-virt | tr -d ' ')"
        printf 'KERNEL_SHA256=%s\n' "${'$'}(sha256sum /mnt/nomad/boot/vmlinuz-virt | cut -d ' ' -f 1)"
        printf 'INITRAMFS_BYTES=%s\n' "${'$'}(wc -c < /mnt/nomad/boot/initramfs-virt | tr -d ' ')"
        printf 'INITRAMFS_SHA256=%s\n' "${'$'}(sha256sum /mnt/nomad/boot/initramfs-virt | cut -d ' ' -f 1)"
        boot_info=${'$'}(blkid "${'$'}bootdev") || {
            echo 'Installed boot filesystem probe failed; preserving guest disk.' >&2
            exit 1
        }
        boot_uuid=${'$'}(nomad_blkid_field UUID "${'$'}boot_info")
        [ -n "${'$'}boot_uuid" ] || { echo 'Installed boot filesystem has no UUID' >&2; exit 1; }
        printf 'BOOT_UUID=%s\n' "${'$'}boot_uuid"
    """.trimIndent()

    val networkDiagnostics = """
        printf 'DHCP interfaces:\n'
        ip -4 addr
        if ip -4 addr show dev eth0 | grep -q 'inet '; then
            echo 'DHCP address: PASS'
        else
            echo 'DHCP address: FAIL'
        fi
        printf 'Routes:\n'
        ip route
        if ip route | grep -q '^default '; then
            echo 'Default route: PASS'
        else
            echo 'Default route: FAIL'
        fi
        printf 'Resolver:\n'
        cat /etc/resolv.conf
        printf 'DNS test:\n'
        nslookup dl-cdn.alpinelinux.org
        printf 'DNS exit status: %s\n' "${'$'}?"
        printf 'DNS-independent TCP test to 1.1.1.1:443:\n'
        busybox nc -z -w 10 1.1.1.1 443
        printf 'Raw TCP exit status: %s\n' "${'$'}?"
        printf 'Repository host TCP 443 test:\n'
        busybox nc -z -w 10 dl-cdn.alpinelinux.org 443
        printf 'Repository TCP exit status: %s\n' "${'$'}?"
        printf 'HTTPS repository test:\n'
        wget -T 20 -O /dev/null \
            https://dl-cdn.alpinelinux.org/alpine/v3.22/main/aarch64/APKINDEX.tar.gz
        printf 'HTTPS exit status: %s\n' "${'$'}?"
        apk update
        printf 'APK exit status: %s\n' "${'$'}?"
        printf 'Installed packages:\n'
        apk info
    """.trimIndent()
}

internal class GuestCommandCapture(
    private val token: String,
    private val maxOutputBytes: Int = DEFAULT_OUTPUT_BYTES,
    private val onProgress: ((String) -> Unit)? = null
) {
    private val maxEncodedBytes = maxOutputBytes / 3 * 4 + 8
    private val serialFilter = SerialTextFilter()
    private val output = StringBuilder()
    private val completed = CountDownLatch(1)
    private val uploadAckSignal = Semaphore(0)
    private val streamedOutput = ByteArrayOutputStream()
    private val streamedInput = StringBuilder()
    private val controlLine = StringBuilder()
    @Volatile private var response: GuestCommandResult? = null
    @Volatile private var failure: RuntimeException? = null
    private var beginSearchFrom = 0
    private var stderrSearchFrom = 0
    private var exitSearchFrom = 0
    private var stdoutStart = -1
    private var stderrStart = -1
    private var exitIndex = -1
    private var uploadActive = false
    @Volatile private var uploadAck = -1

    @Synchronized
    fun accept(text: String): GuestCommandResult? {
        if (completed.count == 0L) return response
        val normalized = serialFilter.accept(text).replace("\r", "")
        if (uploadActive) {
            acceptUploadControl(normalized)
            if (completed.count == 0L) return response
        }
        if (onProgress != null) return acceptStreamed(normalized)
        output.append(normalized)
        if (stdoutStart >= 0 && output.length > maxEncodedBytes * 2 + 1024) {
            failure = IllegalStateException("Guest command response exceeded its output limit.")
            completed.countDown()
            return null
        }
        val beginMarker = "NOMAD_BEGIN_$token\n"
        val stderrMarker = "NOMAD_STDERR_$token\n"
        val exitPrefix = "NOMAD_EXIT_${token}_"
        if (stdoutStart < 0) {
            val begin = findMarker(beginMarker, beginSearchFrom)
            if (begin < 0) {
                if (output.length > MAX_PREAMBLE_BYTES) {
                    val lastNewline = output.lastIndexOf("\n")
                    if (lastNewline >= 0) {
                        output.delete(0, lastNewline + 1)
                        beginSearchFrom = 0
                    } else {
                        failure = IllegalStateException(
                            "Guest command transfer produced an incomplete serial line."
                        )
                        completed.countDown()
                    }
                } else {
                    beginSearchFrom = (output.length - beginMarker.length + 1).coerceAtLeast(0)
                }
                return null
            }
            output.delete(0, begin)
            stdoutStart = beginMarker.length
            stderrSearchFrom = stdoutStart
        }
        if (stderrStart < 0) {
            val stderr = findMarker(stderrMarker, stderrSearchFrom)
            if (stderr < 0) {
                stderrSearchFrom = (output.length - stderrMarker.length + 1).coerceAtLeast(stdoutStart)
                return null
            }
            stderrStart = stderr + stderrMarker.length
            exitSearchFrom = stderrStart
        }
        if (exitIndex < 0) exitIndex = findMarker(exitPrefix, exitSearchFrom)
        if (exitIndex < 0) {
            exitSearchFrom = (output.length - exitPrefix.length + 1).coerceAtLeast(stderrStart)
            return null
        }
        val exitEnd = output.indexOf('\n', exitIndex + exitPrefix.length)
        if (exitEnd < 0) {
            return null
        }
        val code = output.substring(exitIndex + exitPrefix.length, exitEnd)
            .trimEnd('\r')
            .toIntOrNull()
        if (code == null) {
            failure = IllegalStateException("Guest command returned an invalid exit status.")
            completed.countDown()
            return null
        }
        val stdout64 = output.substring(stdoutStart, stderrStart - stderrMarker.length)
            .filterNot(Char::isWhitespace)
        val stderr64 = output.substring(stderrStart, exitIndex).filterNot(Char::isWhitespace)
        if (stdout64.length > maxEncodedBytes || stderr64.length > maxEncodedBytes) {
            failure = IllegalStateException("Guest command response exceeded its output limit.")
            completed.countDown()
            return null
        }
        return try {
            GuestCommandResult(decodeBytes(stdout64), decodeBytes(stderr64), code).also {
                response = it
                completed.countDown()
            }
        } catch (problem: RuntimeException) {
            failure = problem
            completed.countDown()
            null
        }
    }

    private fun findMarker(marker: String, from: Int): Int {
        var index = output.indexOf(marker, from)
        while (index > 0 && output[index - 1] != '\n') {
            index = output.indexOf(marker, index + 1)
        }
        return index
    }

    @Synchronized
    fun beginUpload() {
        uploadActive = true
    }

    @Synchronized
    fun finishUpload() {
        uploadActive = false
        controlLine.setLength(0)
    }

    fun awaitUploadAck(index: Int, timeoutMs: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (uploadAck < index && completed.count != 0L) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) break
            if (!uploadAckSignal.tryAcquire(remaining, TimeUnit.NANOSECONDS)) break
        }
        failure?.let { throw it }
        if (uploadAck < index) {
            throw IllegalStateException(
                "Guest command transfer incomplete: chunk $index was not acknowledged."
            )
        }
    }

    private fun acceptUploadControl(text: String) {
        for (char in text) {
            if (char == '\n') {
                val line = controlLine.toString().trim()
                val ackPrefix = "NOMAD_UPLOAD_ACK_${token}_"
                if (line.startsWith(ackPrefix)) {
                    line.removePrefix(ackPrefix).toIntOrNull()?.let {
                        uploadAck = maxOf(uploadAck, it)
                        uploadAckSignal.release()
                    }
                } else if (line == "NOMAD_UPLOAD_FAIL_$token") {
                    failure = IllegalStateException(
                        "Guest command transfer verification failed: byte count or SHA-256 did not match."
                    )
                    completed.countDown()
                    uploadAckSignal.release()
                }
                controlLine.setLength(0)
            } else {
                controlLine.append(char)
                if ((controlLine.length == 1 && char == '>') ||
                    (controlLine.length > MAX_SERIAL_LINE_BYTES && controlLine.endsWith("> "))
                ) {
                    failure = IllegalStateException(
                        "Guest shell entered a continuation prompt; command transfer was incomplete."
                    )
                    completed.countDown()
                    uploadAckSignal.release()
                    return
                }
                if (controlLine.length > MAX_PREAMBLE_BYTES) controlLine.delete(0, controlLine.length - 1)
            }
        }
    }

    private fun acceptStreamed(text: String): GuestCommandResult? {
        streamedInput.append(text)
        val progressPrefix = "NOMAD_PROGRESS_${token}_"
        val exitPrefix = "NOMAD_STREAM_EXIT_${token}_"
        while (true) {
            val newline = streamedInput.indexOf("\n")
            if (newline < 0) {
                if (streamedInput.length > maxEncodedBytes + progressPrefix.length + 64) {
                    failStream("Guest installer emitted an oversized progress line.")
                }
                return null
            }
            val line = streamedInput.substring(0, newline).trimEnd('\r')
            streamedInput.delete(0, newline + 1)
            when {
                line.startsWith(progressPrefix) -> {
                    val encoded = line.removePrefix(progressPrefix)
                    val bytes = try {
                        decodeBytes(encoded)
                    } catch (problem: RuntimeException) {
                        failStream(problem.message ?: "Guest installer progress was malformed.")
                        return null
                    }
                    if (streamedOutput.size() + bytes.size > maxOutputBytes) {
                        failStream("Guest installer output exceeded its limit.")
                        return null
                    }
                    streamedOutput.write(bytes)
                    streamedOutput.write('\n'.code)
                    onProgress?.invoke(String(bytes, Charsets.UTF_8) + "\n")
                }
                line.startsWith(exitPrefix) -> {
                    val code = line.removePrefix(exitPrefix).toIntOrNull()
                    if (code == null) {
                        failStream("Guest installer returned an invalid exit status.")
                    } else {
                        return GuestCommandResult(
                            streamedOutput.toByteArray(),
                            byteArrayOf(),
                            code
                        ).also {
                            response = it
                            completed.countDown()
                        }
                    }
                }
            }
        }
    }

    private fun failStream(message: String) {
        failure = IllegalStateException(message)
        completed.countDown()
    }

    fun await(timeoutMs: Long): GuestCommandResult? {
        if (!completed.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
        failure?.let { throw it }
        return response
    }

    fun isComplete(): Boolean = completed.count == 0L

    @Synchronized
    fun abort(reason: String): Boolean {
        if (completed.count == 0L) return false
        failure = IllegalStateException(reason)
        completed.countDown()
        uploadAckSignal.release()
        return true
    }

    companion object {
        const val DEFAULT_OUTPUT_BYTES = 256 * 1024
        const val MAX_OUTPUT_BYTES = 32 * 1024 * 1024

        fun newToken(): String = UUID.randomUUID().toString().replace("-", "")

        fun transport(
            token: String,
            command: String,
            maxOutputBytes: Int = DEFAULT_OUTPUT_BYTES,
            streamOutput: Boolean = false
        ): GuestCommandTransport {
            require(token.matches(Regex("[a-f0-9]{32}"))) { "Invalid guest command token." }
            require(command.isNotBlank() && command.toByteArray(Charsets.UTF_8).size <= MAX_TRANSFER_BYTES) {
                "Guest command must contain 1-$MAX_TRANSFER_BYTES UTF-8 bytes."
            }
            val inline = runCatching {
                if (streamOutput) streamingShellCommand(token, command)
                else shellCommand(token, command, maxOutputBytes)
            }.getOrNull()
            if (inline != null && inline.toByteArray(Charsets.UTF_8).size <= MAX_SERIAL_LINE_BYTES) {
                return GuestCommandTransport(null, emptyList(), null, inline)
            }

            val bytes = command.toByteArray(Charsets.UTF_8)
            val path = "/tmp/nomad-command-$token"
            val chunkCount = (bytes.size + UPLOAD_CHUNK_BYTES - 1) / UPLOAD_CHUNK_BYTES
            val requests = ArrayList<String>(chunkCount + 1)
            requests += "(umask 077; : > '$path') && " +
                "printf '\\nNOMAD_UPLOAD_ACK_${token}_0\\n';\n"
            repeat(chunkCount) { index ->
                val start = index * UPLOAD_CHUNK_BYTES
                val chunk = bytes.copyOfRange(start, minOf(start + UPLOAD_CHUNK_BYTES, bytes.size))
                val encoded = Base64.getEncoder().encodeToString(chunk)
                requests += "printf %s '$encoded' | base64 -d >> '$path' && " +
                    "printf '\\nNOMAD_UPLOAD_ACK_${token}_${index + 1}\\n';\n"
            }
            val verifyAck = chunkCount + 1
            val checksum = sha256(bytes)
            val verify =
                "if [ \"\$(wc -c < '$path' | tr -d ' ')\" = '${bytes.size}' ] && " +
                    "[ \"\$(sha256sum '$path' | cut -c1-64)\" = '$checksum' ]; then " +
                    "printf '\\nNOMAD_UPLOAD_ACK_${token}_$verifyAck\\n'; " +
                    "else rm -f '$path'; printf '\\nNOMAD_UPLOAD_FAIL_$token\\n'; fi\n"
            val executeCommand =
                "sh '$path'; __nomad_rc=\$?; rm -f '$path'; exit \"\$__nomad_rc\""
            val execute = if (streamOutput) streamingShellCommand(token, executeCommand)
            else shellCommand(token, executeCommand, maxOutputBytes)
            check(execute.toByteArray(Charsets.UTF_8).size <= MAX_SERIAL_LINE_BYTES) {
                "Guest command execution envelope exceeds the serial input limit."
            }
            check((requests + verify).all { it.toByteArray(Charsets.UTF_8).size <= MAX_SERIAL_LINE_BYTES }) {
                "Guest command transfer chunk exceeds the serial input limit."
            }
            return GuestCommandTransport(path, requests, verify, execute)
        }

        fun shellCommand(
            token: String,
            command: String,
            maxOutputBytes: Int = DEFAULT_OUTPUT_BYTES
        ): String {
            require(token.matches(Regex("[a-f0-9]{32}"))) { "Invalid guest command token." }
            require(command.isNotBlank() && command.length <= MAX_COMMAND_LENGTH) {
                "Guest command must contain 1-$MAX_COMMAND_LENGTH characters."
            }
            require(maxOutputBytes in 1..MAX_OUTPUT_BYTES) {
                "Guest command output limit must be between 1 and $MAX_OUTPUT_BYTES bytes."
            }
            val command64 = Base64.getEncoder().encodeToString(command.toByteArray(Charsets.UTF_8))
            return "__nomad_id='$token'; __nomad_out=/tmp/o-\$__nomad_id; " +
                "__nomad_err=/tmp/e-\$__nomad_id; " +
                "__nomad_cmd=\$(printf %s '$command64'|base64 -d); " +
                "sh -c \"\$__nomad_cmd\" >\$__nomad_out 2>\$__nomad_err; " +
                "__nomad_rc=\$?; " +
                "printf '\\nNOMAD_BEGIN_%s\\n' \$__nomad_id; " +
                "head -c $maxOutputBytes \$__nomad_out|base64|tr -d '\\n'; " +
                "printf '\\nNOMAD_STDERR_%s\\n' \$__nomad_id; " +
                "head -c $maxOutputBytes \$__nomad_err|base64|tr -d '\\n'; " +
                "printf '\\nNOMAD_EXIT_%s_%s\\n' \$__nomad_id \$__nomad_rc; " +
                "rm -f \$__nomad_out \$__nomad_err\n"
        }

        fun streamingShellCommand(token: String, command: String): String {
            require(token.matches(Regex("[a-f0-9]{32}"))) { "Invalid guest command token." }
            require(command.isNotBlank() && command.length <= MAX_COMMAND_LENGTH) {
                "Guest command must contain 1-$MAX_COMMAND_LENGTH characters."
            }
            val command64 = Base64.getEncoder().encodeToString(command.toByteArray(Charsets.UTF_8))
            return "__nomad_id='$token'; __nomad_cmd=\$(printf %s '$command64' | base64 -d); " +
                "__nomad_status=/tmp/nomad-status-\$__nomad_id; rm -f \"\$__nomad_status\"; " +
                "(sh -c \"\$__nomad_cmd\" 2>&1; __nomad_rc=\$?; " +
                "printf %s \"\$__nomad_rc\" > \"\$__nomad_status\") | tr '\\r' '\\n' | " +
                "while IFS= read -r __nomad_line || [ -n \"\$__nomad_line\" ]; do " +
                "__nomad_encoded=\$(printf %s \"\$__nomad_line\" | base64 | tr -d '\\n'); " +
                "printf '\\nNOMAD_PROGRESS_%s_%s\\n' \"\$__nomad_id\" \"\$__nomad_encoded\"; " +
                "done; __nomad_rc=\$(cat \"\$__nomad_status\" 2>/dev/null || printf 125); " +
                "printf '\\nNOMAD_STREAM_EXIT_%s_%s\\n' \"\$__nomad_id\" \"\$__nomad_rc\"; " +
                "rm -f \"\$__nomad_status\"\n"
        }

        private const val MAX_COMMAND_LENGTH = 2048
        private const val MAX_SERIAL_LINE_BYTES = 1024
        private const val UPLOAD_CHUNK_BYTES = 384
        private const val MAX_TRANSFER_BYTES = 32 * 1024 * 1024
        private const val MAX_PREAMBLE_BYTES = 4096
        private fun sha256(bytes: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
        private fun decodeBytes(encoded: String): ByteArray = try {
            Base64.getDecoder().decode(encoded)
        } catch (failure: IllegalArgumentException) {
            throw IllegalStateException("Guest command returned malformed output.", failure)
        }
    }
}
