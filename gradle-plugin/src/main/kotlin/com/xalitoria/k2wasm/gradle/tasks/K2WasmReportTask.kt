package com.xalitoria.k2wasm.gradle.tasks

import com.xalitoria.k2wasm.core.AbiMetadata
import com.xalitoria.k2wasm.core.SizeReport
import com.xalitoria.k2wasm.core.WasmBinaryInspector
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/** Prints a `twiggy`-style size/section/function report and writes deterministic JSON and ABI descriptor files. */
@DisableCachingByDefault(because = "Emits a human-readable size report to Gradle output.")
abstract class K2WasmReportTask : DefaultTask() {
    @get:Input
    abstract val moduleName: Property<String>

    @get:Input
    abstract val projectVersion: Property<String>

    @get:Input
    abstract val outputEntryName: Property<String>

    @get:Input
    abstract val profileName: Property<String>

    @get:Input
    abstract val runtimeTargetName: Property<String>

    @get:Input
    abstract val componentMode: Property<Boolean>

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rawWasmDirectory: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val finalWasmFile: RegularFileProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val irSizesDumpFile: RegularFileProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val symbolMapFile: RegularFileProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceMetadataFile: RegularFileProperty

    @get:OutputFile
    abstract val reportJsonFile: RegularFileProperty

    @get:OutputFile
    abstract val reportTextFile: RegularFileProperty

    @get:OutputFile
    abstract val abiDescriptorFile: RegularFileProperty

    @TaskAction
    fun generateReport() {
        val rawFile = runCatching { K2WasmOptimizeTask.findPrimaryWasmFile(rawWasmDirectory.get().asFile) }.getOrNull()
        val rawStats = rawFile?.takeIf { it.isFile }?.let { WasmBinaryInspector.inspect(it.readBytes()) }
        val symbolMap = symbolMapFile.orNull?.asFile?.let(WasmBinaryInspector::parseSymbolMap).orEmpty()
        val finalStats = WasmBinaryInspector.inspect(finalWasmFile.get().asFile.readBytes(), symbolMap = symbolMap)
        val sourceMetadata = sourceMetadataFile.orNull?.asFile?.let(AbiMetadata::parseSourceFile)
        val capabilityAudit = sourceMetadata?.let { AbiMetadata.audit(it, finalStats) }
        val hints = SizeReport.analyzeHints(finalStats, profileName.get(), capabilityAudit, componentMode = componentMode.get())
        val topIr = irSizesDumpFile.orNull?.asFile?.takeIf { it.isFile }
            ?.let { SizeReport.parseIrDeclarationSizes(it, limit = 15) }
            ?: emptyList()

        val text = SizeReport.formatText(
            moduleName = moduleName.get(),
            profileName = profileName.get(),
            runtimeTargetName = runtimeTargetName.get(),
            rawStats = rawStats,
            optimizedStats = finalStats,
            topFunctionsLimit = 12,
            topIrDeclarations = topIr,
            capabilityAudit = capabilityAudit,
            hints = hints,
        )
        val json = SizeReport.formatJson(
            moduleName = moduleName.get(),
            profileName = profileName.get(),
            runtimeTargetName = runtimeTargetName.get(),
            rawStats = rawStats,
            optimizedStats = finalStats,
            capabilityAudit = capabilityAudit,
        )
        val abiJson = AbiMetadata.formatDescriptorJson(
            moduleName = moduleName.get(),
            version = projectVersion.get(),
            entryFile = outputEntryName.get(),
            profileName = profileName.get(),
            runtimeTargetName = runtimeTargetName.get(),
            stats = finalStats,
            metadata = sourceMetadata,
        )

        reportTextFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(text)
        }
        reportJsonFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(json)
        }
        abiDescriptorFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(abiJson)
        }
        logger.lifecycle(text)
    }
}
