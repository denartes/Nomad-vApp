package org.nomad.vapp

import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

internal class SafeTarExtractor(
    private val maximumExpandedBytes: Long = MAX_EXPANDED_BYTES,
    private val changeMode: (Path, Int) -> Unit = { path, mode ->
        Os.chmod(path.toString(), mode)
    }
) {
    fun extract(input: InputStream, destination: File, onProgress: (Long) -> Unit = {}) {
        require(destination.mkdirs() || destination.isDirectory) {
            "Unable to create extraction directory ${destination.absolutePath}"
        }
        val root = destination.toPath().toAbsolutePath().normalize()
        val directories = mutableListOf<Pair<Path, Int>>()
        val hardLinks = mutableListOf<Pair<TarArchiveEntry, Path>>()
        val seen = mutableSetOf<Path>()
        var expandedBytes = 0L

        TarArchiveInputStream(input).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                if (entry.name == "." || entry.name == "./") {
                    require(entry.isDirectory) { "Invalid root archive entry: ${entry.name}" }
                    directories += root to entry.mode
                    continue
                }
                val relative = safeArchivePath(entry.name)
                val target = resolveParentLinks(root, root.resolve(relative))
                if (!seen.add(target) && !entry.isDirectory) {
                    throw IllegalArgumentException("Duplicate archive entry: ${entry.name}")
                }
                when {
                    entry.isDirectory -> {
                        Files.createDirectories(target)
                        changeMode(target, DIRECTORY_EXTRACTION_MODE)
                        directories += target to entry.mode
                    }
                    entry.isSymbolicLink -> {
                        val link = safeLinkTarget(target.parent, entry.linkName, root)
                        Files.createDirectories(target.parent)
                        Files.createSymbolicLink(target, link)
                    }
                    entry.isLink -> {
                        hardLinks += entry to target
                    }
                    entry.isFIFO || entry.isCharacterDevice || entry.isBlockDevice ->
                        throw IllegalArgumentException(
                            "Unsupported special archive entry: ${entry.name}"
                        )
                    entry.isFile -> {
                        Files.createDirectories(target.parent)
                        val expectedSize = entry.size
                        require(expectedSize >= 0 && expectedSize <= maximumExpandedBytes) {
                            "Invalid file size for ${entry.name}: $expectedSize"
                        }
                        Files.newOutputStream(target).use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var remaining = expectedSize
                            while (remaining > 0) {
                                val count = tar.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                require(count > 0) { "Truncated archive entry: ${entry.name}" }
                                expandedBytes += count
                                require(expandedBytes <= maximumExpandedBytes) {
                                    "Rootfs archive expands beyond the configured safety limit"
                                }
                                output.write(buffer, 0, count)
                                remaining -= count
                                onProgress(expandedBytes)
                            }
                        }
                        changeMode(target, entry.mode and FILE_MODE_MASK)
                    }
                    else -> throw IllegalArgumentException(
                        "Unsupported special archive entry: ${entry.name}"
                    )
                }
            }
        }

        resolveHardLinks(root, hardLinks, expandedBytes)
        directories.sortedByDescending { it.first.nameCount }.forEach { (path, mode) ->
            changeMode(path, mode and DIRECTORY_MODE_MASK)
        }
    }

    private fun resolveHardLinks(
        root: Path,
        entries: List<Pair<TarArchiveEntry, Path>>,
        expandedBytes: Long
    ) {
        var totalExpandedBytes = expandedBytes
        val pending = entries.toMutableList()
        while (pending.isNotEmpty()) {
            var resolvedAny = false
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val (entry, destination) = iterator.next()
                val sourceRelative = safeArchivePath(entry.linkName)
                val source = resolveParentLinks(root, root.resolve(sourceRelative))
                if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) continue
                require(Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
                    "Hard link target is not a regular file: ${entry.linkName}"
                }
                val size = Files.size(source)
                require(size >= 0 && size <= maximumExpandedBytes - totalExpandedBytes) {
                    "Rootfs archive expands beyond the configured safety limit"
                }
                Files.createDirectories(destination.parent)
                Files.copy(source, destination, StandardCopyOption.COPY_ATTRIBUTES)
                changeMode(destination, entry.mode and FILE_MODE_MASK)
                totalExpandedBytes += size
                iterator.remove()
                resolvedAny = true
            }
            require(resolvedAny) {
                "Unresolvable or cyclic archive hard link: ${pending.first().first.linkName}"
            }
        }
    }

    private fun safeArchivePath(name: String): Path {
        require(name.isNotBlank() && '\u0000' !in name && '\\' !in name && !name.startsWith('/')) {
            "Unsafe absolute or invalid archive path: $name"
        }
        val components = name.split('/')
        require(components.none { it == ".." }) {
            "Archive path contains directory traversal: $name"
        }
        val path = Paths.get(name).normalize()
        require(!path.isAbsolute && path.toString().isNotEmpty() && !path.startsWith("..")) {
            "Unsafe archive path: $name"
        }
        return path
    }

    private fun safeLinkTarget(parent: Path, value: String, root: Path): Path {
        require(value.isNotBlank() && '\u0000' !in value && '\\' !in value) {
            "Invalid symbolic link target"
        }
        val raw = Paths.get(value)
        val resolved = if (raw.isAbsolute) {
            root.resolve(value.trimStart('/')).normalize()
        } else {
            parent.resolve(raw).normalize()
        }
        require(resolved.startsWith(root)) {
            "Symbolic link escapes the root filesystem: $value"
        }
        return raw
    }

    private fun resolveParentLinks(root: Path, path: Path): Path {
        require(path.startsWith(root)) { "Archive path escapes the root filesystem" }
        var current = root
        val relativeParent = root.relativize(path.parent ?: root)
        for (component in relativeParent) {
            var next = current.resolve(component).normalize()
            require(next.startsWith(root)) { "Archive path escapes the root filesystem" }
            var linkCount = 0
            while (Files.isSymbolicLink(next)) {
                require(++linkCount <= MAX_SYMLINK_DEPTH) { "Symbolic link cycle in archive path" }
                val link = Files.readSymbolicLink(next)
                next = if (link.isAbsolute) {
                    root.resolve(link.toString().trimStart('/')).normalize()
                } else {
                    next.parent.resolve(link).normalize()
                }
                require(next.startsWith(root)) {
                    "Archive entry traverses an escaping symbolic link"
                }
            }
            if (Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                require(Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)) {
                    "Archive entry traverses a non-directory path component"
                }
            }
            current = next
        }
        val result = current.resolve(path.fileName).normalize()
        require(result.startsWith(root)) { "Archive path escapes the root filesystem" }
        return result
    }

    companion object {
        internal const val MAX_EXPANDED_BYTES = 1_500_000_000L
        private const val FILE_MODE_MASK = 0x1ff
        private const val DIRECTORY_MODE_MASK = 0xfff
        private const val DIRECTORY_EXTRACTION_MODE = 0x1c0
        private const val MAX_SYMLINK_DEPTH = 40
    }
}
