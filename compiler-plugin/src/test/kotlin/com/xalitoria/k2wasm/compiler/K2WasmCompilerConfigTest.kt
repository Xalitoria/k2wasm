package com.xalitoria.k2wasm.compiler

import org.jetbrains.kotlin.config.CompilerConfiguration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class K2WasmCompilerConfigTest {
    @OptIn(CompilerConfiguration.Internals::class)
    @Test
    fun `parses CLI options into K2WasmCompilerConfig`() {
        val processor = K2WasmCommandLineProcessor()
        val configuration = CompilerConfiguration()
        val byName = processor.pluginOptions.associateBy { it.optionName }

        processor.processOption(byName.getValue("enabled"), "true", configuration)
        processor.processOption(byName.getValue("stripPreconditionMessages"), "true", configuration)
        processor.processOption(byName.getValue("stripAssertions"), "true", configuration)
        processor.processOption(byName.getValue("noAllocMode"), "error", configuration)
        processor.processOption(byName.getValue("forbiddenApiMode"), "warn", configuration)
        processor.processOption(byName.getValue("forbiddenApiPrefix"), "kotlin.text.Regex", configuration)
        processor.processOption(byName.getValue("forbiddenApiPrefix"), "kotlin.io.println", configuration)

        val parsed = K2WasmConfigurationKeys.fromConfiguration(configuration)
        assertTrue(parsed.enabled)
        assertTrue(parsed.stripPreconditionMessages)
        assertTrue(parsed.stripAssertions)
        assertEquals(DiagnosticMode.ERROR, parsed.noAllocMode)
        assertEquals(DiagnosticMode.WARN, parsed.forbiddenApiMode)
        assertEquals(listOf("kotlin.text.Regex", "kotlin.io.println"), parsed.forbiddenApiPrefixes)
    }
}
