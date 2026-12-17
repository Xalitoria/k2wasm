package com.xalitoria.k2wasm.compiler

import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey

/** Enforcement level for static `@WasmNoAlloc` and forbidden-API diagnostics. */
enum class DiagnosticMode {
    OFF,
    WARN,
    ERROR,
    ;

    companion object {
        fun parse(raw: String): DiagnosticMode = when (raw.trim().lowercase()) {
            "off", "none", "false", "disabled" -> OFF
            "warn", "warning" -> WARN
            "error", "strict", "true" -> ERROR
            else -> throw IllegalArgumentException("Invalid k2wasm diagnostic mode '$raw' (expected: off | warn | error)")
        }
    }
}

/** Parsed options consumed by [K2WasmIrTransformer]. */
data class K2WasmCompilerConfig(
    val enabled: Boolean = true,
    val stripPreconditionMessages: Boolean = false,
    val stripAssertions: Boolean = false,
    val noAllocMode: DiagnosticMode = DiagnosticMode.WARN,
    val forbiddenApiMode: DiagnosticMode = DiagnosticMode.ERROR,
    val forbiddenApiPrefixes: List<String> = emptyList(),
    val metadataOutputPath: String? = null,
)

object K2WasmConfigurationKeys {
    const val PLUGIN_ID: String = "com.xalitoria.k2wasm"

    const val OPT_ENABLED: String = "enabled"
    const val OPT_STRIP_PRECONDITION_MESSAGES: String = "stripPreconditionMessages"
    const val OPT_STRIP_ASSERTIONS: String = "stripAssertions"
    const val OPT_NO_ALLOC_MODE: String = "noAllocMode"
    const val OPT_FORBIDDEN_API_MODE: String = "forbiddenApiMode"
    const val OPT_FORBIDDEN_API_PREFIX: String = "forbiddenApiPrefix"
    const val OPT_METADATA_OUTPUT: String = "metadataOutput"

    val ENABLED: CompilerConfigurationKey<Boolean> = CompilerConfigurationKey.create("k2wasm.enabled")
    val STRIP_PRECONDITION_MESSAGES: CompilerConfigurationKey<Boolean> = CompilerConfigurationKey.create("k2wasm.stripPreconditionMessages")
    val STRIP_ASSERTIONS: CompilerConfigurationKey<Boolean> = CompilerConfigurationKey.create("k2wasm.stripAssertions")
    val NO_ALLOC_MODE: CompilerConfigurationKey<DiagnosticMode> = CompilerConfigurationKey.create("k2wasm.noAllocMode")
    val FORBIDDEN_API_MODE: CompilerConfigurationKey<DiagnosticMode> = CompilerConfigurationKey.create("k2wasm.forbiddenApiMode")
    val FORBIDDEN_API_PREFIXES: CompilerConfigurationKey<List<String>> = CompilerConfigurationKey.create("k2wasm.forbiddenApiPrefixes")
    val METADATA_OUTPUT_PATH: CompilerConfigurationKey<String> = CompilerConfigurationKey.create("k2wasm.metadataOutputPath")

    fun fromConfiguration(configuration: CompilerConfiguration): K2WasmCompilerConfig = K2WasmCompilerConfig(
        enabled = configuration[ENABLED] ?: true,
        stripPreconditionMessages = configuration[STRIP_PRECONDITION_MESSAGES] ?: false,
        stripAssertions = configuration[STRIP_ASSERTIONS] ?: false,
        noAllocMode = configuration[NO_ALLOC_MODE] ?: DiagnosticMode.WARN,
        forbiddenApiMode = configuration[FORBIDDEN_API_MODE] ?: DiagnosticMode.ERROR,
        forbiddenApiPrefixes = configuration[FORBIDDEN_API_PREFIXES] ?: emptyList(),
        metadataOutputPath = configuration[METADATA_OUTPUT_PATH],
    )
}
