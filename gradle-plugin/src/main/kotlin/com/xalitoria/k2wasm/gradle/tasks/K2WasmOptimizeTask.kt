package com.xalitoria.k2wasm.gradle.tasks

import com.xalitoria.k2wasm.core.WasmBinaryPass
import com.xalitoria.k2wasm.core.WasmFinalizationConfig
import com.xalitoria.k2wasm.core.WasmOptimizationRunner
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.nio.file.Files

/**
 * Produces the clean, deterministic `.wasm` output (and optional `.sha256`) from the optimized (or
 * raw) Kotlin/Wasm build directory, delegating core-module finalization to [WasmOptimizationRunner].
 */
@CacheableTask
public abstract class K2WasmOptimizeTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val inputDirectory: DirectoryProperty

    @get:Input
    @get:Optional
    public abstract val expectedWasmFileName: Property<String>

    @get:Input
    public abstract val stripCustomSections: Property<Boolean>

    @get:Input
    public abstract val preserveCustomSections: SetProperty<String>

    @get:Input
    public abstract val dropExports: SetProperty<String>

    @get:Input
    public abstract val pruneDeadInitStringTable: Property<Boolean>

    @get:Input
    public abstract val convertStartToInitialize: Property<Boolean>

    @get:Input
    public abstract val ensureReactorInitialize: Property<Boolean>

    @get:Input
    @get:Optional
    public abstract val initializeExportName: Property<String>

    @get:Internal
    public abstract val extraPasses: ListProperty<WasmBinaryPass>

    /** Input count tracking `0 ↔ N` changes on [extraPasses] so removing all passes invalidates stale outputs. */
    @get:Input
    @get:Optional
    public abstract val extraPassCount: Property<Int>

    @get:Internal
    public abstract val wasmOptExecutable: Property<String>

    /** Relocatable `wasm-opt` version/digest fingerprint tracked as a cache input. */
    @get:Input
    @get:Optional
    public abstract val wasmOptVersion: Property<String>

    @get:Input
    @get:Optional
    public abstract val postPruneArgs: ListProperty<String>

    @get:Input
    public abstract val emitSha256: Property<Boolean>

    @get:OutputFile
    public abstract val outputWasmFile: RegularFileProperty

    @get:Optional
    @get:OutputFile
    public abstract val outputSha256File: RegularFileProperty

    @TaskAction
    public fun finalizeBinary() {
        val sourceWasm = findPrimaryWasmFile(inputDirectory.get().asFile, expectedWasmFileName.orNull)
        val result = try {
            WasmOptimizationRunner.finalizeModule(
                wasmBytes = sourceWasm.readBytes(),
                config = WasmFinalizationConfig(
                    dropExports = dropExports.get(),
                    pruneDeadInitStringTable = pruneDeadInitStringTable.get(),
                    convertStartToInitialize = convertStartToInitialize.get(),
                    ensureReactorInitialize = ensureReactorInitialize.get(),
                    initializeExportName = initializeExportName.orNull ?: "_initialize",
                    stripCustomSections = stripCustomSections.get(),
                    preserveCustomSections = preserveCustomSections.get(),
                    wasmOptExecutable = wasmOptExecutable.orNull,
                    postPruneArgs = postPruneArgs.orNull.orEmpty(),
                    extraPasses = extraPasses.orNull.orEmpty(),
                ),
            )
        } catch (e: RuntimeException) {
            throw GradleException("k2wasm optimize failed on ${sourceWasm.name}: ${e.message}", e)
        }

        val target = outputWasmFile.get().asFile
        target.parentFile.mkdirs()
        target.writeBytes(result.bytes)

        val defaultSidecar = File("${target.absolutePath}.sha256")
        if (emitSha256.get()) {
            val shaFile = outputSha256File.orNull?.asFile ?: defaultSidecar
            shaFile.parentFile.mkdirs()
            shaFile.writeText("${result.sha256Hex}  ${target.name}\n")
        } else {
            Files.deleteIfExists(defaultSidecar.toPath())
            outputSha256File.orNull?.asFile?.let { Files.deleteIfExists(it.toPath()) }
        }
    }

    internal companion object {
        internal fun findPrimaryWasmFile(directory: File, expectedFileName: String? = null): File {
            val candidates = directory.walkTopDown()
                .filter { it.isFile && it.extension == "wasm" }
                .sortedBy { it.relativeTo(directory).invariantSeparatorsPath }
                .toList()
            if (candidates.isEmpty()) {
                throw GradleException("No .wasm file found in ${directory.absolutePath}")
            }
            if (!expectedFileName.isNullOrBlank()) {
                val exactMatches = candidates.filter { it.name == expectedFileName }
                if (exactMatches.size == 1) return exactMatches.single()
                if (exactMatches.size > 1) {
                    val rels = exactMatches.joinToString { it.relativeTo(directory).invariantSeparatorsPath }
                    throw GradleException(
                        "Multiple '$expectedFileName' files found in ${directory.absolutePath}: $rels",
                    )
                }
                val rels = candidates.joinToString { it.relativeTo(directory).invariantSeparatorsPath }
                throw GradleException(
                    "Expected '$expectedFileName' in ${directory.absolutePath}, but found: $rels. " +
                        "Run 'clean' to remove stale build outputs or check k2wasm.moduleName.",
                )
            }
            if (candidates.size == 1) return candidates.single()
            val rels = candidates.joinToString { it.relativeTo(directory).invariantSeparatorsPath }
            val hint = expectedFileName?.let { " (expected '$it')" }.orEmpty()
            throw GradleException(
                "Ambiguous .wasm files in ${directory.absolutePath}$hint: $rels. " +
                    "Run 'clean' to remove stale build outputs or check k2wasm.moduleName.",
            )
        }
    }
}
