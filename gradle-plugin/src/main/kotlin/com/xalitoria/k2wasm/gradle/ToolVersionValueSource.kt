package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.ComponentPipeline
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest

/**
 * Configuration-cache-safe [ValueSource] returning a relocatable fingerprint for an external tool
 * (`wasm-opt` or `wasm-tools`): prefers `version:<first line of --version>` and falls back to
 * `sha256:<hex>` when the executable exists without `--version` output (or `null` when absent).
 */
internal abstract class ToolVersionValueSource : ValueSource<String, ToolVersionValueSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val executable: Property<String>
    }

    override fun obtain(): String? {
        val configured = parameters.executable.orNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        ComponentPipeline.probeToolVersion(configured)?.let { return "version:$it" }
        val resolved = ComponentPipeline.findExecutable(configured) ?: return null
        return sha256File(resolved)?.let { "sha256:$it" }
    }

    private fun sha256File(file: File): String? {
        if (!file.isFile || file.length() > MAX_HASH_BYTES) return null
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestInputStream(file.inputStream().buffered(), digest).use { stream ->
                val buf = ByteArray(16_384)
                while (stream.read(buf) >= 0) {
                    // stream drained to update digest
                }
            }
            val bytes = digest.digest()
            val hex = "0123456789abcdef"
            val chars = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                chars[i * 2] = hex[v ushr 4]
                chars[i * 2 + 1] = hex[v and 0x0F]
            }
            String(chars)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val MAX_HASH_BYTES: Long = 256L * 1024L * 1024L
    }
}
