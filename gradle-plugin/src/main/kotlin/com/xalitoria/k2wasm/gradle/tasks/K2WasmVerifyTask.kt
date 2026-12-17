package com.xalitoria.k2wasm.gradle.tasks

import com.xalitoria.k2wasm.core.AbiMetadata
import com.xalitoria.k2wasm.core.ChasmVerifier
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
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.util.Locale

/** Verifies the final `.wasm` binary against the declarative [WasmContract] and Chasm 2.5.0. */
@CacheableTask
abstract class K2WasmVerifyTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val wasmFile: RegularFileProperty

    @get:Input
    abstract val allowedImportModules: SetProperty<String>

    @get:Input
    abstract val allowedImports: MapProperty<String, Set<String>>

    @get:Input
    abstract val expectedImportSignatures: MapProperty<String, String>

    @get:Input
    abstract val forbiddenImportModules: SetProperty<String>

    @get:Input
    abstract val forbiddenImports: SetProperty<String>

    @get:Input
    abstract val requiredExports: MapProperty<String, String>

    @get:Input
    abstract val requiredExportSignatures: MapProperty<String, String>

    @get:Input
    abstract val requireMemoryExport: Property<Boolean>

    @get:Input
    abstract val requireReactorInitialize: Property<Boolean>

    @get:Input
    abstract val forbidStartSection: Property<Boolean>

    @get:Input
    abstract val forbidCustomSections: Property<Boolean>

    @get:Input
    abstract val allowedCustomSections: SetProperty<String>

    @get:Input
    abstract val forbiddenFeatures: SetProperty<String>

    @get:Input
    @get:Optional
    abstract val maxRawBytes: Property<Long>

    @get:Input
    @get:Optional
    abstract val maxCompressedBytes: Property<Long>

    @get:Input
    @get:Optional
    abstract val maxInitialMemoryPages: Property<Long>

    @get:Input
    @get:Optional
    abstract val maxInitFuel: Property<Long>

    @get:Input
    abstract val runChasm: Property<Boolean>

    @get:Input
    abstract val instantiateModule: Property<Boolean>

    @get:Input
    abstract val invokeInitialize: Property<Boolean>

    @get:Input
    abstract val autoStubHostImports: Property<Boolean>

    @get:Input
    abstract val fuelBudgetPerCall: Property<Long>

    @get:Input
    abstract val mockI32Returns: MapProperty<String, Int>

    @get:Input
    abstract val mockI64Returns: MapProperty<String, Long>

    @get:Input
    abstract val profileName: Property<String>

    @get:Input
    abstract val strictInDebug: Property<Boolean>

    @get:Input
    abstract val requireDocumentedCapabilities: Property<Boolean>

    @get:Input
    abstract val enforceFuelBudgets: Property<Boolean>

    @get:Input
    abstract val mockMemoryWrites: ListProperty<MockMemoryWrite>

    @get:Input
    abstract val memoryCaptures: ListProperty<HostCallMemoryCapture>

    @get:Input
    abstract val expectedHostCalls: ListProperty<ExpectedHostCall>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceMetadataFile: RegularFileProperty

    @get:Input
    abstract val smokeCalls: ListProperty<SmokeCallConfig>

    @get:OutputFile
    abstract val verificationSummaryFile: RegularFileProperty

    @TaskAction
    fun verify() {
        val bytes = wasmFile.get().asFile.readBytes()
        val stats = WasmBinaryInspector.inspect(bytes)
        val sourceMetadata = sourceMetadataFile.orNull?.asFile?.let(AbiMetadata::parseSourceFile)
        val capabilityAudit = sourceMetadata?.let { AbiMetadata.audit(it, stats) }

        val baseContract = WasmContract(
            allowedImportModules = allowedImportModules.get(),
            allowedImports = allowedImports.get(),
            expectedImportSignatures = expectedImportSignatures.get(),
            forbiddenImportModules = forbiddenImportModules.get(),
            forbiddenImports = forbiddenImports.get(),
            requiredExports = requiredExports.get().mapValues { (_, v) ->
                if (v == "*") null else WasmEntityKind.valueOf(v)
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
        )
        val isDebug = profileName.get().equals("debug", ignoreCase = true)
        val (contract, relaxedInDebug) = if (isDebug && !strictInDebug.get()) {
            baseContract.relaxedForDebug()
        } else {
            baseContract to emptyList()
        }

        val allErrors = mutableListOf<String>()
        allErrors.addAll(contract.evaluate(stats, capabilityAudit))

        val summary = StringBuilder()
        summary.appendLine("k2wasm verify: ${wasmFile.get().asFile.name} (${stats.rawBytes} B raw, ${stats.deflateBytes} B deflate)")
        if (relaxedInDebug.isNotEmpty()) {
            summary.appendLine("  [debug] relaxed checks: ${relaxedInDebug.joinToString()} (set contract.strictInDebug = true to enforce)")
        }

        if (runChasm.get() && allErrors.isNotEmpty()) {
            summary.appendLine("  Chasm 2.5.0: skipped (contract verification failed)")
        } else if (runChasm.get()) {
            val fuelBudgets = if (enforceFuelBudgets.get() && (!isDebug || strictInDebug.get())) {
                capabilityAudit?.fuelBudgetsByExport.orEmpty()
            } else {
                emptyMap()
            }
            val chasmResult = ChasmVerifier.verify(
                wasmBytes = bytes,
                instantiateModule = instantiateModule.get(),
                invokeInitialize = invokeInitialize.get(),
                autoStubHostImports = autoStubHostImports.get(),
                mockI32Returns = mockI32Returns.get(),
                mockI64Returns = mockI64Returns.get(),
                mockMemoryWrites = mockMemoryWrites.get(),
                memoryCaptures = memoryCaptures.get(),
                expectedHostCalls = expectedHostCalls.get(),
                exportFuelBudgets = fuelBudgets,
                fuelBudgetPerCall = fuelBudgetPerCall.get(),
                maxInitFuel = contract.maxInitFuel,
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
                        "  _initialize(): ok=%s, fuel=%d, time=%.1f us%s",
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
