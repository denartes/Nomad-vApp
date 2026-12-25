package org.nomad.vapp

import android.content.Context
import android.os.StatFs
import android.system.Os
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal class CortexRootfsProvisioner(
    context: Context,
    private val progress: (String) -> Unit = {}
) {
    private val filesDirectory = context.filesDir
    val rootfs = File(filesDirectory, ROOTFS_DIRECTORY)
    private val imageDirectory = File(filesDirectory, "os-images")
    private val imageLayer = File(imageDirectory, IMAGE_LAYER_NAME)

    @Synchronized
    fun provision(): File {
        val staging = File(filesDirectory, "$ROOTFS_DIRECTORY.installing")
        val backup = File(filesDirectory, "$ROOTFS_DIRECTORY.previous")
        recoverInterruptedInstall(staging, backup)
        if (isProvisioned(rootfs)) {
            progress("Debian 12 ARM64 rootfs is already provisioned.")
            return rootfs
        }

        checkAvailableStorage()
        imageDirectory.mkdirs()
        downloadAndVerifyLayer()

        check(staging.mkdirs()) { "Unable to create rootfs staging directory ${staging.absolutePath}" }

        try {
            progress("Extracting the authenticated Debian 12 ARM64 image layer.")
            BufferedInputStream(FileInputStream(imageLayer)).use { compressed ->
                org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream(compressed)
                    .use { tar ->
                        SafeTarExtractor().extract(tar, staging) { expanded ->
                            if (expanded % PROGRESS_INTERVAL_BYTES < DEFAULT_BUFFER_SIZE) {
                                progress("Extracted ${expanded / (1024 * 1024)} MiB of Debian files.")
                            }
                        }
                    }
            }
            validateDebianRootfs(staging)
            val installMarker = File(staging, ROOTFS_MARKER)
            require(!Files.exists(installMarker.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                "Rootfs archive unexpectedly contains the Nomad installation marker."
            }
            installMarker.writeText(ROOTFS_MARKER_CONTENT)
            commitStaging(staging, backup)
            progress("Debian 12 ARM64 rootfs installed at ${rootfs.absolutePath}.")
            return rootfs
        } catch (failure: Exception) {
            deleteTree(staging)
            if (backup.exists() && !rootfs.exists()) {
                move(backup.toPath(), rootfs.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            throw IllegalStateException(
                "Debian rootfs installation failed: ${failure.message ?: failure.javaClass.simpleName}",
                failure
            )
        }
    }

    fun isProvisioned(directory: File = rootfs): Boolean {
        val marker = File(directory, ROOTFS_MARKER)
        val release = File(directory, "etc/os-release")
        return marker.isFile && marker.readText() == ROOTFS_MARKER_CONTENT &&
            release.isFile && release.readText().contains("VERSION_ID=\"12\"")
    }

    fun imageLayerIsVerified(): Boolean =
        imageLayer.isFile && imageLayer.length() == IMAGE_LAYER_SIZE &&
            sha256(imageLayer) == IMAGE_LAYER_DIGEST

    private fun checkAvailableStorage() {
        val available = StatFs(filesDirectory.absolutePath).availableBytes
        val imageBytesNeeded = if (imageLayerIsVerified()) 0L else IMAGE_LAYER_SIZE
        val required = imageBytesNeeded + SafeTarExtractor.MAX_EXPANDED_BYTES +
            STORAGE_SAFETY_MARGIN_BYTES
        check(available >= required) {
            "Insufficient private storage: $available bytes available; " +
                "$required bytes required for the Debian image, rootfs extraction, and safety margin."
        }
    }

    private fun downloadAndVerifyLayer() {
        if (imageLayerIsVerified()) {
            progress("Verified the previously downloaded Debian image layer.")
            return
        }
        imageDirectory.mkdirs()
        val temporaryLayer = File(imageDirectory, "$IMAGE_LAYER_NAME.part")
        temporaryLayer.delete()
        val token = fetchRegistryToken()
        val manifest = fetchManifest(token)
        val layer = manifest.getJSONArray("layers").let { layers ->
            require(layers.length() == 1) { "Pinned Debian image has an unexpected layer count." }
            layers.getJSONObject(0)
        }
        require(layer.getString("digest") == IMAGE_LAYER_DIGEST &&
            layer.getLong("size") == IMAGE_LAYER_SIZE &&
            layer.getString("mediaType") == LAYER_MEDIA_TYPE
        ) { "Pinned Debian OCI image layer metadata did not match the expected image." }

        progress("Downloading the pinned Debian 12 ARM64 rootfs image.")
        val connection = openBlobConnection(
            "$REGISTRY_URL/v2/$IMAGE_REPOSITORY/blobs/$IMAGE_LAYER_DIGEST",
            token
        )
        try {
            check(connection.responseCode == HttpURLConnection.HTTP_OK) {
                "Debian image download failed with HTTP ${connection.responseCode}."
            }
            val reportedSize = connection.getHeaderFieldLong("Content-Length", -1)
            require(reportedSize == -1L || reportedSize == IMAGE_LAYER_SIZE) {
                "Debian image download reported an unexpected size: $reportedSize."
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            connection.inputStream.use { input ->
                FileOutputStream(temporaryLayer).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        require(received <= IMAGE_LAYER_SIZE) {
                            "Debian image download exceeded its pinned size."
                        }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        if (received % PROGRESS_INTERVAL_BYTES < count) {
                            progress("Downloaded ${received / (1024 * 1024)} of " +
                                "${IMAGE_LAYER_SIZE / (1024 * 1024)} MiB of Debian image data.")
                        }
                    }
                }
            }
            val actualDigest = digest.digest().toHexString()
            require(received == IMAGE_LAYER_SIZE && actualDigest == IMAGE_LAYER_DIGEST.removePrefix("sha256:")) {
                "Debian image integrity check failed: size=$received SHA-256=$actualDigest."
            }
            move(
                temporaryLayer.toPath(),
                imageLayer.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
            progress("Debian image SHA-256 verified: $actualDigest.")
        } finally {
            connection.disconnect()
            temporaryLayer.delete()
        }
    }

    private fun fetchRegistryToken(): String {
        val tokenConnection = openConnection(TOKEN_URL, null)
        return try {
            check(tokenConnection.responseCode == HttpURLConnection.HTTP_OK) {
                "Debian registry authentication failed with HTTP ${tokenConnection.responseCode}."
            }
            val body = tokenConnection.inputStream.use { input ->
                readBounded(input, MAX_TOKEN_RESPONSE_BYTES).toString(Charsets.UTF_8)
            }
            JSONObject(body).optString("token").ifEmpty {
                JSONObject(body).optString("access_token")
            }.also { token ->
                require(token.isNotEmpty()) { "Debian registry did not return a pull token." }
            }
        } finally {
            tokenConnection.disconnect()
        }
    }

    private fun fetchManifest(token: String): JSONObject {
        val connection = openConnection(
            "$REGISTRY_URL/v2/$IMAGE_REPOSITORY/manifests/$IMAGE_MANIFEST_DIGEST",
            token
        )
        try {
            check(connection.responseCode == HttpURLConnection.HTTP_OK) {
                "Debian image manifest request failed with HTTP ${connection.responseCode}."
            }
            val bytes = connection.inputStream.use { input -> readBounded(input, MAX_MANIFEST_BYTES) }
            val actualDigest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
            require(actualDigest == IMAGE_MANIFEST_DIGEST.removePrefix("sha256:")) {
                "Debian image manifest SHA-256 verification failed."
            }
            val manifest = JSONObject(bytes.toString(Charsets.UTF_8))
            require(manifest.getInt("schemaVersion") == 2 &&
                manifest.getString("mediaType") == MANIFEST_MEDIA_TYPE
            ) { "Unsupported Debian OCI image manifest." }
            val config = manifest.getJSONObject("config")
            require(config.getString("digest") == IMAGE_CONFIG_DIGEST &&
                config.getString("mediaType") == CONFIG_MEDIA_TYPE &&
                config.getLong("size") == IMAGE_CONFIG_SIZE &&
                config.has("data")
            ) { "Pinned Debian image configuration metadata did not match." }
            val configBytes = android.util.Base64.decode(config.getString("data"), android.util.Base64.DEFAULT)
            require(
                MessageDigest.getInstance("SHA-256").digest(configBytes).toHexString() ==
                    IMAGE_CONFIG_DIGEST.removePrefix("sha256:")
            ) { "Debian image configuration SHA-256 verification failed." }
            val imageConfig = JSONObject(configBytes.toString(Charsets.UTF_8))
            require(imageConfig.getString("architecture") == "arm64" &&
                imageConfig.getString("os") == "linux" &&
                imageConfig.getString("variant") == "v8"
            ) { "Pinned Debian rootfs is not Linux ARM64 v8." }
            return manifest
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String, token: String?): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = NETWORK_TIMEOUT_MS
            readTimeout = NETWORK_TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("Accept", MANIFEST_MEDIA_TYPE)
            if (token != null) setRequestProperty("Authorization", listOf("Bearer", token).joinToString(" "))
        }

    private fun readBounded(input: java.io.InputStream, maximumBytes: Int): ByteArray {
        val output = ByteArrayOutputStream(minOf(maximumBytes, DEFAULT_BUFFER_SIZE))
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= maximumBytes) { "Debian registry response exceeded its size limit." }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun openBlobConnection(url: String, token: String): HttpURLConnection {
        var currentUrl = URL(url)
        var currentToken: String? = token
        repeat(MAX_BLOB_REDIRECTS + 1) { redirect ->
            val connection = openConnection(currentUrl.toString(), currentToken)
            val status = connection.responseCode
            if (status == HttpURLConnection.HTTP_OK) return connection
            if (status !in REDIRECT_STATUS_CODES || redirect == MAX_BLOB_REDIRECTS) {
                connection.disconnect()
                throw IllegalStateException("Debian image download failed with HTTP $status.")
            }
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            require(!location.isNullOrBlank()) { "Debian image redirect omitted its destination." }
            currentUrl = URL(currentUrl, location)
            require(currentUrl.protocol == "https") {
                "Debian image redirect attempted to leave HTTPS."
            }
            currentToken = token.takeIf {
                currentUrl.host.equals(REGISTRY_HOST, ignoreCase = true)
            }
        }
        error("Debian image exceeded the redirect limit.")
    }

    private fun validateDebianRootfs(directory: File) {
        val release = File(directory, "etc/os-release")
        check(release.isFile && release.readText().contains("VERSION_ID=\"12\"")) {
            "Downloaded rootfs did not identify itself as Debian 12."
        }
        check(File(directory, "var/lib/dpkg/status").isFile) {
            "Debian package database is missing from the rootfs."
        }
        check(Files.isSymbolicLink(File(directory, "bin").toPath()) ||
            File(directory, "bin").isDirectory
        ) { "Debian rootfs is missing /bin." }
    }

    private fun commitStaging(staging: File, backup: File) {
        var movedOldRootfs = false
        try {
            if (rootfs.exists()) {
                move(rootfs.toPath(), backup.toPath(), StandardCopyOption.ATOMIC_MOVE)
                movedOldRootfs = true
            }
            move(staging.toPath(), rootfs.toPath(), StandardCopyOption.ATOMIC_MOVE)
            deleteTree(backup)
        } catch (failure: Exception) {
            if (movedOldRootfs && !rootfs.exists() && backup.exists()) {
                move(backup.toPath(), rootfs.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            throw failure
        }
    }

    private fun recoverInterruptedInstall(staging: File, backup: File) {
        val currentValid = runCatching { isProvisioned(rootfs) }.getOrDefault(false)
        val stagingValid = runCatching { isProvisioned(staging) }.getOrDefault(false)
        val backupValid = runCatching { isProvisioned(backup) }.getOrDefault(false)
        when {
            currentValid -> {
                deleteTree(staging)
                deleteTree(backup)
            }
            stagingValid -> {
                deleteTree(rootfs)
                move(staging.toPath(), rootfs.toPath(), StandardCopyOption.ATOMIC_MOVE)
                deleteTree(backup)
            }
            backupValid -> {
                deleteTree(rootfs)
                move(backup.toPath(), rootfs.toPath(), StandardCopyOption.ATOMIC_MOVE)
                deleteTree(staging)
            }
            else -> {
                deleteTree(staging)
                if (!rootfs.exists() && backup.exists()) {
                    move(backup.toPath(), rootfs.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } else if (rootfs.exists()) {
                    deleteTree(backup)
                }
            }
        }
    }

    private fun move(source: java.nio.file.Path, target: java.nio.file.Path, vararg options: java.nio.file.CopyOption) {
        try {
            Files.move(source, target, *options)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(
                source,
                target,
                *options.filterNot { it == StandardCopyOption.ATOMIC_MOVE }.toTypedArray()
            )
        }
    }

    private fun sha256(file: File): String = FileInputStream(file).use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun deleteTree(file: File) {
        val path = file.toPath()
        if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            Os.chmod(file.absolutePath, 0x1c0)
            file.listFiles()?.forEach(::deleteTree)
        }
        Files.deleteIfExists(path)
    }

    private fun ByteArray.toHexString(): String =
        joinToString("") { "%02x".format(it) }

    companion object {
        private const val ROOTFS_DIRECTORY = "debian-12-arm64"
        private const val ROOTFS_MARKER = ".nomad-rootfs-source"
        internal const val IMAGE_MANIFEST_DIGEST =
            "sha256:898b9f95fe67a02cfcc6bf94ad4876c4294e434edc9052e858cb430c2af40ec5"
        internal const val IMAGE_LAYER_DIGEST =
            "sha256:e8aec582d9747d2837a39db4c7b4a443b1e28562159b1ad600f6237f25b83900"
        private const val IMAGE_CONFIG_DIGEST =
            "sha256:dddf275c0c9e54ac4fed46f29c4432ad8278205a2a4f68c7cf7f918a6ea6a85d"
        private const val ROOTFS_MARKER_CONTENT =
            "Debian 12 ARM64 official OCI image $IMAGE_MANIFEST_DIGEST\n"
        private const val IMAGE_LAYER_NAME = "debian-12-arm64-rootfs-layer.tar.gz"
        private const val IMAGE_REPOSITORY = "library/debian"
        private const val REGISTRY_URL = "https://registry-1.docker.io"
        private const val REGISTRY_HOST = "registry-1.docker.io"
        private const val TOKEN_URL =
            "https://auth.docker.io/token?service=registry.docker.io&scope=repository:library/debian:pull"
        private const val IMAGE_LAYER_SIZE = 28_154_115L
        private const val IMAGE_CONFIG_SIZE = 468L
        private const val MANIFEST_MEDIA_TYPE = "application/vnd.oci.image.manifest.v1+json"
        private const val LAYER_MEDIA_TYPE = "application/vnd.oci.image.layer.v1.tar+gzip"
        private const val CONFIG_MEDIA_TYPE = "application/vnd.oci.image.config.v1+json"
        private const val NETWORK_TIMEOUT_MS = 60_000
        private const val MAX_MANIFEST_BYTES = 1_000_000
        private const val MAX_TOKEN_RESPONSE_BYTES = 64 * 1024
        private const val STORAGE_SAFETY_MARGIN_BYTES = 256L * 1024 * 1024
        private const val PROGRESS_INTERVAL_BYTES = 8L * 1024 * 1024
        private const val MAX_BLOB_REDIRECTS = 5
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
    }
}
