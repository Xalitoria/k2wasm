package com.xalitoria.k2wasm.core

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.TreeMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Writes reproducible, sorted ZIP archives with fixed timestamps (DOS epoch `1980-01-01`) so two
 * identical builds always produce the exact same SHA-256 fingerprint (usable for `.mkmp` bundles
 * or any other distribution archive).
 */
public object DeterministicZipPacker {
    private val FIXED_TIMESTAMP_LOCAL: LocalDateTime = LocalDateTime.of(1980, 1, 1, 0, 0, 0)

    /**
     * Canonicalizes an archive entry path using `/` separators, trimming leading/trailing slashes,
     * and rejecting empty paths, `.`, `..`, empty `//` segments, ASCII control characters, and
     * Windows drive prefixes (such as `C:/...`).
     */
    public fun normalizeEntryPath(rawPath: String): String {
        require(rawPath.none { it.code < 0x20 || it.code == 0x7F }) {
            "Unsafe archive entry path (contains control character): '$rawPath'"
        }
        val replaced = rawPath.replace('\\', '/')
        val trimmed = replaced.trim('/')
        require(trimmed.isNotEmpty()) { "Unsafe archive entry path (empty): '$rawPath'" }
        val segments = trimmed.split('/')
        require(!segments[0].contains(':')) {
            "Unsafe archive entry path (contains drive prefix): '$rawPath'"
        }
        for (segment in segments) {
            require(segment.isNotEmpty() && segment != "." && segment != "..") {
                "Unsafe archive entry path (invalid segment '$segment'): '$rawPath'"
            }
        }
        return segments.joinToString("/")
    }

    /** Canonicalizes a directory prefix using the same rules as [normalizeEntryPath]. */
    public fun normalizePrefix(rawPrefix: String): String = normalizeEntryPath(rawPrefix)

    /** Matches [normalizedEntryPath] against [normalizedPrefix] on path-segment boundaries. */
    public fun matchesForbiddenPrefix(normalizedEntryPath: String, normalizedPrefix: String): Boolean =
        normalizedEntryPath == normalizedPrefix || normalizedEntryPath.startsWith("$normalizedPrefix/")

    /**
     * Packs [entries] into [outputFile] atomically (writing to a sibling temp file and streaming
     * SHA-256 in a single pass), returning the lowercase hex SHA-256 digest.
     *
     * Entry keys are normalized, checked for post-normalization collisions, and sorted before
     * writing so the resulting archive is deterministic regardless of input map iteration order or
     * path separator style.
     */
    public fun pack(outputFile: File, entries: Map<String, ByteArray>, compressionLevel: Int = 9): String {
        require(compressionLevel in 0..9) {
            "ZIP compressionLevel must be in 0..9 (got $compressionLevel)."
        }
        val normalizedEntries = TreeMap<String, ByteArray>()
        for ((rawPath, data) in entries) {
            val normalized = normalizeEntryPath(rawPath)
            val existing = normalizedEntries.putIfAbsent(normalized, data)
            require(existing == null) {
                "Duplicate normalized archive entry '$normalized' (from '$rawPath')."
            }
        }

        val parentDir = outputFile.absoluteFile.parentFile
        parentDir?.mkdirs()
        val tempPath = Files.createTempFile(parentDir?.toPath() ?: File(".").toPath(), ".k2wasm-zip-", ".tmp")
        val digest = MessageDigest.getInstance("SHA-256")
        var moved = false
        try {
            DigestOutputStream(Files.newOutputStream(tempPath).buffered(), digest).use { hashedOut ->
                ZipOutputStream(hashedOut).use { zip ->
                    zip.setLevel(compressionLevel)
                    for ((normalized, data) in normalizedEntries) {
                        val entry = ZipEntry(normalized).apply {
                            timeLocal = FIXED_TIMESTAMP_LOCAL
                        }
                        zip.putNextEntry(entry)
                        zip.write(data)
                        zip.closeEntry()
                    }
                }
            }
            try {
                Files.setPosixFilePermissions(tempPath, PosixFilePermissions.fromString("rw-r--r--"))
            } catch (_: UnsupportedOperationException) {
                // Non-POSIX filesystem (e.g. Windows).
            }
            val targetPath = outputFile.toPath()
            try {
                Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
            moved = true
        } finally {
            if (!moved) {
                Files.deleteIfExists(tempPath)
            }
        }
        return WasmSectionScanner.bytesToHexLower(digest.digest())
    }
}
