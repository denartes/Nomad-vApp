// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import java.util.Base64
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal data class GuestCommandResult(
    val stdoutBytes: ByteArray,
    val stderrBytes: ByteArray,
    val exitCode: Int
) {
    val stdout: String get() = String(stdoutBytes, Charsets.UTF_8)
    val stderr: String get() = String(stderrBytes, Charsets.UTF_8)
}

internal object AlpineInstallCommands {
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
        modprobe ext4
        mkdir -p /mnt/nomad
        umount /mnt/nomad/boot 2>/dev/null || true
        umount /mnt/nomad 2>/dev/null || true
        rootdev=
        guest_partitions=0
        for part in /dev/vda[0-9]*; do
            [ -b "${'$'}part" ] || continue
            guest_partitions=${'$'}((guest_partitions + 1))
            [ "${'$'}(blkid -s TYPE -o value "${'$'}part" 2>/dev/null)" = ext4 ] || continue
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
            case "${'$'}boot_spec" in
                UUID=*) bootdev=${'$'}(blkid -U "${'$'}{boot_spec#UUID=}");;
                LABEL=*) bootdev=${'$'}(blkid -L "${'$'}{boot_spec#LABEL=}");;
                *) bootdev=${'$'}boot_spec;;
            esac
            [ -b "${'$'}bootdev" ] || { echo 'Installed /boot partition was not found' >&2; exit 1; }
            mkdir -p /mnt/nomad/boot
            mount -t ext4 -o ro,noload "${'$'}bootdev" /mnt/nomad/boot
        else
            bootdev=${'$'}rootdev
        fi
        root_uuid=${'$'}(blkid -s UUID -o value "${'$'}rootdev")
        [ -n "${'$'}root_uuid" ] || { echo 'Installed root filesystem has no UUID' >&2; exit 1; }
        test -s /mnt/nomad/boot/vmlinuz-virt
        test -s /mnt/nomad/boot/initramfs-virt
        echo 'INSTALLATION_FOUND=1'
        printf 'ROOT_UUID=%s\n' "${'$'}root_uuid"
        printf 'KERNEL_BYTES=%s\n' "${'$'}(wc -c < /mnt/nomad/boot/vmlinuz-virt | tr -d ' ')"
        printf 'KERNEL_SHA256=%s\n' "${'$'}(sha256sum /mnt/nomad/boot/vmlinuz-virt | cut -d ' ' -f 1)"
        printf 'INITRAMFS_BYTES=%s\n' "${'$'}(wc -c < /mnt/nomad/boot/initramfs-virt | tr -d ' ')"
        printf 'INITRAMFS_SHA256=%s\n' "${'$'}(sha256sum /mnt/nomad/boot/initramfs-virt | cut -d ' ' -f 1)"
        printf 'BOOT_UUID=%s\n' "${'$'}(blkid -s UUID -o value "${'$'}bootdev")"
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
    private val streamedOutput = ByteArrayOutputStream()
    private val streamedInput = StringBuilder()
    @Volatile private var response: GuestCommandResult? = null
    @Volatile private var failure: RuntimeException? = null
    private var beginSearchFrom = 0
    private var stderrSearchFrom = 0
    private var exitSearchFrom = 0
    private var stdoutStart = -1
    private var stderrStart = -1
    private var exitIndex = -1

    @Synchronized
    fun accept(text: String): GuestCommandResult? {
        if (completed.count == 0L) return response
        val normalized = serialFilter.accept(text).replace("\r", "")
        if (onProgress != null) return acceptStreamed(normalized)
        output.append(normalized)
        if (output.length > maxEncodedBytes * 2 + 1024) {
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
                beginSearchFrom = (output.length - beginMarker.length + 1).coerceAtLeast(0)
                return null
            }
            stdoutStart = begin + beginMarker.length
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
        return true
    }

    companion object {
        const val DEFAULT_OUTPUT_BYTES = 256 * 1024
        const val MAX_OUTPUT_BYTES = 32 * 1024 * 1024

        fun newToken(): String = UUID.randomUUID().toString().replace("-", "")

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
            return "__nomad_id='$token'; __nomad_cmd=\$(printf %s '$command64' | base64 -d); " +
                "__nomad_out=/tmp/nomad-out-\$__nomad_id; " +
                "__nomad_err=/tmp/nomad-err-\$__nomad_id; " +
                "sh -c \"\$__nomad_cmd\" >\"\$__nomad_out\" 2>\"\$__nomad_err\"; " +
                "__nomad_rc=\$?; " +
                "printf '\\n%s_BEGIN_%s\\n' NOMAD \"\$__nomad_id\"; " +
                "head -c $maxOutputBytes \"\$__nomad_out\" | base64 | tr -d '\\n'; " +
                "printf '\\n%s_STDERR_%s\\n' NOMAD \"\$__nomad_id\"; " +
                "head -c $maxOutputBytes \"\$__nomad_err\" | base64 | tr -d '\\n'; " +
                "printf '\\n%s_EXIT_%s_%s\\n' NOMAD \"\$__nomad_id\" \"\$__nomad_rc\"; " +
                "rm -f \"\$__nomad_out\" \"\$__nomad_err\"\n"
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
        private fun decodeBytes(encoded: String): ByteArray = try {
            Base64.getDecoder().decode(encoded)
        } catch (failure: IllegalArgumentException) {
            throw IllegalStateException("Guest command returned malformed output.", failure)
        }
    }
}
