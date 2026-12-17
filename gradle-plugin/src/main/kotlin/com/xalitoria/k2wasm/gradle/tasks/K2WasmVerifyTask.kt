package com.xalitoria.k2wasm.gradle.tasks

import com.xalitoria.k2wasm.core.AbiMetadata
import com.xalitoria.k2wasm.core.ChasmVerificationRequest
import com.xalitoria.k2wasm.core.ChasmVerifier
import com.xalitoria.k2wasm.core.ContractViolationSeverity
import com.xalitoria.k2wasm.core.ExpectedHostCall
import com.xalitoria.k2wasm.core.HostCallMemoryCapture
import com.xalitoria.k2wasm.core.MockMemoryWrite
import com.xalitoria.k2wasm.core.SmokeCallSpec
import com.xalitoria.k2wasm.core.WasmBinaryInspector
import com.xalitoria.k2wasm.core.WasmContract
import com.xalitoria.k2wasm.core.WasmEntityKind
import com.xalitoria.k2wasm.gradle.SmokeCallConfig
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.util.Locale

/** Verifies the final `.wasm` binary against the declarative [WasmContract] and Chasm 2.5.0. */
@CacheableTask
public abstract class K2WasmVerifyTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val wasmFile: RegularFileProperty

    @get:Input
    public abstract val allowedImportModules: SetProperty<String>

    @get:Input
    public abstract val allowedImports: MapProperty<String, Set<String>>

    @get:Input
    public abstract val expectedImportSignatures: MapProperty<String, String>

    @get:Input
    public abstract val forbiddenImportModules: SetProperty<String>

    @get:Input
    public abstract val forbiddenImports: SetProperty<String>

    @get:Input
    public abstract val requiredExports: MapProperty<String, String>

    @get:Input
    public abstract val requiredExportSignatures: MapProperty<String, String>

    @get:Input
    public abstract val requireMemoryExport: Property<Boolean>

    @get:Input
    public abstract val requireReactorInitialize: Property<Boolean>

    @get:Input
    public abstract val forbidStartSection: Property<Boolean>

    @get:Input
    public abstract val forbidCustomSections: Property<Boolean>

    @get:Input
    public abstract val allowedCustomSections: SetProperty<String>

    @get:Input
    public abstract val forbiddenFeatures: SetProperty<String>

    @get:Input
    @get:Optional
    public abstract val maxRawBytes: Property<Long>

    @get:Input
    @get:Optional
    public abstract val maxCompressedBytes: Property<Long>

    @get:Input
    @get:Optional
    public abstract val maxInitialMemoryPages: Property<Long>

    @get:Input
    @get:Optional
    public abstract val maxInitFuel: Property<Long>

    @get:Input
    public abstract val runChasm: Property<Boolean>

    @get:Input
    public abstract val instantiateModule: Property<Boolean>

    @get:Input
    public abstract val invokeInitialize: Property<Boolean>

    @get:Input
    public abstract val autoStubHostImports: Property<Boolean>

    @get:Input
    @get:Optional
    public abstract val autoProvisionImportedMemory: Property<Boolean>

    @get:Input
    public abstract val fuelBudgetPerCall: Property<Long>

    @get:Input
    @get:Optional
    public abstract val memoryExportName: Property<String>

    @get:Input
    @get:Optional
    public abstract val initializeExportName: Property<String>

    @get:Input
    public abstract val mockI32Returns: MapProperty<String, Int>

    @get:Input
    public abstract val mockI64Returns: MapProperty<String, Long>

    @get:Input
    @get:Optional
    public abstract val mockF32Returns: MapProperty<String, Float>

    @get:Input
    @get:Optional
    public abstract val mockF64Returns: MapProperty<String, Double>

    @get:Input
    @get:Optional
    public abstract val mockVoidImports: SetProperty<String>

    @get:Input
    public abstract val profileName: Property<String>

    @get:Input
    public abstract val strictInDebug: Property<Boolean>

    @get:Input
    public abstract val requireDocumentedCapabilities: Property<Boolean>

    @get:Input
    public abstract val enforceFuelBudgets: Property<Boolean>

    @get:Input
    @get:Optional
    public abstract val debugProfile: Property<Boolean>

    @get:Input
    @get:Optional
    public abstract val allowIncompleteFeatureScan: Property<Boolean>

    @get:Input
    @get:Optional
    public abstract val failOnUnusedMocks: Property<Boolean>

    @get:org.gradle.api.tasks.Internal
    public abstract val customRules: ListProperty<com.xalitoria.k2wasm.core.WasmContractRule>

    /** Input count tracking `0 ↔ N` changes on [customRules] so removing all rules invalidates stale outputs. */
    @get:Input
    @get:Optional
    public abstract val customRuleCount: Property<Int>

    @get:org.gradle.api.tasks.Internal
    public abstract val customHostImports: MapProperty<String, com.xalitoria.k2wasm.core.CustomHostImport>

    /** Input keys tracking additions/removals on [customHostImports] so removing all hooks invalidates stale outputs. */
    @get:Input
    @get:Optional
    public abstract val customHostImportNames: SetProperty<String>

    @get:Input
    public abstract val mockMemoryWrites: ListProperty<MockMemoryWrite>

    @get:Input
    public abstract val memoryCaptures: ListProperty<HostCallMemoryCapture>

    @get:Input
    public abstract val expectedHostCalls: ListProperty<ExpectedHostCall>

    /** Direct single metadata file input (for standalone task callers when the file is known to exist). */
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val sourceMetadataFile: RegularFileProperty

    /** Optional metadata file collection (tolerates absent files on `NO-SOURCE` compilations). */
    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val sourceMetadataFiles: ConfigurableFileCollection

    @get:Input
    public abstract val smokeCalls: ListProperty<SmokeCallConfig>

    @get:OutputFile
    public abstract val verificationSummaryFile: RegularFileProperty

    @TaskAction
    public fun verify() {
        val bytes = wasmFile.get().asFile.readBytes()
        val stats = try {
            WasmBinaryInspector.inspect(bytes)
        } catch (e: IllegalArgumentException) {
            throw GradleException("k2wasm verify failed to inspect ${wasmFile.get().asFile.name}: ${e.message}", e)
        }
        val metadataFile = sourceMetadataFile.orNull?.asFile ?: sourceMetadataFiles.files.firstOrNull { it.isFile }
        val sourceMetadata = metadataFile?.let(AbiMetadata::parseSourceFile)
        val capabilityAudit = sourceMetadata?.let { AbiMetadata.audit(it, stats) }

        val baseContract = try {
            WasmContract(
                allowedImportModules = allowedImportModules.get(),
                allowedImports = allowedImports.get(),
                expectedImportSignatures = expectedImportSignatures.get(),
                forbiddenImportModules = forbiddenImportModules.get(),
                forbiddenImports = forbiddenImports.get(),
                requiredExports = requiredExports.get().mapValues { (_, v) ->
                    WasmEntityKind.parseOrWildcard(v)
                },
                requiredExportSignatures = requiredExportSignatures.get(),
                requireMemoryExport = requireMemoryExport.get(),
                requireReactorInitialize = requireReactorInitialize.get(),
                forbidStartSection = forbidStartSection.get(),
                forbidCustomSections = forbidCustomSections.get(),
                allowedCustomSections = allowedCustomSections.get(),
                forbiddenFeatures = forbiddenFeatures.get(),
                requireDocumentedCapabilities = requireDocumentedCapabilities.get(),
                maxRawBytes = maxRawBytes.orNull,
                maxCompressedBytes = maxCompressedBytes.orNull,
                maxInitialMemoryPages = maxInitialMemoryPages.orNull,
                maxInitFuel = maxInitFuel.orNull,
                customRules = customRules.orNull.orEmpty(),
                memoryExportName = memoryExportName.orNull ?: "memory",
                initializeExportName = initializeExportName.orNull ?: "_initialize",
                allowIncompleteFeatureScan = allowIncompleteFeatureScan.orNull ?: false,
            )
        } catch (e: IllegalArgumentException) {
            throw GradleException("Invalid k2wasm contract configuration: ${e.message}", e)
        }
        val isDebug = debugProfile.orNull ?: profileName.get().equals("debug", ignoreCase = true)
        val (contract, relaxedInDebug) = if (isDebug && !strictInDebug.get()) {
            baseContract.relaxedForDebug()
        } else {
            baseContract to emptyList()
        }

        val allErrors = mutableListOf<String>()
        val detailed = contract.evaluateDetailed(stats, capabilityAudit)
        val warnings = detailed.filter { it.severity == ContractViolationSeverity.WARNING }
        allErrors.addAll(detailed.filter { it.severity == ContractViolationSeverity.ERROR }.map { it.message })

        val summary = StringBuilder()
        summary.appendLine("k2wasm verify: ${wasmFile.get().asFile.name} (${stats.rawBytes} B raw, ${stats.deflateBytes} B deflate)")
        if (relaxedInDebug.isNotEmpty()) {
            summary.appendLine("  [debug] relaxed checks: ${relaxedInDebug.joinToString()} (set contract.strictInDebug = true to enforce)")
        }
        for (warning in warnings) {
            summary.appendLine("  [warn] ${warning.message}")
        }

        if (runChasm.get() && allErrors.isNotEmpty()) {
            summary.appendLine("  Chasm 2.5.0: skipped (contract verification failed)")
        } else if (runChasm.get()) {
            val fuelBudgets = if (enforceFuelBudgets.get() && (!isDebug || strictInDebug.get())) {
                capabilityAudit?.fuelBudgetsByExport.orEmpty()
            } else {
                emptyMap()
            }
            val initName = initializeExportName.orNull ?: "_initialize"
            val request = ChasmVerificationRequest(
                instantiateModule = instantiateModule.get(),
                invokeInitialize = invokeInitialize.get(),
                autoStubHostImports = autoStubHostImports.get(),
                mockI32Returns = mockI32Returns.get(),
                mockI64Returns = mockI64Returns.get(),
                mockF32Returns = mockF32Returns.orNull.orEmpty(),
                mockF64Returns = mockF64Returns.orNull.orEmpty(),
                mockVoidImports = mockVoidImports.orNull.orEmpty(),
                mockMemoryWrites = mockMemoryWrites.get(),
                customHostImports = customHostImports.orNull.orEmpty(),
                autoProvisionImportedMemory = autoProvisionImportedMemory.orNull ?: false,
                memoryCaptures = memoryCaptures.get(),
                expectedHostCalls = expectedHostCalls.get(),
                exportFuelBudgets = fuelBudgets,
                fuelBudgetPerCall = fuelBudgetPerCall.get(),
                maxInitFuel = contract.maxInitFuel,
                memoryExportName = memoryExportName.orNull ?: "memory",
                initializeExportName = initName,
                failOnUnusedMocks = failOnUnusedMocks.orNull ?: false,
                smokeCalls = smokeCalls.get().map {
                    SmokeCallSpec(
                        exportName = it.exportName,
                        intArgs = it.intArgs,
                        expectedI32 = it.expectedI32,
                        expectTrap = it.expectTrap,
                        maxFuel = if (isDebug && !strictInDebug.get()) null else it.maxFuel,
                        wasmArgs = it.wasmArgs,
                        expectedValue = it.expectedValue,
                        expectedHostCalls = it.expectedHostCalls,
                    )
                },
            )
            val chasmResult = ChasmVerifier.verify(bytes, request)
            summary.appendLine(
                String.format(
                    Locale.US,
                    "  Chasm 2.5.0: decode=%s, validate=%s, instantiate=%s (fuel=%d, time=%.1f us)",
                    chasmResult.decoded,
                    chasmResult.validated,
                    chasmResult.instantiated,
                    chasmResult.instantiateFuelConsumed,
                    chasmResult.instantiateDurationMicros,
                ),
            )
            chasmResult.initOutcome?.let { init ->
                summary.appendLine(
                    String.format(
                        Locale.US,
                        "  %s(): ok=%s, fuel=%d, time=%.1f us%s",
                        initName,
                        init.ok,
                        init.fuelConsumed,
                        init.durationMicros,
                        init.error?.let { ", error=$it" } ?: "",
                    ),
                )
            }
            for (call in chasmResult.callOutcomes) {
                val line = if (call.trappedAsExpected) {
                    val status = if (call.ok) {
                        "trapped as expected (${call.trapReason ?: "trap"})"
                    } else {
                        "FAILED (trapped as expected: ${call.trapReason ?: "trap"})"
                    }
                    String.format(
                        Locale.US,
                        "  %s(%s): %s, fuel=%d, time=%.1f us%s",
                        call.exportName,
                        call.argsDisplay,
                        status,
                        call.fuelConsumed,
                        call.durationMicros,
                        call.error?.let { ", error=$it" } ?: "",
                    )
                } else {
                    String.format(
                        Locale.US,
                        "  %s(%s): %s, ret=%s, fuel=%d, time=%.1f us%s",
                        call.exportName,
                        call.argsDisplay,
                        if (call.ok) "ok" else "FAILED",
                        call.returnDisplay ?: call.returnI32?.toString() ?: "void",
                        call.fuelConsumed,
                        call.durationMicros,
                        call.error?.let { ", error=$it" } ?: "",
                    )
                }
                summary.appendLine(line)
            }
            for (line in chasmResult.stdoutLines) {
                summary.appendLine("  [stdout] $line")
            }
            for (line in chasmResult.stderrLines) {
                summary.appendLine("  [stderr] $line")
            }
            for (warning in chasmResult.warnings) {
                summary.appendLine("  [warn] $warning")
            }
            allErrors.addAll(chasmResult.errors)
        }

        if (allErrors.isNotEmpty()) {
            summary.appendLine("FAILED (${allErrors.size} violation(s)):")
            for (err in allErrors) {
                summary.appendLine("  - $err")
            }
            val text = summary.toString()
            verificationSummaryFile.get().asFile.apply {
                parentFile.mkdirs()
                writeText(text)
            }
            throw GradleException(text)
        }

        summary.appendLine("OK")
        val text = summary.toString()
        verificationSummaryFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(text)
        }
        logger.lifecycle(text.trimEnd())
    }
}
