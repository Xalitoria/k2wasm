package com.xalitoria.k2wasm.gradle.tasks

import com.xalitoria.k2wasm.core.AbiMetadata
import com.xalitoria.k2wasm.core.BloatHintRule
import com.xalitoria.k2wasm.core.SizeReport
import com.xalitoria.k2wasm.core.WasmBinaryInspector
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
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
import org.gradle.work.DisableCachingByDefault

/** Prints a `twiggy`-style size/section/function report and writes deterministic JSON and ABI descriptor files. */
@DisableCachingByDefault(because = "Emits a human-readable size report to Gradle output.")
public abstract class K2WasmReportTask : DefaultTask() {
    @get:Input
    public abstract val moduleName: Property<String>

    @get:Input
    public abstract val projectVersion: Property<String>

    @get:Input
    public abstract val outputEntryName: Property<String>

    @get:Input
    public abstract val profileName: Property<String>

    @get:Input
    public abstract val runtimeTargetName: Property<String>

    @get:Input
    public abstract val componentMode: Property<Boolean>

    @get:Input
    @get:Optional
    public abstract val packedAsComponent: Property<Boolean>

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val rawWasmDirectory: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val finalWasmFile: RegularFileProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val componentWasmFile: RegularFileProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val irSizesDumpFile: RegularFileProperty

    /** Optional IR-sizes dump collection (tolerates absent optional outputs from the link task). */
    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val irSizesDumpFiles: ConfigurableFileCollection

    @get:Input
    @get:Optional
    public abstract val debugProfile: Property<Boolean>

    @get:Input
    @get:Optional
    public abstract val trapsInsteadOfExceptions: Property<Boolean>

    @get:Internal
    public abstract val extraBloatHintRules: ListProperty<BloatHintRule>

    /** Input count tracking `0 ↔ N` changes on [extraBloatHintRules] so removing all rules invalidates stale outputs. */
    @get:Input
    @get:Optional
    public abstract val extraBloatHintRuleCount: Property<Int>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val symbolMapFile: RegularFileProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val sourceMetadataFile: RegularFileProperty

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val sourceMetadataFiles: ConfigurableFileCollection

    @get:OutputFile
    public abstract val reportJsonFile: RegularFileProperty

    @get:OutputFile
    public abstract val reportTextFile: RegularFileProperty

    @get:OutputFile
    public abstract val abiDescriptorFile: RegularFileProperty

    @TaskAction
    public fun generateReport() {
        val rawDir = rawWasmDirectory.get().asFile
        val expectedRawName = "${moduleName.get()}.wasm"
        val rawStats = if (rawDir.isDirectory) {
            try {
                val rawFile = K2WasmOptimizeTask.findPrimaryWasmFile(rawDir, expectedRawName)
                WasmBinaryInspector.inspect(rawFile.readBytes())
            } catch (e: RuntimeException) {
                logger.warn("[k2wasm] Could not inspect raw pre-optimization .wasm for before/after report: ${e.message}")
                null
            }
        } else {
            null
        }
        val symbolMap = symbolMapFile.orNull?.asFile?.let(WasmBinaryInspector::parseSymbolMap).orEmpty()
        val finalStats = WasmBinaryInspector.inspect(finalWasmFile.get().asFile.readBytes(), symbolMap = symbolMap)
        val componentStats = componentWasmFile.orNull?.asFile?.takeIf { it.isFile }?.let { file ->
            WasmBinaryInspector.inspectComponent(file.readBytes())
        }
        val metadataFile = sourceMetadataFile.orNull?.asFile ?: sourceMetadataFiles.files.firstOrNull { it.isFile }
        val sourceMetadata = metadataFile?.let(AbiMetadata::parseSourceFile)
        val capabilityAudit = sourceMetadata?.let { AbiMetadata.audit(it, finalStats) }
        val isDebug = debugProfile.orNull ?: profileName.get().equals("debug", ignoreCase = true)
        val useTraps = trapsInsteadOfExceptions.orNull ?: (profileName.get().lowercase() in setOf("tiny", "ultra-tiny"))
        val hints = SizeReport.analyzeHints(
            finalStats,
            profileName.get(),
            capabilityAudit,
            componentMode = componentMode.get(),
            extraRules = extraBloatHintRules.orNull.orEmpty(),
            isDebug = isDebug,
            useTrapsInsteadOfExceptions = useTraps,
        )
        val resolvedIrSizes = irSizesDumpFile.orNull?.asFile?.takeIf { it.isFile }
            ?: irSizesDumpFiles.files.firstOrNull { it.isFile }
        val topIr = resolvedIrSizes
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
            componentStats = componentStats,
        )
        val json = SizeReport.formatJson(
            moduleName = moduleName.get(),
            profileName = profileName.get(),
            runtimeTargetName = runtimeTargetName.get(),
            rawStats = rawStats,
            optimizedStats = finalStats,
            capabilityAudit = capabilityAudit,
            componentStats = componentStats,
        )
        val abiJson = AbiMetadata.formatDescriptorJson(
            moduleName = moduleName.get(),
            version = projectVersion.get(),
            entryFile = outputEntryName.get(),
            profileName = profileName.get(),
            runtimeTargetName = runtimeTargetName.get(),
            stats = finalStats,
            metadata = sourceMetadata,
            componentStats = componentStats,
            packedAsComponent = packedAsComponent.orNull == true,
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
