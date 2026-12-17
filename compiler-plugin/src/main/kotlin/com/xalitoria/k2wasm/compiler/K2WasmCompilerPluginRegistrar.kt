@file:OptIn(ExperimentalCompilerApi::class, MessageCollectorAccess::class)

package com.xalitoria.k2wasm.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.MessageCollectorAccess
import org.jetbrains.kotlin.config.messageCollector
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import java.io.File

internal fun interface K2WasmDiagnosticSink {
    fun report(severity: CompilerMessageSeverity, message: String, location: CompilerMessageSourceLocation?)
}

public class K2WasmCompilerPluginRegistrar : CompilerPluginRegistrar() {
    override val pluginId: String = K2WasmConfigurationKeys.PLUGIN_ID

    override val supportsK2: Boolean = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val pluginConfig = K2WasmConfigurationKeys.fromConfiguration(configuration)
        if (!pluginConfig.enabled) return
        val collector = configuration.messageCollector
        val sink = K2WasmDiagnosticSink { severity, message, location ->
            collector.report(severity, message, location)
        }
        IrGenerationExtension.registerExtension(K2WasmIrGenerationExtension(pluginConfig, sink))
    }
}

private class K2WasmIrGenerationExtension(
    private val config: K2WasmCompilerConfig,
    private val diagnosticSink: K2WasmDiagnosticSink,
) : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val transformer = K2WasmIrTransformer(config, pluginContext, diagnosticSink)
        moduleFragment.transform(transformer, null)
        val outputPath = config.metadataOutputPath ?: return
        val fragmentsDirPath = config.metadataFragmentsDirPath
        if (fragmentsDirPath != null) {
            val duplicates = K2WasmMetadataWriter.mergeAndWrite(
                outputPath = outputPath,
                fragmentsDir = File(fragmentsDirPath),
                visitedSourceFiles = transformer.visitedSourceFiles,
                exports = transformer.collectedExports,
                imports = transformer.collectedImports,
            )
            for (err in duplicates) {
                diagnosticSink.report(CompilerMessageSeverity.ERROR, err, null)
            }
        } else {
            K2WasmMetadataWriter.writeToFile(
                path = outputPath,
                exports = transformer.collectedExports,
                imports = transformer.collectedImports,
            )
        }
    }
}
