package com.xalitoria.k2wasm.core

import java.io.File

/**
 * Pure-Kotlin command builder and diagnostics for turning an optimized core WebAssembly module into
 * a WebAssembly Component Model binary via `wasm-tools` (`component embed`, `component new`, and
 * `validate`).
 */
object ComponentPipeline {
    val VALID_ENCODINGS: Set<String> = setOf("utf8", "utf16", "compact-utf16")

    fun embedArgs(
        witPath: String,
        coreWasmPath: String,
        outputPath: String,
        world: String? = null,
        encoding: String? = null,
        witFeatures: List<String> = emptyList(),
        extraArgs: List<String> = emptyList(),
    ): List<String> {
        val normalizedEncoding = encoding?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (normalizedEncoding != null) {
            require(normalizedEncoding in VALID_ENCODINGS) {
                "Unsupported WIT string encoding '$encoding' (expected: ${VALID_ENCODINGS.joinToString(" | ")})."
            }
        }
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

    fun newArgs(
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

    fun defaultValidateFeatures(settings: ResolvedOptimizationSettings): List<String> = buildList {
        add("component-model")
        add("gc")
        if (settings.runtimeTarget.supportsExceptionHandling && !settings.useTrapsInsteadOfExceptions) {
            add("exceptions")
        }
        if (settings.enableTailCalls) {
            add("tail-call")
        }
        if (settings.enableSimd) {
            add("simd")
        }
        if (settings.enableStackSwitching) {
            add("stack-switching")
        }
    }

    fun validateArgs(componentPath: String, features: List<String> = emptyList()): List<String> = buildList {
        add("validate")
        val cleaned = features.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isNotEmpty()) {
            add("--features=${cleaned.joinToString(",")}")
        }
        add(componentPath)
    }

    /** Resolves an explicit path or searches [pathEnv] for an executable such as `wasm-tools`. */
    fun findExecutable(
        configured: String,
        pathEnv: String? = System.getenv("PATH"),
        isWindows: Boolean = System.getProperty("os.name").lowercase().contains("windows"),
    ): File? {
        val trimmed = configured.trim()
        if (trimmed.isEmpty()) return null
        fun isRunnable(file: File): Boolean = file.isFile && (isWindows || file.canExecute())
        if ('/' in trimmed || '\\' in trimmed) {
            return File(trimmed).takeIf(::isRunnable)
        }
        val path = pathEnv ?: return null
        val suffixes = if (isWindows && !trimmed.contains('.')) listOf(".exe", ".cmd", ".bat", "") else listOf("")
        for (dir in path.split(File.pathSeparatorChar)) {
            if (dir.isBlank()) continue
            for (suffix in suffixes) {
                val candidate = File(dir, trimmed + suffix)
                if (isRunnable(candidate)) return candidate
            }
        }
        return null
    }

    /** Returns targeted diagnostic hints to append when `wasm-tools` fails on [coreStats]. */
    fun failureHints(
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
