@file:OptIn(ExperimentalCompilerApi::class)

package com.xalitoria.k2wasm.compiler

import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration

public class K2WasmCommandLineProcessor : CommandLineProcessor {
    override val pluginId: String = K2WasmConfigurationKeys.PLUGIN_ID

    override val pluginOptions: Collection<AbstractCliOption> = listOf(
        CliOption(
            optionName = K2WasmConfigurationKeys.OPT_ENABLED,
            valueDescription = "<true|false>",
            description = "Enable or disable k2wasm IR optimization and verification passes.",
            required = false,
            allowMultipleOccurrences = false,
        ),
        CliOption(
            optionName = K2WasmConfigurationKeys.OPT_STRIP_PRECONDITION_MESSAGES,
            valueDescription = "<true|false>",
            description = "Rewrite require/check/error/requireNotNull/checkNotNull calls to no-message throws.",
            required = false,
            allowMultipleOccurrences = false,
        ),
        CliOption(
            optionName = K2WasmConfigurationKeys.OPT_STRIP_ASSERTIONS,
            valueDescription = "<true|false>",
            description = "Replace kotlin.assert calls with empty Unit expressions.",
            required = false,
            allowMultipleOccurrences = false,
        ),
        CliOption(
            optionName = K2WasmConfigurationKeys.OPT_NO_ALLOC_MODE,
            valueDescription = "<off|warn|error>",
            description = "Diagnostic severity for heap allocations detected inside @WasmNoAlloc scopes.",
            required = false,
            allowMultipleOccurrences = false,
        ),
        CliOption(
            optionName = K2WasmConfigurationKeys.OPT_FORBIDDEN_API_MODE,
            valueDescription = "<off|warn|error>",
            description = "Diagnostic severity for calls matching configured forbiddenApiPrefix entries.",
            required = false,
            allowMultipleOccurrences = false,
        ),
        CliOption(
            optionName = K2WasmConfigurationKeys.OPT_FORBIDDEN_API_PREFIX,
            valueDescription = "<fqn-prefix>",
            description = "Disallowed fully-qualified declaration prefix (may be specified multiple times).",
            required = false,
            allowMultipleOccurrences = true,
        ),
        CliOption(
            optionName = K2WasmConfigurationKeys.OPT_ALLOCATING_API_PREFIX,
            valueDescription = "<fqn-prefix>",
            description = "Additional fully-qualified declaration prefix treated as allocating inside @WasmNoAlloc scopes.",
            required = false,
            allowMultipleOccurrences = true,
        ),
        CliOption(
            optionName = K2WasmConfigurationKeys.OPT_METADATA_OUTPUT,
            valueDescription = "<path>",
            description = "Optional path where deterministic source-level Wasm ABI metadata JSON is written.",
            required = false,
            allowMultipleOccurrences = false,
        ),
        CliOption(
            optionName = K2WasmConfigurationKeys.OPT_METADATA_FRAGMENTS_DIR,
            valueDescription = "<dir>",
            description = "Optional directory holding per-source-file ABI metadata fragments for incremental compilation safety.",
            required = false,
            allowMultipleOccurrences = false,
        ),
    )

    override fun processOption(
        option: AbstractCliOption,
        value: String,
        configuration: CompilerConfiguration,
    ) {
        when (option.optionName) {
            K2WasmConfigurationKeys.OPT_ENABLED ->
                configuration.put(K2WasmConfigurationKeys.ENABLED, parseBooleanOption(option.optionName, value))
            K2WasmConfigurationKeys.OPT_STRIP_PRECONDITION_MESSAGES ->
                configuration.put(K2WasmConfigurationKeys.STRIP_PRECONDITION_MESSAGES, parseBooleanOption(option.optionName, value))
            K2WasmConfigurationKeys.OPT_STRIP_ASSERTIONS ->
                configuration.put(K2WasmConfigurationKeys.STRIP_ASSERTIONS, parseBooleanOption(option.optionName, value))
            K2WasmConfigurationKeys.OPT_NO_ALLOC_MODE ->
                configuration.put(K2WasmConfigurationKeys.NO_ALLOC_MODE, DiagnosticMode.parse(value))
            K2WasmConfigurationKeys.OPT_FORBIDDEN_API_MODE ->
                configuration.put(K2WasmConfigurationKeys.FORBIDDEN_API_MODE, DiagnosticMode.parse(value))
            K2WasmConfigurationKeys.OPT_FORBIDDEN_API_PREFIX -> {
                val normalized = K2WasmConfigurationKeys.normalizePrefix(value)
                if (normalized.isNotEmpty()) {
                    configuration.appendList(K2WasmConfigurationKeys.FORBIDDEN_API_PREFIXES, normalized)
                }
            }
            K2WasmConfigurationKeys.OPT_ALLOCATING_API_PREFIX -> {
                val normalized = K2WasmConfigurationKeys.normalizePrefix(value)
                if (normalized.isNotEmpty()) {
                    configuration.appendList(K2WasmConfigurationKeys.ALLOCATING_API_PREFIXES, normalized)
                }
            }
            K2WasmConfigurationKeys.OPT_METADATA_OUTPUT -> {
                val trimmed = value.trim()
                if (trimmed.isNotEmpty()) {
                    configuration.put(K2WasmConfigurationKeys.METADATA_OUTPUT_PATH, trimmed)
                }
            }
            K2WasmConfigurationKeys.OPT_METADATA_FRAGMENTS_DIR -> {
                val trimmed = value.trim()
                if (trimmed.isNotEmpty()) {
                    configuration.put(K2WasmConfigurationKeys.METADATA_FRAGMENTS_DIR_PATH, trimmed)
                }
            }
            else -> throw IllegalArgumentException("Unexpected k2wasm compiler plugin option: ${option.optionName}")
        }
    }

    private fun parseBooleanOption(optionName: String, value: String): Boolean =
        value.trim().toBooleanStrictOrNull()
            ?: throw IllegalArgumentException(
                "Invalid boolean value '$value' for k2wasm compiler option '$optionName' (expected: true | false).",
            )
}
