package com.xalitoria.k2wasm.compiler

import com.xalitoria.k2wasm.runtime.WasmAllocates
import com.xalitoria.k2wasm.runtime.WasmCapability
import com.xalitoria.k2wasm.runtime.WasmFuelBudget
import com.xalitoria.k2wasm.runtime.WasmNoAlloc
import org.jetbrains.kotlin.config.CompilerConfiguration
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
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

    @Test
    fun `pins annotation FQNs against k2wasm-runtime classes`() {
        assertEquals(WasmNoAlloc::class.qualifiedName, K2WasmAnnotations.WASM_NO_ALLOC.asString())
        assertEquals(WasmAllocates::class.qualifiedName, K2WasmAnnotations.WASM_ALLOCATES.asString())
        assertEquals(WasmCapability::class.qualifiedName, K2WasmAnnotations.WASM_CAPABILITY.asString())
        assertEquals(WasmFuelBudget::class.qualifiedName, K2WasmAnnotations.WASM_FUEL_BUDGET.asString())
    }

    @Test
    fun `escapes all RFC 8259 control characters in quote`() {
        assertEquals("\"\\b\\f\\n\\r\\t\\\"\\\\\"", K2WasmMetadataWriter.quote("\b\u000C\n\r\t\"\\"))
        assertEquals("\"\\u0000\\u0001\\u001f \"", K2WasmMetadataWriter.quote("\u0000\u0001\u001F "))
    }

    @OptIn(CompilerConfiguration.Internals::class)
    @Test
    fun `reports option name on invalid boolean and normalizes allocatingApiPrefix`() {
        val processor = K2WasmCommandLineProcessor()
        val configuration = CompilerConfiguration()
        val byName = processor.pluginOptions.associateBy { it.optionName }

        val ex = assertFailsWith<IllegalArgumentException> {
            processor.processOption(byName.getValue("stripAssertions"), "maybe", configuration)
        }
        assertTrue(ex.message.orEmpty().contains("stripAssertions"), ex.message)

        processor.processOption(byName.getValue("allocatingApiPrefix"), "  com.example.alloc.  ", configuration)
        processor.processOption(byName.getValue("allocatingApiPrefix"), "com.example.alloc", configuration)
        processor.processOption(byName.getValue("forbiddenApiPrefix"), "kotlin.text.Regex.", configuration)

        val parsed = K2WasmConfigurationKeys.fromConfiguration(configuration)
        assertEquals(listOf("com.example.alloc"), parsed.allocatingApiPrefixes)
        assertEquals(listOf("kotlin.text.Regex"), parsed.forbiddenApiPrefixes)
    }

    @Test
    fun `matches forbidden API prefixes on dot boundaries after normalization`() {
        val checker = ForbiddenApiChecker(listOf("kotlin.text.Regex.", "kotlin.io.println"))
        assertEquals("kotlin.text.Regex", checker.findMatch("kotlin.text.Regex"))
        assertEquals("kotlin.text.Regex", checker.findMatch("kotlin.text.Regex.Companion.fromLiteral"))
        assertNull(checker.findMatch("kotlin.text.RegexOption"))
        assertEquals("kotlin.io.println", checker.findMatch("kotlin.io.println"))
        assertNull(checker.findMatch(null))
    }

    @Test
    fun `merges incremental metadata fragments prunes deleted files and detects cross-file duplicates once`() {
        val dir = Files.createTempDirectory("k2wasm-frag-test").toFile()
        try {
            val fragments = File(dir, "fragments")
            val out = File(dir, "meta.json")
            val fileA = File(dir, "A.kt").apply { writeText("") }.absolutePath
            val fileB = File(dir, "B.kt").apply { writeText("") }.absolutePath

            // Initial full compilation of A and B.
            val err1 = K2WasmMetadataWriter.mergeAndWrite(
                outputPath = out.absolutePath,
                fragmentsDir = fragments,
                visitedSourceFiles = setOf(fileA, fileB),
                exports = listOf(
                    ExportMetadataRecord("fn_a", "pkg.fnA", "() -> i32", true, 100L, fileA),
                    ExportMetadataRecord("fn_b", "pkg.fnB", "() -> i32", false, null, fileB),
                ),
                imports = listOf(
                    ImportMetadataRecord("env", "log", "pkg.log", "(i32) -> ()", listOf("log"), fileA),
                ),
            )
            assertTrue(err1.isEmpty(), "err1=$err1")
            val text1 = out.readText()
            assertTrue(text1.contains("\"fn_a\"") && text1.contains("\"fn_b\"") && text1.contains("\"log\""))

            // Incremental recompile of B only adding a duplicate of fn_a -> reports 1 cross-file error.
            val err2 = K2WasmMetadataWriter.mergeAndWrite(
                outputPath = out.absolutePath,
                fragmentsDir = fragments,
                visitedSourceFiles = setOf(fileB),
                exports = listOf(
                    ExportMetadataRecord("fn_a", "pkg.fnBDup", "() -> i32", false, null, fileB),
                ),
                imports = emptyList(),
            )
            assertEquals(1, err2.size, "err2=$err2")
            assertTrue(err2.single().contains("Duplicate @WasmExport('fn_a')"), err2.single())

            // Same-run full compile with duplicate across A and B -> does NOT double-report (already reported by AbiMetadataCollector).
            val errSameRun = K2WasmMetadataWriter.mergeAndWrite(
                outputPath = out.absolutePath,
                fragmentsDir = fragments,
                visitedSourceFiles = setOf(fileA, fileB),
                exports = listOf(
                    ExportMetadataRecord("fn_a", "pkg.fnA", "() -> i32", true, 100L, fileA),
                    ExportMetadataRecord("fn_a", "pkg.fnBDup", "() -> i32", false, null, fileB),
                ),
                imports = emptyList(),
            )
            assertTrue(errSameRun.isEmpty(), "errSameRun=$errSameRun")

            // Deleting A.kt and recompiling B.kt prunes A's fragment and removes duplicate error.
            assertTrue(File(fileA).delete())
            val err3 = K2WasmMetadataWriter.mergeAndWrite(
                outputPath = out.absolutePath,
                fragmentsDir = fragments,
                visitedSourceFiles = setOf(fileB),
                exports = listOf(
                    ExportMetadataRecord("fn_a", "pkg.fnBDup", "() -> i32", false, null, fileB),
                ),
                imports = emptyList(),
            )
            assertTrue(err3.isEmpty(), "err3=$err3")
            val text3 = out.readText()
            assertTrue(text3.contains("\"pkg.fnBDup\""))
            assertFalse(text3.contains("\"pkg.fnA\""))
            assertFalse(text3.contains("\"log\""))
        } finally {
            dir.deleteRecursively()
        }
    }
}
