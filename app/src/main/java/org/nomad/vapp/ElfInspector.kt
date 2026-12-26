// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class ElfInfo(
    val elfClass: Int,
    val machine: Int,
    val type: Int,
    val interpreter: String?
) {
    fun describe(): String =
        "ELF class=$elfClass machine=$machine type=$type PT_INTERP=${interpreter ?: "<none>"}"
}

object ElfInspector {
    fun inspect(file: File): ElfInfo {
        RandomAccessFile(file, "r").use { input ->
            require(input.length() >= 64) { "ELF header truncated: ${input.length()} bytes" }
            val header = ByteArray(64)
            input.readFully(header)
            require(
                header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
                    header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()
            ) { "Not an ELF file" }
            require(header[4].toInt() == 2 && header[5].toInt() == 1) {
                "Expected ELF64 little-endian"
            }
            val bytes = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val type = bytes.getShort(16).toInt() and 0xffff
            val machine = bytes.getShort(18).toInt() and 0xffff
            val programOffset = bytes.getLong(32)
            val programEntrySize = bytes.getShort(54).toInt() and 0xffff
            val programCount = bytes.getShort(56).toInt() and 0xffff
            require(programEntrySize >= 56 && programOffset >= 0) { "Invalid ELF program headers" }
            var interpreter: String? = null
            for (index in 0 until programCount) {
                val offset = programOffset + index.toLong() * programEntrySize
                require(offset + 56 <= input.length()) { "ELF program header outside file" }
                input.seek(offset)
                val entry = ByteArray(56)
                input.readFully(entry)
                val program = ByteBuffer.wrap(entry).order(ByteOrder.LITTLE_ENDIAN)
                if (program.getInt(0) == 3) {
                    val stringOffset = program.getLong(8)
                    val stringSize = program.getLong(32)
                    require(stringOffset >= 0 && stringSize in 1..4096 &&
                        stringOffset + stringSize <= input.length()
                    ) { "Invalid PT_INTERP" }
                    input.seek(stringOffset)
                    val raw = ByteArray(stringSize.toInt())
                    input.readFully(raw)
                    interpreter = raw.takeWhile { it != 0.toByte() }.toByteArray()
                        .toString(Charsets.UTF_8)
                    break
                }
            }
            return ElfInfo(header[4].toInt(), machine, type, interpreter)
        }
    }
}
