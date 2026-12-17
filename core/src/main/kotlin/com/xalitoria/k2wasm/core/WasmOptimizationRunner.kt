package com.xalitoria.k2wasm.core

import java.io.File
import java.nio.file.Files

/** Configuration for [WasmOptimizationRunner.finalizeModule]. */
public data class WasmFinalizationConfig(
    val dropExports: Set<String> = emptySet(),
    val pruneDeadInitStringTable: Boolean = false,
    val convertStartToInitialize: Boolean = false,
    val ensureReactorInitialize: Boolean = false,
    val initializeExportName: String = "_initialize",
    val stripCustomSections: Boolean = false,
    val preserveCustomSections: Set<String> = emptySet(),
    val wasmOptExecutable: String? = null,
    val postPruneArgs: List<String> = emptyList(),
    val extraPasses: List<WasmBinaryPass> = emptyList(),
    val commandTimeoutSeconds: Long = ProcessCommandExecutor.DEFAULT_TIMEOUT_SECONDS,
)

/** Output of [WasmOptimizationRunner.finalizeModule]. */
public data class WasmFinalizationResult(
    val bytes: ByteArray,
    val sha256Hex: String,
    val prunedDeadInitStringTable: Boolean,
    val ranPostPruneCleanup: Boolean,
    val startConversionResult: String? = null,
    val ensureInitializeResult: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is WasmFinalizationResult &&
            bytes.contentEquals(other.bytes) &&
            sha256Hex == other.sha256Hex &&
            prunedDeadInitStringTable == other.prunedDeadInitStringTable &&
            ranPostPruneCleanup == other.ranPostPruneCleanup &&
            startConversionResult == other.startConversionResult &&
            ensureInitializeResult == other.ensureInitializeResult)

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + sha256Hex.hashCode()
        result = 31 * result + prunedDeadInitStringTable.hashCode()
        result = 31 * result + ranPostPruneCleanup.hashCode()
        result = 31 * result + (startConversionResult?.hashCode() ?: 0)
        result = 31 * result + (ensureInitializeResult?.hashCode() ?: 0)
        return result
    }
}

/**
 * Standalone, Gradle-free runner for the post-link core WebAssembly finalization pipeline
 * (export stripping, dead string-table pruning, post-prune `wasm-opt` cleanup, reactor `_initialize`
 * conversion/injection, custom-section stripping, and user-supplied [WasmBinaryPass] transforms).
 */
public object WasmOptimizationRunner {
    /**
     * Executes `wasm-opt` on [wasmBytes] with [args] via [commandExecutor] and returns the
     * optimized module bytes.
     */
    public fun runBinaryen(
        wasmBytes: ByteArray,
        wasmOptExecutable: String,
        args: List<String>,
        timeoutSeconds: Long = ProcessCommandExecutor.DEFAULT_TIMEOUT_SECONDS,
        commandExecutor: CommandExecutor = ProcessCommandExecutor,
    ): ByteArray {
        val executable = ComponentPipeline.findExecutable(wasmOptExecutable)
            ?: throw IllegalStateException(
                "Could not find 'wasm-opt' executable ('$wasmOptExecutable'). " +
                    "Configure wasmOptExecutable / -Pk2wasm.wasmOpt=/path/to/wasm-opt or disable runBinaryen.",
            )
        val tempDir = Files.createTempDirectory("k2wasm-wasmopt").toFile()
        val inFile = File(tempDir, "in.wasm")
        val outFile = File(tempDir, "out.wasm")
        return try {
            inFile.writeBytes(wasmBytes)
            val command = buildList {
                add(executable.absolutePath)
                addAll(args)
                add(inFile.absolutePath)
                add("-o")
                add(outFile.absolutePath)
            }
            val result = commandExecutor.execute(command, timeoutSeconds)
            if (result.exitCode != 0 || !outFile.isFile) {
                throw IllegalStateException("wasm-opt failed (exit ${result.exitCode}):\n${result.output.trim()}")
            }
            outFile.readBytes()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /** Runs the full deterministic core-module finalization sequence described by [config]. */
    public fun finalizeModule(
        wasmBytes: ByteArray,
        config: WasmFinalizationConfig,
        commandExecutor: CommandExecutor = ProcessCommandExecutor,
    ): WasmFinalizationResult {
        WasmSectionScanner.requireFormat(wasmBytes, WasmBinaryFormat.CORE_MODULE)
        var current = wasmBytes.copyOf()

        if (config.dropExports.isNotEmpty()) {
            current = WasmStripper.dropExports(current, config.dropExports)
        }

        var pruned = false
        var ranPostPrune = false
        if (config.pruneDeadInitStringTable) {
            val pruneResult = WasmStripper.pruneDeadInitStringTableWithResult(current)
            if (pruneResult.changed) {
                pruned = true
                current = pruneResult.bytes
                if (config.postPruneArgs.isNotEmpty()) {
                    val exe = config.wasmOptExecutable?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalStateException(
                            "k2wasm post-prune wasm-opt cleanup was requested (postPruneArgs is non-empty), " +
                                "but no wasm-opt executable was provided. Pass wasmOptExecutable or leave postPruneArgs empty.",
                        )
                    current = runBinaryen(current, exe, config.postPruneArgs, config.commandTimeoutSeconds, commandExecutor)
                    ranPostPrune = true
                }
            }
        }

        var startNote: String? = null
        if (config.convertStartToInitialize) {
            val res = WasmStripper.convertStartToInitializeWithResult(current, config.initializeExportName)
            current = res.bytes
            if (res is WasmRewriteResult.Unchanged) startNote = res.reason
        }

        // Decoupled from convertStartToInitialize so standalone ensureReactorInitialize = true works directly.
        var initNote: String? = null
        if (config.ensureReactorInitialize) {
            val res = WasmStripper.ensureExportedEmptyFunctionWithResult(current, config.initializeExportName)
            current = res.bytes
            if (res is WasmRewriteResult.Unchanged) initNote = res.reason
        }

        if (config.stripCustomSections) {
            current = WasmStripper.stripCustomSections(current, preserveNames = config.preserveCustomSections)
        }

        for ((index, pass) in config.extraPasses.withIndex()) {
            current = pass.transform(current)
            try {
                WasmSectionScanner.validateCoreModuleFraming(current)
            } catch (e: MalformedWasmException) {
                throw MalformedWasmException(
                    e.offset,
                    "Custom WasmBinaryPass #$index (${pass::class.simpleName ?: "anonymous"}) produced malformed WebAssembly: ${e.message}",
                    e,
                )
            }
        }

        return WasmFinalizationResult(
            bytes = current,
            sha256Hex = WasmBinaryInspector.sha256Hex(current),
            prunedDeadInitStringTable = pruned,
            ranPostPruneCleanup = ranPostPrune,
            startConversionResult = startNote,
            ensureInitializeResult = initNote,
        )
    }

    /** Convenience helper selecting the finalization pipeline directly from [ResolvedOptimizationSettings]. */
    public fun finalizeModule(
        wasmBytes: ByteArray,
        settings: ResolvedOptimizationSettings,
        wasmOptExecutable: String? = null,
        runPostPruneBinaryen: Boolean = wasmOptExecutable != null && !settings.isDebug,
        extraPasses: List<WasmBinaryPass> = emptyList(),
        commandExecutor: CommandExecutor = ProcessCommandExecutor,
    ): WasmFinalizationResult = finalizeModule(
        wasmBytes = wasmBytes,
        config = WasmFinalizationConfig(
            dropExports = settings.effectiveDropExports(),
            pruneDeadInitStringTable = !settings.isDebug,
            convertStartToInitialize = settings.convertStartToInitialize,
            ensureReactorInitialize = settings.ensureReactorInitialize,
            stripCustomSections = settings.stripCustomSections,
            preserveCustomSections = settings.preserveCustomSections,
            wasmOptExecutable = wasmOptExecutable,
            postPruneArgs = if (runPostPruneBinaryen) BinaryenPipeline.postPruneCleanupArgs(settings) else emptyList(),
            extraPasses = extraPasses,
        ),
        commandExecutor = commandExecutor,
    )
}
