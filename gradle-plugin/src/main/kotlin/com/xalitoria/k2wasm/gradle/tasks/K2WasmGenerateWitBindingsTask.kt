package com.xalitoria.k2wasm.gradle.tasks

import com.xalitoria.k2wasm.core.WitBindingsConfig
import com.xalitoria.k2wasm.core.WitKotlinGenerator
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Generates Kotlin/Wasm (`wasmWasi`) Canonical ABI bindings from a WIT file or directory via
 * [WitKotlinGenerator].
 */
@CacheableTask
public abstract class K2WasmGenerateWitBindingsTask : DefaultTask() {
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
    public abstract val encoding: Property<String>

    @get:Input
    public abstract val packageName: Property<String>

    @get:Input
    public abstract val exportImpls: MapProperty<String, String>

    @get:OutputDirectory
    public abstract val outputDirectory: DirectoryProperty

    @TaskAction
    public fun generate() {
        val witDir = witDirectory.orNull?.asFile
        val singleWit = witFile.orNull?.asFile
        if (witDir != null && singleWit != null) {
            throw GradleException("k2wasm generateWitBindings cannot set both witDirectory and witFile; choose one.")
        }
        val witPath = witDir ?: singleWit
            ?: throw GradleException(
                "k2wasm generateWitBindings requires component.wit(...) (either witFile or witDirectory).",
            )
        val outDir = outputDirectory.get().asFile
        val result = try {
            WitKotlinGenerator.generateToDirectory(
                witPath = witPath,
                config = WitBindingsConfig(
                    packageName = packageName.get(),
                    world = world.orNull,
                    encoding = encoding.get(),
                    exportImpls = exportImpls.get(),
                ),
                outputDirectory = outDir,
            )
        } catch (e: RuntimeException) {
            throw GradleException(e.message ?: "k2wasm generateWitBindings failed.", e)
        }

        logger.lifecycle(
            "k2wasm generateWitBindings: world '${result.worldName}' -> " +
                "${result.files.size} file(s) in ${result.packageName} " +
                "(${result.expectedImports.size} import(s), ${result.expectedExports.size} export(s))",
        )
    }
}
