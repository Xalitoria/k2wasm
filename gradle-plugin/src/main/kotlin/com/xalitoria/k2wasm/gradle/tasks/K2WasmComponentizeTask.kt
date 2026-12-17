package com.xalitoria.k2wasm.gradle.tasks

import com.xalitoria.k2wasm.core.ComponentPipeline
import com.xalitoria.k2wasm.core.WasmBinaryInspector
import com.xalitoria.k2wasm.gradle.ComponentAdapterEntry
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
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
 * Wraps the optimized core WebAssembly module in a WebAssembly Component Model binary via
 * `wasm-tools` (`component embed`, `component new`, and optional `validate`).
 */
@CacheableTask
abstract class K2WasmComponentizeTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val coreWasmFile: RegularFileProperty

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val witDirectory: DirectoryProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val witFile: RegularFileProperty

    @get:Input
    @get:Optional
    abstract val world: Property<String>

    @get:Input
    @get:Optional
    abstract val encoding: Property<String>

    @get:Input
    abstract val witFeatures: ListProperty<String>

    @get:Input
    abstract val extraEmbedArgs: ListProperty<String>

    @get:Input
    abstract val extraNewArgs: ListProperty<String>

    @get:Internal
    abstract val adapters: ListProperty<ComponentAdapterEntry>

    /** Relocatable adapter module/path keys matching [adapters] (never absolute host paths). */
    @get:Input
    abstract val adapterKeys: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val adapterFiles: ConfigurableFileCollection

    @get:Input
    abstract val validate: Property<Boolean>

    @get:Input
    abstract val validateFeatures: ListProperty<String>

    @get:Internal
    abstract val wasmToolsExecutable: Property<String>

    @get:Input
    abstract val emitSha256: Property<Boolean>

    @get:OutputFile
    abstract val outputComponentFile: RegularFileProperty

    @get:OutputFile
    abstract val outputSha256File: RegularFileProperty

    @TaskAction
    fun componentize() {
        val coreFile = coreWasmFile.get().asFile
        val coreStats = WasmBinaryInspector.inspect(coreFile.readBytes())

        val witDir = witDirectory.orNull?.asFile
        val singleWit = witFile.orNull?.asFile
        if (witDir != null && singleWit != null) {
            throw GradleException("k2wasm componentize cannot set both witDirectory and witFile; choose one.")
        }
        val witPath = witDir ?: singleWit
        if (witPath != null && !witPath.exists()) {
            throw GradleException("k2wasm component WIT path does not exist: ${witPath.absolutePath}")
        }

        val resolvedAdapters = adapters.get().map { entry ->
            val file = File(entry.adapterPath)
            if (!file.isFile) {
                throw GradleException("k2wasm component adapter does not exist: ${file.absolutePath}")
            }
            entry.moduleName to file.absolutePath
        }

        val configuredExe = wasmToolsExecutable.get()
        val executable = ComponentPipeline.findExecutable(configuredExe)
            ?: throw GradleException(
                "Could not find 'wasm-tools' executable ('$configuredExe'). " +
                    "Install it (e.g. `cargo install wasm-tools`) or configure " +
                    "k2wasm.component.wasmToolsExecutable / -Pk2wasm.wasmTools=/path/to/wasm-tools.",
            )

        val tempDir = Files.createTempDirectory("k2wasm-componentize").toFile()
        try {
            val inputForNew = if (witPath != null) {
                val embedded = File(tempDir, "embedded.wasm")
                val embedArgs = try {
                    ComponentPipeline.embedArgs(
                        witPath = witPath.absolutePath,
                        coreWasmPath = coreFile.absolutePath,
                        outputPath = embedded.absolutePath,
                        world = world.orNull,
                        encoding = encoding.orNull,
                        witFeatures = witFeatures.get(),
                        extraArgs = extraEmbedArgs.get(),
                    )
                } catch (e: IllegalArgumentException) {
                    throw GradleException(e.message ?: "Invalid k2wasm component embed configuration.", e)
                }
                runWasmTools(executable, embedArgs, "component embed")
                if (!embedded.isFile) {
                    throw GradleException("wasm-tools component embed succeeded but did not write ${embedded.absolutePath}")
                }
                embedded
            } else {
                coreFile
            }

            val stagedComponent = File(tempDir, "component.wasm")
            val newArgs = ComponentPipeline.newArgs(
                inputWasmPath = inputForNew.absolutePath,
                outputPath = stagedComponent.absolutePath,
                adapters = resolvedAdapters,
                extraArgs = extraNewArgs.get(),
            )
            runWasmTools(
                executable = executable,
                args = newArgs,
                step = "component new",
                hints = ComponentPipeline.failureHints(
                    coreStats = coreStats,
                    hasWitInput = witPath != null,
                    adapterModuleNames = resolvedAdapters.map { it.first },
                ),
            )
            if (!stagedComponent.isFile) {
                throw GradleException("wasm-tools component new succeeded but did not write ${stagedComponent.absolutePath}")
            }

            val componentBytes = stagedComponent.readBytes()
            val componentStats = try {
                WasmBinaryInspector.inspectComponent(componentBytes)
            } catch (e: IllegalArgumentException) {
                throw GradleException("Output of wasm-tools component new is not a valid WebAssembly Component: ${e.message}", e)
            }

            if (validate.get()) {
                val validateArgs = ComponentPipeline.validateArgs(stagedComponent.absolutePath, validateFeatures.get())
                runWasmTools(executable, validateArgs, "validate")
            }

            val target = outputComponentFile.get().asFile
            target.parentFile.mkdirs()
            target.writeBytes(componentBytes)

            val shaFile = outputSha256File.get().asFile
            if (emitSha256.get()) {
                shaFile.parentFile.mkdirs()
                shaFile.writeText("${componentStats.sha256Hex}  ${target.name}\n")
            } else if (shaFile.exists()) {
                shaFile.writeText("")
            }

            logger.lifecycle(
                "k2wasm componentize: ${target.name} " +
                    "(${componentStats.rawBytes} B raw, ${componentStats.deflateBytes} B deflate, " +
                    "${componentStats.coreModuleCount} core module(s), sha256=${componentStats.sha256Hex})",
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun runWasmTools(
        executable: File,
        args: List<String>,
        step: String,
        hints: List<String> = emptyList(),
    ) {
        val command = listOf(executable.absolutePath) + args
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText().trim()
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            val message = buildString {
                appendLine("k2wasm 'wasm-tools $step' failed (exit $exitCode):")
                if (output.isNotEmpty()) appendLine(output)
                if (hints.isNotEmpty()) {
                    appendLine("Hints:")
                    for (hint in hints) appendLine("  - $hint")
                }
            }
            throw GradleException(message.trimEnd())
        }
    }
}
