// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.TimeUnit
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
    fun alpineBootUsesRemoteModloopAndTrustedRepositories() {
        val arguments = LocalVmService.alpineKernelArguments(null)
        assertFalse(arguments.contains("modloop=/dev/vdb"))
        assertTrue(arguments.contains("modloop=https://"))
        assertTrue(VmProvisioner.MODLOOP_URL.startsWith("https://"))
        assertTrue(VmProvisioner.ALPINE_REPOSITORY_URL.endsWith("/v3.22/main"))
    }

    @Test
    fun legacyDiskCanGrowWithoutChangingItsExistingBytes() {
        val directory = Files.createTempDirectory("nomad-disk-upgrade").toFile()
        try {
            val existing = File(directory, "guest-data.raw").apply {
                RandomAccessFile(this, "rw").use { file ->
                    file.setLength(4096)
                    file.seek(0)
                    file.write("keep".toByteArray())
                }
            }
            val original = existing.readBytes()
            val grown = provisionPersistentDisk(directory, 8192, 4096)
            assertEquals(8192L, grown.length())
            assertTrue(original.contentEquals(existing.readBytes().copyOf(original.size)))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun installedBootPairIsVerifiedAndSelectedForPersistentRootBoot() {
        val directory = Files.createTempDirectory("nomad-installed-boot").toFile()
        try {
            val uuid = "12345678-1234-1234-1234-123456789abc"
            val bootUuid = "abcdef12-3456-7890-abcd-ef1234567890"
            val kernel = byteArrayOf(1, 2, 3)
            val initramfs = byteArrayOf(4, 5, 6)
            storeInstalledBootFiles(directory, uuid, kernel, initramfs, bootUuid)

            val installed = loadInstalledBootFiles(directory)

            assertEquals(uuid, installed?.rootUuid)
            assertEquals(bootUuid, installed?.bootUuid)
            assertTrue(installed?.kernel?.readBytes()?.contentEquals(kernel) == true)
            assertTrue(
                File(directory, "installed-boot.properties").readText()
                    .contains("kernel_bytes=3\n")
            )
            assertTrue(
                File(directory, "installed-boot.properties").readText()
                    .contains("initramfs_bytes=3\n")
            )
            assertTrue(
                LocalVmService.alpineKernelArguments(uuid).contains("root=UUID=$uuid")
            )
            assertTrue(LocalVmService.alpineKernelArguments(uuid).contains("rootwait"))
            val tracker = VmBootTracker("test", uuid)
            assertTrue(tracker.probeCommand.length <= 2048)
            assertTrue(tracker.probeCommand.contains(uuid))
            assertTrue(tracker.probeCommand.contains("PASS: persistent ext4 root"))
            assertTrue(tracker.probeCommand.contains("sed -n"))
            assertFalse(tracker.probeCommand.contains("blkid -s"))
            File(directory, "installed-vmlinuz-virt").writeBytes(byteArrayOf(0))
            assertThrows(IllegalStateException::class.java) {
                loadInstalledBootFiles(directory)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun installedDiskInspectionUsesExt4AndNeverFormatsUnidentifiedPartitions() {
        val inspection = AlpineInstallCommands.mountInstalledBoot
        assertTrue(inspection.contains("modprobe ext4"))
        assertTrue(inspection.contains("mount -t ext4 -o ro,noload"))
        assertTrue(inspection.contains("INSTALLATION_FOUND=0"))
        assertTrue(inspection.contains("guest_partitions"))
        assertTrue(inspection.contains("refusing to format the guest disk"))
        assertTrue(inspection.contains("KERNEL_SHA256="))
        assertTrue(inspection.contains("INITRAMFS_SHA256="))
        assertTrue(inspection.contains("blkid \"${'$'}part\""))
        assertFalse(inspection.contains("blkid -s"))
        assertFalse(inspection.contains("blkid -U"))
        assertFalse(inspection.contains("blkid -L"))
        assertTrue(inspection.contains("Filesystem probe failed"))
        assertTrue(inspection.contains("utility blkid is missing"))
        assertTrue(inspection.contains("unsupported or missing"))
        assertTrue(inspection.contains("root UUID is missing or unsupported"))
        assertTrue(inspection.contains("for candidate in /dev/vda[0-9]*"))
        assertTrue(inspection.contains("boot_key"))
    }

    @Test
    fun parsesActualBusyBoxBlkidOutputForTypeUuidAndLabel() {
        val sample = "/dev/vda2: UUID=\"00299830-11af-4280-b8d9-14f48d004dbe\" TYPE=\"ext4\""
        val command = AlpineInstallCommands.blkidFieldParser +
            "\nprintf '%s\\n' \"${'$'}(nomad_blkid_field TYPE '$sample')\" " +
            "\"${'$'}(nomad_blkid_field UUID '$sample')\"\n"
        val process = ProcessBuilder("sh", "-c", command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText().trim().lines()
        assertTrue(process.waitFor(1, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
        assertEquals(listOf("ext4", "00299830-11af-4280-b8d9-14f48d004dbe"), output)
        val labelProcess = ProcessBuilder(
            "sh",
            "-c",
            AlpineInstallCommands.blkidFieldParser +
                "\nnomad_blkid_field LABEL '/dev/vda1: UUID=\"1234\" TYPE=\"ext4\" LABEL=\"alpine-boot\"'\n"
        ).start()
        assertEquals("alpine-boot", labelProcess.inputStream.bufferedReader().readText().trim())
        assertTrue(labelProcess.waitFor(1, TimeUnit.SECONDS))
        assertTrue(AlpineInstallCommands.blkidFieldParser.contains("TYPE|UUID|LABEL"))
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
            val bytes = "verified kernel bytes".toByteArray()
            val digest = "9b3897985a24e408de1622f771203aae6af7e480156c25eb0f3a955a67c1239c"
            assertTrue(verifyExportedBootAsset(bytes, bytes.size, digest))
            assertFalse(verifyExportedBootAsset(bytes, bytes.size + 1, digest))
            assertFalse(verifyExportedBootAsset(bytes, bytes.size, "00".repeat(32)))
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
