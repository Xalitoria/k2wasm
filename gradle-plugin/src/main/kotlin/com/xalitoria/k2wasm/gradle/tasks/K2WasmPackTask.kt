package com.xalitoria.k2wasm.gradle.tasks

import com.xalitoria.k2wasm.core.DeterministicZipPacker
import com.xalitoria.k2wasm.gradle.BundleSourceEntry
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.nio.file.Files

/**
 * Packs the final `.wasm` binary and any configured files/directories into a reproducible ZIP
 * archive (sorted entries, fixed DOS timestamp `1980-01-01`, optional SHA-256 sidecar).
 */
@CacheableTask
public abstract class K2WasmPackTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val wasmFile: RegularFileProperty

    @get:Input
    public abstract val entryName: Property<String>

    @get:Input
    public abstract val compressionLevel: Property<Int>

    @get:Input
    public abstract val emitSha256: Property<Boolean>

    @get:Input
    public abstract val includeAbiDescriptor: Property<Boolean>

    @get:Input
    public abstract val abiDescriptorEntryName: Property<String>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val abiDescriptorFile: RegularFileProperty

    @get:Input
    public abstract val forbiddenArchivePrefixes: SetProperty<String>

    @get:Internal
    public abstract val sources: ListProperty<BundleSourceEntry>

    /** Relocatable archive-prefix and relative-path keys matching [sources] (never absolute host paths). */
    @get:Input
    public abstract val sourceArchiveKeys: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val sourceFiles: ConfigurableFileCollection

    @get:OutputFile
    public abstract val outputArchiveFile: RegularFileProperty

    @get:Optional
    @get:OutputFile
    public abstract val outputSha256File: RegularFileProperty

    @TaskAction
    public fun pack() {
        val entries = LinkedHashMap<String, ByteArray>()
        fun putUnique(path: String, data: ByteArray, origin: String) {
            val normalized = try {
                DeterministicZipPacker.normalizeEntryPath(path)
            } catch (e: IllegalArgumentException) {
                throw GradleException("k2wasm bundle has invalid archive path '$path' (from $origin): ${e.message}", e)
            }
            if (normalized in entries) {
                throw GradleException("k2wasm bundle contains duplicate archive entry '$normalized' (from $origin).")
            }
            entries[normalized] = data
        }

        putUnique(entryName.get(), wasmFile.get().asFile.readBytes(), wasmFile.get().asFile.name)

        if (includeAbiDescriptor.get()) {
            val abiFile = abiDescriptorFile.orNull?.asFile
                ?: throw GradleException("k2wasm bundle includeAbiDescriptor is enabled, but no ABI descriptor file was provided.")
            putUnique(abiDescriptorEntryName.get(), abiFile.readBytes(), abiFile.name)
        }

        for (source in sources.get()) {
            val file = File(source.sourcePath)
            if (!file.exists()) {
                throw GradleException("k2wasm bundle source does not exist: ${file.absolutePath}")
            }
            val normalizedPrefix = source.archivePrefix.takeIf { it.isNotEmpty() }?.let { raw ->
                try {
                    DeterministicZipPacker.normalizePrefix(raw)
                } catch (e: IllegalArgumentException) {
                    throw GradleException("k2wasm bundle has invalid 'into' prefix '$raw': ${e.message}", e)
                }
            }.orEmpty()
            if (file.isFile) {
                val path = if (normalizedPrefix.isEmpty()) file.name else "$normalizedPrefix/${file.name}"
                putUnique(path, file.readBytes(), file.absolutePath)
            } else if (file.isDirectory) {
                val prefix = normalizedPrefix.ifEmpty { file.name }
                file.walkTopDown()
                    .filter { it.isFile }
                    .sortedBy { it.relativeTo(file).invariantSeparatorsPath }
                    .forEach { child ->
                        val rel = child.relativeTo(file).invariantSeparatorsPath
                        val path = if (prefix.isEmpty()) rel else "$prefix/$rel"
                        putUnique(path, child.readBytes(), child.absolutePath)
                    }
            }
        }

        val forbidden = forbiddenArchivePrefixes.get().map { raw ->
            try {
                raw to DeterministicZipPacker.normalizePrefix(raw)
            } catch (e: IllegalArgumentException) {
                throw GradleException("k2wasm bundle has invalid forbidden prefix '$raw': ${e.message}", e)
            }
        }
        for (archivePath in entries.keys) {
            val matched = forbidden.firstOrNull { (_, norm) ->
                DeterministicZipPacker.matchesForbiddenPrefix(archivePath, norm)
            }
            if (matched != null) {
                throw GradleException("k2wasm bundle entry '$archivePath' matches forbidden prefix '${matched.first}'.")
            }
        }

        val archive = outputArchiveFile.get().asFile
        val sha256 = try {
            DeterministicZipPacker.pack(archive, entries, compressionLevel.get())
        } catch (e: IllegalArgumentException) {
            throw GradleException("k2wasm pack failed: ${e.message}", e)
        }

        val defaultSidecar = File("${archive.absolutePath}.sha256")
        if (emitSha256.get()) {
            val shaFile = outputSha256File.orNull?.asFile ?: defaultSidecar
            shaFile.parentFile.mkdirs()
            shaFile.writeText("$sha256  ${archive.name}\n")
        } else {
            Files.deleteIfExists(defaultSidecar.toPath())
            outputSha256File.orNull?.asFile?.let { Files.deleteIfExists(it.toPath()) }
        }
        logger.lifecycle("k2wasm pack: ${archive.name} (${archive.length()} B, ${entries.size} entries, sha256=$sha256)")
    }
}
