// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VmProvisionerTest {
    @Test
    fun persistentDiskIsCreatedOnceAndExistingContentsArePreserved() {
        val directory = Files.createTempDirectory("nomad-guest-disk").toFile()
        try {
            val disk = provisionPersistentDisk(directory, 4096)
            RandomAccessFile(disk, "rw").use { it.write("guest data".toByteArray()) }

            val provisionedAgain = provisionPersistentDisk(directory, 4096)

            assertEquals(disk, provisionedAgain)
            assertEquals(4096L, disk.length())
            assertEquals("guest data", disk.readBytes().take(10).toByteArray().toString(Charsets.UTF_8))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun unexpectedExistingDiskIsPreservedInsteadOfReplaced() {
        val directory = Files.createTempDirectory("nomad-guest-disk-size").toFile()
        try {
            val disk = File(directory, "guest-data.raw").apply {
                writeBytes("keep this disk".toByteArray())
            }
            val original = disk.readBytes()

            assertThrows(IllegalStateException::class.java) {
                provisionPersistentDisk(directory, 4096)
            }

            assertTrue(original.contentEquals(disk.readBytes()))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun activeDiskLockPreventsProvisioningOrConcurrentUse() {
        val directory = Files.createTempDirectory("nomad-guest-disk-lock").toFile()
        try {
            val disk = File(directory, "guest-data.raw")
            GuestDiskLock.acquire(disk).use {
                assertThrows(IllegalStateException::class.java) {
                    provisionPersistentDisk(directory, 4096)
                }
                assertFalse(disk.exists())
            }

            assertTrue(provisionPersistentDisk(directory, 4096).isFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun alpineBootArgumentsIdentifyAttachedModloopDevice() {
        assertTrue(LocalVmService.ALPINE_KERNEL_ARGUMENTS.contains("modloop=/dev/vdb"))
    }

    @Test
    fun pinnedAssetRequiresExactSizeAndDigest() {
        val directory = Files.createTempDirectory("nomad-pinned-asset").toFile()
        try {
            val asset = File(directory, "kernel").apply {
                writeBytes("verified kernel bytes".toByteArray())
            }

            assertTrue(
                fileMatchesPinnedDigest(
                    asset,
                    asset.length(),
                    "9b3897985a24e408de1622f771203aae6af7e480156c25eb0f3a955a67c1239c"
                )
            )
            assertFalse(fileMatchesPinnedDigest(asset, asset.length() + 1, ""))
            assertFalse(fileMatchesPinnedDigest(asset, asset.length(), "00".repeat(32)))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun completedPartialDownloadIsPromotedOnlyWhenPinned() {
        val directory = Files.createTempDirectory("nomad-complete-download").toFile()
        try {
            val partial = File(directory, "kernel.part").apply {
                writeBytes("verified kernel bytes".toByteArray())
            }
            val destination = File(directory, "kernel")
            val digest = "9b3897985a24e408de1622f771203aae6af7e480156c25eb0f3a955a67c1239c"

            assertTrue(
                promoteCompletedPinnedDownload(
                    partial,
                    destination,
                    partial.length(),
                    digest
                )
            )
            assertTrue(destination.isFile)
            assertFalse(partial.exists())

            val invalidPartial = File(directory, "invalid.part").apply {
                writeBytes("unverified bytes".toByteArray())
            }
            assertFalse(
                promoteCompletedPinnedDownload(
                    invalidPartial,
                    File(directory, "invalid"),
                    invalidPartial.length(),
                    digest
                )
            )
            assertFalse(invalidPartial.exists())
        } finally {
            directory.deleteRecursively()
        }
    }
}
