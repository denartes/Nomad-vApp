// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class ElfInspectorTest {
    @Test
    fun readsStaticArm64ElfWithoutInterpreter() {
        val elf = makeElf(interpreter = null)
        try {
            val info = ElfInspector.inspect(elf)
            assertEquals(183, info.machine)
            assertEquals(2, info.type)
            assertEquals(null, info.interpreter)
        } finally {
            elf.delete()
        }
    }

    @Test
    fun readsDynamicElfInterpreter() {
        val elf = makeElf(interpreter = "/lib/ld-linux-aarch64.so.1")
        try {
            val info = ElfInspector.inspect(elf)
            assertEquals(183, info.machine)
            assertEquals(3, info.type)
            assertEquals("/lib/ld-linux-aarch64.so.1", info.interpreter)
        } finally {
            elf.delete()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsTruncatedElf() {
        val elf = File.createTempFile("nomad-elf-test", ".bin")
        try {
            elf.writeBytes(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
            ElfInspector.inspect(elf)
        } finally {
            elf.delete()
        }
    }

    private fun makeElf(interpreter: String?): File {
        val interpreterBytes = interpreter?.toByteArray(Charsets.UTF_8)?.plus(0) ?: byteArrayOf()
        val programOffset = 64
        val stringOffset = programOffset + 56
        val content = ByteArray(stringOffset + interpreterBytes.size)
        content[0] = 0x7f
        content[1] = 'E'.code.toByte()
        content[2] = 'L'.code.toByte()
        content[3] = 'F'.code.toByte()
        content[4] = 2
        content[5] = 1
        val header = ByteBuffer.wrap(content).order(ByteOrder.LITTLE_ENDIAN)
        header.putShort(16, if (interpreter == null) 2 else 3)
        header.putShort(18, 183)
        header.putLong(32, programOffset.toLong())
        header.putShort(54, 56)
        header.putShort(56, if (interpreter == null) 0 else 1)
        if (interpreter != null) {
            header.putInt(programOffset, 3)
            header.putLong(programOffset + 8, stringOffset.toLong())
            header.putLong(programOffset + 32, interpreterBytes.size.toLong())
            interpreterBytes.copyInto(content, stringOffset)
        }
        return File.createTempFile("nomad-elf-test", ".bin").apply { writeBytes(content) }
    }
}
