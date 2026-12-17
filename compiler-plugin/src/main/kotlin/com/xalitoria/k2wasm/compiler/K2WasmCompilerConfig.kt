package com.xalitoria.k2wasm.compiler

import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey

/** Enforcement level for static `@WasmNoAlloc` and forbidden-API diagnostics. */
public enum class DiagnosticMode {
    OFF,
    WARN,
    ERROR,
    ;

    public companion object {
        public fun parse(raw: String): DiagnosticMode = when (raw.trim().lowercase()) {
            "off", "none", "false", "disabled" -> OFF
            "warn", "warning" -> WARN
            "error", "strict", "true" -> ERROR
            else -> throw IllegalArgumentException("Invalid k2wasm diagnostic mode '$raw' (expected: off | warn | error)")
        }
    }
}

/** Parsed options consumed by [K2WasmIrTransformer]. */
public data class K2WasmCompilerConfig(
    val enabled: Boolean = true,
    val stripPreconditionMessages: Boolean = false,
    val stripAssertions: Boolean = false,
    val noAllocMode: DiagnosticMode = DiagnosticMode.WARN,
    val forbiddenApiMode: DiagnosticMode = DiagnosticMode.ERROR,
    val forbiddenApiPrefixes: List<String> = emptyList(),
    val allocatingApiPrefixes: List<String> = emptyList(),
    val metadataOutputPath: String? = null,
    val metadataFragmentsDirPath: String? = null,
)

public object K2WasmConfigurationKeys {
    public const val PLUGIN_ID: String = "com.xalitoria.k2wasm"

    public const val OPT_ENABLED: String = "enabled"
    public const val OPT_STRIP_PRECONDITION_MESSAGES: String = "stripPreconditionMessages"
    public const val OPT_STRIP_ASSERTIONS: String = "stripAssertions"
    public const val OPT_NO_ALLOC_MODE: String = "noAllocMode"
    public const val OPT_FORBIDDEN_API_MODE: String = "forbiddenApiMode"
    public const val OPT_FORBIDDEN_API_PREFIX: String = "forbiddenApiPrefix"
    public const val OPT_ALLOCATING_API_PREFIX: String = "allocatingApiPrefix"
    public const val OPT_METADATA_OUTPUT: String = "metadataOutput"
    public const val OPT_METADATA_FRAGMENTS_DIR: String = "metadataFragmentsDir"

    public val ENABLED: CompilerConfigurationKey<Boolean> = CompilerConfigurationKey.create("k2wasm.enabled")
    public val STRIP_PRECONDITION_MESSAGES: CompilerConfigurationKey<Boolean> = CompilerConfigurationKey.create("k2wasm.stripPreconditionMessages")
    public val STRIP_ASSERTIONS: CompilerConfigurationKey<Boolean> = CompilerConfigurationKey.create("k2wasm.stripAssertions")
    public val NO_ALLOC_MODE: CompilerConfigurationKey<DiagnosticMode> = CompilerConfigurationKey.create("k2wasm.noAllocMode")
    public val FORBIDDEN_API_MODE: CompilerConfigurationKey<DiagnosticMode> = CompilerConfigurationKey.create("k2wasm.forbiddenApiMode")
    public val FORBIDDEN_API_PREFIXES: CompilerConfigurationKey<List<String>> = CompilerConfigurationKey.create("k2wasm.forbiddenApiPrefixes")
    public val ALLOCATING_API_PREFIXES: CompilerConfigurationKey<List<String>> = CompilerConfigurationKey.create("k2wasm.allocatingApiPrefixes")
    public val METADATA_OUTPUT_PATH: CompilerConfigurationKey<String> = CompilerConfigurationKey.create("k2wasm.metadataOutputPath")
    public val METADATA_FRAGMENTS_DIR_PATH: CompilerConfigurationKey<String> = CompilerConfigurationKey.create("k2wasm.metadataFragmentsDirPath")

    public fun normalizePrefix(raw: String): String = raw.trim().trimEnd('.')

    public fun fromConfiguration(configuration: CompilerConfiguration): K2WasmCompilerConfig = K2WasmCompilerConfig(
        enabled = configuration[ENABLED] ?: true,
        stripPreconditionMessages = configuration[STRIP_PRECONDITION_MESSAGES] ?: false,
        stripAssertions = configuration[STRIP_ASSERTIONS] ?: false,
        noAllocMode = configuration[NO_ALLOC_MODE] ?: DiagnosticMode.WARN,
        forbiddenApiMode = configuration[FORBIDDEN_API_MODE] ?: DiagnosticMode.ERROR,
        forbiddenApiPrefixes = configuration[FORBIDDEN_API_PREFIXES].orEmpty().map(::normalizePrefix).filter { it.isNotEmpty() }.distinct(),
        allocatingApiPrefixes = configuration[ALLOCATING_API_PREFIXES].orEmpty().map(::normalizePrefix).filter { it.isNotEmpty() }.distinct(),
        metadataOutputPath = configuration[METADATA_OUTPUT_PATH],
        metadataFragmentsDirPath = configuration[METADATA_FRAGMENTS_DIR_PATH],
    )
}
