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
        processor.processOption(byName.getValue("metadataOutput"), "/tmp/meta.json", configuration)

        val parsed = K2WasmConfigurationKeys.fromConfiguration(configuration)
        assertTrue(parsed.enabled)
        assertTrue(parsed.stripPreconditionMessages)
        assertTrue(parsed.stripAssertions)
        assertEquals(DiagnosticMode.ERROR, parsed.noAllocMode)
        assertEquals(DiagnosticMode.WARN, parsed.forbiddenApiMode)
        assertEquals(listOf("kotlin.text.Regex", "kotlin.io.println"), parsed.forbiddenApiPrefixes)
        assertEquals("/tmp/meta.json", parsed.metadataOutputPath)
    }

    @Test
    fun `formats deterministic sorted ABI metadata JSON`() {
        val jsonA = K2WasmMetadataWriter.formatJson(
            exports = listOf(
                ExportMetadataRecord("b_fn", "pkg.b", "(i32) -> i32", noAlloc = false, fuelBudget = 10_000),
                ExportMetadataRecord("a_fn", "pkg.a", "() -> ()", noAlloc = true, fuelBudget = null),
            ),
            imports = listOf(
                ImportMetadataRecord("env", "log", "pkg.log", "(i32) -> ()", listOf("log", "audit", "log")),
                ImportMetadataRecord("env", "read", "pkg.read", "(i32, i32) -> i32", listOf("events")),
            ),
        )
        val jsonB = K2WasmMetadataWriter.formatJson(
            exports = listOf(
                ExportMetadataRecord("a_fn", "pkg.a", "() -> ()", noAlloc = true, fuelBudget = null),
                ExportMetadataRecord("b_fn", "pkg.b", "(i32) -> i32", noAlloc = false, fuelBudget = 10_000),
            ),
            imports = listOf(
                ImportMetadataRecord("env", "read", "pkg.read", "(i32, i32) -> i32", listOf("events")),
                ImportMetadataRecord("env", "log", "pkg.log", "(i32) -> ()", listOf("audit", "log")),
            ),
        )
        assertEquals(jsonA, jsonB)
        assertTrue(jsonA.contains("\"capabilities\": [\"audit\", \"events\", \"log\"]"))
        assertTrue(jsonA.contains("\"name\": \"a_fn\""))
        assertTrue(jsonA.contains("\"fuelBudget\": 10000"))
    }
}
