package com.xalitoria.k2wasm.core

import java.io.File
import java.nio.file.Files

/** Request describing a standalone WebAssembly Component Model wrapping run via `wasm-tools`. */
public data class ComponentizeRequest(
    val coreWasmFile: File,
    val witPath: File? = null,
    val world: String? = null,
    val encoding: String? = null,
    val witFeatures: List<String> = emptyList(),
    val extraEmbedArgs: List<String> = emptyList(),
    val extraNewArgs: List<String> = emptyList(),
    val adapters: List<Pair<String?, File>> = emptyList(),
    val validate: Boolean = true,
    val validateFeatures: List<String> = emptyList(),
    val wasmToolsExecutable: String = "wasm-tools",
    val timeoutSeconds: Long = ProcessCommandExecutor.DEFAULT_TIMEOUT_SECONDS,
)

/** Result of [ComponentPipeline.execute]. */
public data class ComponentizeResult(
    val componentBytes: ByteArray,
    val componentStats: WasmComponentStats,
    val coreStats: WasmModuleStats,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is ComponentizeResult &&
            componentBytes.contentEquals(other.componentBytes) &&
            componentStats == other.componentStats &&
            coreStats == other.coreStats)

    override fun hashCode(): Int {
        var result = componentBytes.contentHashCode()
        result = 31 * result + componentStats.hashCode()
        result = 31 * result + coreStats.hashCode()
        return result
    }
}

/**
 * Pure-Kotlin command builder, standalone runner, and diagnostics for turning an optimized core
 * WebAssembly module into a WebAssembly Component Model binary via `wasm-tools` (`component embed`,
 * `component new`, and `validate`).
 */
public object ComponentPipeline {
    public val VALID_ENCODINGS: Set<String> = setOf("utf8", "utf16", "compact-utf16")

    /** Validates and normalizes a Canonical ABI WIT string encoding name. */
    public fun normalizeEncoding(encoding: String): String {
        val normalized = encoding.trim().lowercase()
        require(normalized in VALID_ENCODINGS) {
            "Unsupported WIT string encoding '$encoding' (expected: ${VALID_ENCODINGS.joinToString(" | ")})."
        }
        return normalized
    }

    public fun embedArgs(
        witPath: String,
        coreWasmPath: String,
        outputPath: String,
        world: String? = null,
        encoding: String? = null,
        witFeatures: List<String> = emptyList(),
        extraArgs: List<String> = emptyList(),
    ): List<String> {
        val normalizedEncoding = encoding?.trim()?.takeIf { it.isNotEmpty() }?.let(::normalizeEncoding)
        return buildList {
            add("component")
            add("embed")
            world?.trim()?.takeIf { it.isNotEmpty() }?.let {
                add("--world")
                add(it)
            }
            if (normalizedEncoding != null) {
                add("--encoding")
                add(normalizedEncoding)
            }
            val features = witFeatures.map { it.trim() }.filter { it.isNotEmpty() }
            if (features.isNotEmpty()) {
                add("--features=${features.joinToString(",")}")
            }
            addAll(extraArgs)
            add(witPath)
            add(coreWasmPath)
            add("-o")
            add(outputPath)
        }
    }

    public fun newArgs(
        inputWasmPath: String,
        outputPath: String,
        adapters: List<Pair<String?, String>> = emptyList(),
        extraArgs: List<String> = emptyList(),
    ): List<String> = buildList {
        add("component")
        add("new")
        for ((moduleName, adapterPath) in adapters) {
            val trimmedName = moduleName?.trim()?.takeIf { it.isNotEmpty() }
            add("--adapt")
            add(if (trimmedName != null) "$trimmedName=$adapterPath" else adapterPath)
        }
        addAll(extraArgs)
        add(inputWasmPath)
        add("-o")
        add(outputPath)
    }

    public fun defaultValidateFeatures(settings: ResolvedOptimizationSettings): List<String> = buildList {
        add("component-model")
        if (settings.targetSpec.supportsGc) add("gc")
        if (settings.targetSpec.supportsExceptionHandling && !settings.useTrapsInsteadOfExceptions) {
            add("exceptions")
        }
        if (settings.enableTailCalls) add("tail-call")
        if (settings.enableSimd) add("simd")
        if (settings.enableStackSwitching) add("stack-switching")
        if (settings.enableMemory64) add("memory64")
        if (settings.enableThreads) add("threads")
    }

    public fun validateArgs(componentPath: String, features: List<String> = emptyList()): List<String> = buildList {
        add("validate")
        val cleaned = features.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isNotEmpty()) {
            add("--features=${cleaned.joinToString(",")}")
        }
        add(componentPath)
    }

    /** Executes the full `component embed` (optional) -> `component new` -> `inspectComponent` -> `validate` pipeline. */
    public fun execute(
        request: ComponentizeRequest,
        commandExecutor: CommandExecutor = ProcessCommandExecutor,
    ): ComponentizeResult {
        require(request.coreWasmFile.isFile) {
            "Core Wasm file does not exist: ${request.coreWasmFile.absolutePath}"
        }
        val witPath = request.witPath
        if (witPath != null && !witPath.exists()) {
            throw IllegalArgumentException("k2wasm component WIT path does not exist: ${witPath.absolutePath}")
        }
        val resolvedAdapters = request.adapters.map { (moduleName, file) ->
            if (!file.isFile) {
                throw IllegalArgumentException("k2wasm component adapter does not exist: ${file.absolutePath}")
            }
            moduleName to file.absolutePath
        }
        val executable = findExecutable(request.wasmToolsExecutable)
            ?: throw IllegalStateException(
                "Could not find 'wasm-tools' executable ('${request.wasmToolsExecutable}'). " +
                    "Install it (e.g. `cargo install wasm-tools`) or configure " +
                    "k2wasm.component.wasmToolsExecutable / -Pk2wasm.wasmTools=/path/to/wasm-tools.",
            )

        val coreStats = WasmBinaryInspector.inspect(request.coreWasmFile.readBytes())
        val tempDir = Files.createTempDirectory("k2wasm-componentize").toFile()
        try {
            val inputForNew = if (witPath != null) {
                val embedded = File(tempDir, "embedded.wasm")
                val args = embedArgs(
                    witPath = witPath.absolutePath,
                    coreWasmPath = request.coreWasmFile.absolutePath,
                    outputPath = embedded.absolutePath,
                    world = request.world,
                    encoding = request.encoding,
                    witFeatures = request.witFeatures,
                    extraArgs = request.extraEmbedArgs,
                )
                runStep(executable, args, "component embed", emptyList(), request.timeoutSeconds, commandExecutor)
                if (!embedded.isFile) {
                    throw IllegalStateException("wasm-tools component embed succeeded but did not write ${embedded.absolutePath}")
                }
                embedded
            } else {
                request.coreWasmFile
            }

            val stagedComponent = File(tempDir, "component.wasm")
            val args = newArgs(
                inputWasmPath = inputForNew.absolutePath,
                outputPath = stagedComponent.absolutePath,
                adapters = resolvedAdapters,
                extraArgs = request.extraNewArgs,
            )
            runStep(
                executable = executable,
                args = args,
                step = "component new",
                hints = failureHints(
                    coreStats = coreStats,
                    hasWitInput = witPath != null,
                    adapterModuleNames = resolvedAdapters.map { it.first },
                ),
                timeoutSeconds = request.timeoutSeconds,
                commandExecutor = commandExecutor,
            )
            if (!stagedComponent.isFile) {
                throw IllegalStateException("wasm-tools component new succeeded but did not write ${stagedComponent.absolutePath}")
            }

            val componentBytes = stagedComponent.readBytes()
            val componentStats = try {
                WasmBinaryInspector.inspectComponent(componentBytes)
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("Output of wasm-tools component new is not a valid WebAssembly Component: ${e.message}", e)
            }

            if (request.validate) {
                val validateArgs = validateArgs(stagedComponent.absolutePath, request.validateFeatures)
                runStep(executable, validateArgs, "validate", emptyList(), request.timeoutSeconds, commandExecutor)
            }

            return ComponentizeResult(
                componentBytes = componentBytes,
                componentStats = componentStats,
                coreStats = coreStats,
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun runStep(
        executable: File,
        args: List<String>,
        step: String,
        hints: List<String>,
        timeoutSeconds: Long,
        commandExecutor: CommandExecutor,
    ) {
        val result = commandExecutor.execute(listOf(executable.absolutePath) + args, timeoutSeconds)
        if (result.exitCode != 0) {
            val output = result.output.trim()
            val message = buildString {
                appendLine("k2wasm 'wasm-tools $step' failed (exit ${result.exitCode}):")
                if (output.isNotEmpty()) appendLine(output)
                if (hints.isNotEmpty()) {
                    appendLine("Hints:")
                    for (hint in hints) appendLine("  - $hint")
                }
            }
            throw IllegalStateException(message.trimEnd())
        }
    }

    /** Probes `<executable> --version` for relocatable cache-key fingerprinting, returning `null` if unavailable. */
    public fun probeToolVersion(
        configured: String,
        commandExecutor: CommandExecutor = ProcessCommandExecutor,
    ): String? {
        val executable = findExecutable(configured) ?: return null
        return try {
            val result = commandExecutor.execute(
                command = listOf(executable.absolutePath, "--version"),
                timeoutSeconds = ProcessCommandExecutor.VERSION_PROBE_TIMEOUT_SECONDS,
            )
            if (result.exitCode == 0) {
                result.output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Resolves an explicit path or searches [pathEnv] for an executable such as `wasm-tools` or `wasm-opt`. */
    public fun findExecutable(
        configured: String,
        pathEnv: String? = System.getenv("PATH"),
        isWindows: Boolean = System.getProperty("os.name").lowercase().contains("windows"),
    ): File? {
        val trimmed = configured.trim()
        if (trimmed.isEmpty()) return null
        fun isRunnable(file: File): Boolean = file.isFile && (isWindows || file.canExecute())
        val baseName = trimmed.substringAfterLast('/').substringAfterLast('\\')
        val suffixes = if (isWindows && !baseName.contains('.')) listOf(".exe", ".cmd", ".bat", "") else listOf("")
        if ('/' in trimmed || '\\' in trimmed) {
            for (suffix in suffixes) {
                val candidate = File(trimmed + suffix)
                if (isRunnable(candidate)) return candidate
            }
            return null
        }
        val path = pathEnv ?: return null
        val separator = if (isWindows) ';' else ':'
        for (dir in path.split(separator)) {
            if (dir.isBlank()) continue
            for (suffix in suffixes) {
                val candidate = File(dir, trimmed + suffix)
                if (isRunnable(candidate)) return candidate
            }
        }
        return null
    }

    /** Returns targeted diagnostic hints to append when `wasm-tools` fails on [coreStats]. */
    public fun failureHints(
        coreStats: WasmModuleStats,
        hasWitInput: Boolean,
        adapterModuleNames: List<String?>,
    ): List<String> = buildList {
        val importsWasiP1 = coreStats.imports.any { it.moduleName == "wasi_snapshot_preview1" }
        val hasWasiAdapter = adapterModuleNames.any { it.isNullOrBlank() || it == "wasi_snapshot_preview1" }
        if (importsWasiP1 && !hasWasiAdapter) {
            add(
                "Core module imports 'wasi_snapshot_preview1'; pass a WASI Preview 1 reactor adapter via " +
                    "component.adapt(\"wasi_snapshot_preview1\", \"path/to/wasi_snapshot_preview1.reactor.wasm\").",
            )
        }
        if (coreStats.hasStartSection) {
            add("Core module contains a 'start' section; enable strictReactor() or convertStartToInitialize = true (or wasmComponent()).")
        }
        if (coreStats.exports.none { it.name == "cabi_realloc" }) {
            add("Core module does not export 'cabi_realloc'; set dropComponentModelExports = false (or wasmComponent()) if the WIT world uses Canonical ABI allocations (strings/lists).")
        }
        val hasEmbeddedComponentType = coreStats.customSections.any { it.name.removePrefix("custom:").startsWith("component-type") }
        if (!hasWitInput && !hasEmbeddedComponentType) {
            add("No WIT input was configured and no 'component-type*' custom section is embedded; set component.wit(\"wit\") or preserve 'component-type:*'.")
        }
    }
}
