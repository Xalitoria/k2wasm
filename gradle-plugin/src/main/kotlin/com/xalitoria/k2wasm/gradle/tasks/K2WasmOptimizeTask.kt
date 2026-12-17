package com.xalitoria.k2wasm.gradle.tasks

import com.xalitoria.k2wasm.core.WasmBinaryInspector
import com.xalitoria.k2wasm.core.WasmStripper
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Produces the clean, deterministic `.wasm` output (and optional `.sha256`) from the optimized (or
 * raw) Kotlin/Wasm build directory, stripping unwanted custom sections and discarding wrapper noise.
 */
@CacheableTask
abstract class K2WasmOptimizeTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputDirectory: DirectoryProperty

    @get:Input
    abstract val stripCustomSections: Property<Boolean>

    @get:Input
    abstract val preserveCustomSections: SetProperty<String>

    @get:Input
    abstract val dropExports: SetProperty<String>

    @get:Input
    abstract val convertStartToInitialize: Property<Boolean>

    @get:Input
    abstract val emitSha256: Property<Boolean>

    @get:OutputFile
    abstract val outputWasmFile: RegularFileProperty

    @get:OutputFile
    abstract val outputSha256File: RegularFileProperty

    @TaskAction
    fun finalizeBinary() {
        val sourceWasm = findPrimaryWasmFile(inputDirectory.get().asFile)
        var finalBytes = sourceWasm.readBytes()
        val toDrop = dropExports.get()
        if (toDrop.isNotEmpty()) {
            finalBytes = WasmStripper.dropExports(finalBytes, toDrop)
        }
        if (stripCustomSections.get()) {
            finalBytes = WasmStripper.pruneDeadInitStringTable(finalBytes)
        }
        if (convertStartToInitialize.get()) {
            finalBytes = WasmStripper.convertStartToInitialize(finalBytes)
        }
        if (stripCustomSections.get()) {
            finalBytes = WasmStripper.stripCustomSections(finalBytes, preserveNames = preserveCustomSections.get())
        }

        val target = outputWasmFile.get().asFile
        target.parentFile.mkdirs()
        target.writeBytes(finalBytes)

        val shaFile = outputSha256File.get().asFile
        val digest = WasmBinaryInspector.sha256Hex(finalBytes)
        if (emitSha256.get()) {
            shaFile.parentFile.mkdirs()
            shaFile.writeText("$digest  ${target.name}\n")
        } else if (shaFile.exists()) {
            shaFile.writeText("")
        }
    }

    companion object {
        internal fun findPrimaryWasmFile(directory: File): File {
            val candidates = directory.walkTopDown()
                .filter { it.isFile && it.extension == "wasm" }
                .sortedBy { it.relativeTo(directory).path }
                .toList()
            require(candidates.isNotEmpty()) { "No .wasm file found in ${directory.absolutePath}" }
            return candidates.first()
        }
    }
}
