package com.xalitoria.k2wasm.gradle.tasks

import com.xalitoria.k2wasm.core.ComponentPipeline
import com.xalitoria.k2wasm.core.ComponentizeRequest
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
 * [ComponentPipeline.execute] (`wasm-tools`).
 */
@CacheableTask
public abstract class K2WasmComponentizeTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val coreWasmFile: RegularFileProperty

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val witDirectory: DirectoryProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val witFile: RegularFileProperty

    @get:Input
    @get:Optional
    public abstract val world: Property<String>

    @get:Input
    @get:Optional
    public abstract val encoding: Property<String>

    @get:Input
    public abstract val witFeatures: ListProperty<String>

    @get:Input
    public abstract val extraEmbedArgs: ListProperty<String>

    @get:Input
    public abstract val extraNewArgs: ListProperty<String>

    @get:Internal
    public abstract val adapters: ListProperty<ComponentAdapterEntry>

    /** Relocatable adapter module/path keys matching [adapters] (never absolute host paths). */
    @get:Input
    public abstract val adapterKeys: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val adapterFiles: ConfigurableFileCollection

    @get:Input
    public abstract val validate: Property<Boolean>

    @get:Input
    public abstract val validateFeatures: ListProperty<String>

    @get:Internal
    public abstract val wasmToolsExecutable: Property<String>

    /** Relocatable `wasm-tools` version/digest fingerprint tracked as a cache input. */
    @get:Input
    @get:Optional
    public abstract val wasmToolsVersion: Property<String>

    @get:Input
    public abstract val emitSha256: Property<Boolean>

    @get:OutputFile
    public abstract val outputComponentFile: RegularFileProperty

    @get:Optional
    @get:OutputFile
    public abstract val outputSha256File: RegularFileProperty

    @TaskAction
    public fun componentize() {
        val witDir = witDirectory.orNull?.asFile
        val singleWit = witFile.orNull?.asFile
        if (witDir != null && singleWit != null) {
            throw GradleException("k2wasm componentize cannot set both witDirectory and witFile; choose one.")
        }
        val request = ComponentizeRequest(
            coreWasmFile = coreWasmFile.get().asFile,
            witPath = witDir ?: singleWit,
            world = world.orNull,
            encoding = encoding.orNull,
            witFeatures = witFeatures.get(),
            extraEmbedArgs = extraEmbedArgs.get(),
            extraNewArgs = extraNewArgs.get(),
            adapters = adapters.get().map { it.moduleName to File(it.adapterPath) },
            validate = validate.get(),
            validateFeatures = validateFeatures.get(),
            wasmToolsExecutable = wasmToolsExecutable.get(),
        )
        val result = try {
            ComponentPipeline.execute(request)
        } catch (e: RuntimeException) {
            throw GradleException(e.message ?: "k2wasm componentize failed.", e)
        }

        val target = outputComponentFile.get().asFile
        target.parentFile.mkdirs()
        target.writeBytes(result.componentBytes)

        val defaultSidecar = File("${target.absolutePath}.sha256")
        if (emitSha256.get()) {
            val shaFile = outputSha256File.orNull?.asFile ?: defaultSidecar
            shaFile.parentFile.mkdirs()
            shaFile.writeText("${result.componentStats.sha256Hex}  ${target.name}\n")
        } else {
            Files.deleteIfExists(defaultSidecar.toPath())
            outputSha256File.orNull?.asFile?.let { Files.deleteIfExists(it.toPath()) }
        }

        val stats = result.componentStats
        logger.lifecycle(
            "k2wasm componentize: ${target.name} " +
                "(${stats.rawBytes} B raw, ${stats.deflateBytes} B deflate, " +
                "${stats.coreModuleCount} core module(s), sha256=${stats.sha256Hex})",
        )
    }
}
