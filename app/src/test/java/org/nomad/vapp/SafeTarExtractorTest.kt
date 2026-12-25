package org.nomad.vapp

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files

class SafeTarExtractorTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun extractsFilesAndPreservesInternalSymbolicLinks() {
        val archive = tar {
            directory(".")
            directory("usr")
            directory("usr/bin")
            file("usr/bin/tool", "tool contents")
            symlink("bin", "usr/bin")
        }
        val destination = temporaryFolder.newFolder("rootfs")

        SafeTarExtractor(changeMode = { _, _ -> }).extract(ByteArrayInputStream(archive), destination)

        assertEquals(
            "tool contents",
            String(Files.readAllBytes(destination.toPath().resolve("usr/bin/tool")), Charsets.UTF_8)
        )
        assertTrue(Files.isSymbolicLink(destination.toPath().resolve("bin")))
        assertEquals(
            "usr/bin",
            Files.readSymbolicLink(destination.toPath().resolve("bin")).toString()
        )
    }

    @Test
    fun copiesHardLinksInsteadOfCreatingUnsupportedAndroidHardLinks() {
        val archive = tar {
            hardLink("usr/bin/tool-copy", "usr/bin/tool")
            directory("usr")
            directory("usr/bin")
            file("usr/bin/tool", "shared contents")
        }
        val destination = temporaryFolder.newFolder("rootfs")

        SafeTarExtractor(changeMode = { _, _ -> }).extract(ByteArrayInputStream(archive), destination)

        assertEquals(
            "shared contents",
            String(
                Files.readAllBytes(destination.toPath().resolve("usr/bin/tool-copy")),
                Charsets.UTF_8
            )
        )
        assertFalse(Files.isSymbolicLink(destination.toPath().resolve("usr/bin/tool-copy")))
    }

    @Test
    fun includesCopiedHardLinkBytesInExpansionLimit() {
        val archive = tar {
            hardLink("tool-copy", "tool")
            file("tool", "123456")
        }
        val destination = temporaryFolder.newFolder("rootfs")

        val failure = runCatching {
            SafeTarExtractor(maximumExpandedBytes = 10, changeMode = { _, _ -> })
                .extract(ByteArrayInputStream(archive), destination)
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertFalse(destination.toPath().resolve("tool-copy").toFile().exists())
    }

    @Test
    fun rejectsArchiveDirectoryTraversal() {
        val archive = tar { file("../outside", "unsafe") }
        val destination = temporaryFolder.newFolder("rootfs")

        val failure = runCatching {
            SafeTarExtractor(changeMode = { _, _ -> }).extract(ByteArrayInputStream(archive), destination)
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertFalse(temporaryFolder.root.toPath().resolve("outside").toFile().exists())
    }

    @Test
    fun rejectsEscapingSymbolicLinksAndEntriesTraversingThem() {
        val archive = tar {
            symlink("escape", "../../outside")
            file("escape/file", "unsafe")
        }
        val destination = temporaryFolder.newFolder("rootfs")

        val failure = runCatching {
            SafeTarExtractor(changeMode = { _, _ -> }).extract(ByteArrayInputStream(archive), destination)
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertFalse(temporaryFolder.root.toPath().resolve("outside").toFile().exists())
    }

    @Test
    fun rejectsSpecialDeviceAndPipeEntries() {
        val archive = tar { fifo("dev/unsafe") }
        val destination = temporaryFolder.newFolder("rootfs")

        val failure = runCatching {
            SafeTarExtractor(changeMode = { _, _ -> }).extract(ByteArrayInputStream(archive), destination)
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertFalse(destination.toPath().resolve("dev/unsafe").toFile().exists())
    }

    private fun tar(block: TarBuilder.() -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(bytes).use { stream ->
            TarBuilder(stream).block()
        }
        return bytes.toByteArray()
    }

    private class TarBuilder(private val output: TarArchiveOutputStream) {
        fun directory(name: String) {
            output.putArchiveEntry(TarArchiveEntry(name + "/").apply { mode = 0x1ff })
            output.closeArchiveEntry()
        }

        fun file(name: String, contents: String) {
            val bytes = contents.toByteArray()
            output.putArchiveEntry(TarArchiveEntry(name).apply {
                mode = 0x1a4
                size = bytes.size.toLong()
            })
            output.write(bytes)
            output.closeArchiveEntry()
        }

        fun symlink(name: String, target: String) {
            output.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_SYMLINK).apply {
                linkName = target
            })
            output.closeArchiveEntry()
        }

        fun hardLink(name: String, target: String) {
            output.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_LINK).apply {
                linkName = target
            })
            output.closeArchiveEntry()
        }

        fun fifo(name: String) {
            output.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_FIFO))
            output.closeArchiveEntry()
        }
    }
}
