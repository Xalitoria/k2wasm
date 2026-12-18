package com.xalitoria.k2wasm.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WasmInspectorAndVerifierTest {
    @Test
    fun `inspects strips and verifies a minimal Wasm module in Chasm 2_5_0`() {
        val raw = buildSampleModule(includeCustomSections = true)
        val rawStats = WasmBinaryInspector.inspect(raw)

        assertEquals(1, rawStats.importedFunctionCount)
        assertEquals(1, rawStats.definedFunctionCount)
        assertEquals(1, rawStats.memories.size)
        assertEquals(1L, rawStats.memories[0].minPages)
        assertEquals(2, rawStats.customSections.size)
        assertTrue(rawStats.customSections.any { it.name == "custom:name" })
        assertTrue(rawStats.customSections.any { it.name == "custom:producers" })
        assertEquals("host_probe", rawStats.imports.single().name)
        assertEquals("() -> i32", rawStats.imports.single().signature)
        assertTrue(rawStats.exports.any { it.name == "run" && it.signature == "(i32) -> i32" })
        assertEquals("run_impl", rawStats.functionSizes.single().name)

        val stripped = WasmStripper.stripCustomSections(raw)
        assertTrue(stripped.size < raw.size)
        val strippedStats = WasmBinaryInspector.inspect(stripped)
        assertTrue(strippedStats.customSections.isEmpty())

        val contract = WasmContract(
            allowedImports = mapOf("env" to setOf("host_probe")),
            requiredExports = mapOf("run" to WasmEntityKind.FUNCTION),
            requiredExportSignatures = mapOf("run" to "(i32) -> i32"),
            requireMemoryExport = true,
            forbidStartSection = true,
            forbidCustomSections = true,
            maxRawBytes = 256,
            maxInitialMemoryPages = 2,
        )
        assertTrue(contract.evaluate(rawStats).isNotEmpty(), "Expected raw module with custom sections to fail contract")
        assertEquals(emptyList(), contract.evaluate(strippedStats))

        val chasm = ChasmVerifier.verify(
            wasmBytes = stripped,
            mockI32Returns = mapOf("env.host_probe" to 700),
            smokeCalls = listOf(SmokeCallSpec("run", intArgs = listOf(78), expectedI32 = 778, maxFuel = 1_000)),
        )
        assertTrue(chasm.ok, "Expected Chasm verification ok, errors=${chasm.errors}")
        assertEquals(1, chasm.callOutcomes.size)
        assertEquals(778, chasm.callOutcomes.single().returnI32)
        assertTrue(chasm.callOutcomes.single().fuelConsumed > 0)
    }

    @Test
    fun `detects contract violations and runtime target flags`() {
        val stripped = WasmStripper.stripCustomSections(buildSampleModule(includeCustomSections = false))
        val stats = WasmBinaryInspector.inspect(stripped)

        val strict = WasmContract(
            allowedImports = mapOf("wasi_snapshot_preview1" to WasmContract.SAFE_WASI_PREVIEW1_FUNCTIONS),
            requiredExports = mapOf("missing_fn" to WasmEntityKind.FUNCTION),
            maxRawBytes = 10,
        )
        val violations = strict.evaluate(stats)
        assertEquals(3, violations.size, "Violations: $violations")

        val chasmSettings = ResolvedOptimizationSettings.resolve(OptimizationProfile.TINY, WasmRuntimeTarget.CHASM)
        val wasmOptArgs = BinaryenPipeline.wasmOptArgs(chasmSettings)
        assertFalse("--enable-stack-switching" in wasmOptArgs)
        assertFalse("--enable-simd" in wasmOptArgs)
        assertTrue("--enable-gc" in wasmOptArgs)
        assertTrue("--closed-world" in wasmOptArgs)
        assertTrue("-Oz" in wasmOptArgs)
        assertTrue("--strip-debug" in wasmOptArgs)

        val compilerArgs = BinaryenPipeline.kotlinLinkCompilerArgs(chasmSettings)
        assertTrue("-Xwasm-use-traps-instead-of-exceptions" in compilerArgs)
        assertTrue("-Xwasm-debug-info=false" in compilerArgs)
        assertTrue("-Xwasm-kclass-fqn=false" in compilerArgs)
        assertTrue("-Xwasm-use-stack-switching-proposal=false" in compilerArgs)
    }

    @Test
    fun `drops named exports and converts start section to _initialize`() {
        val raw = buildModuleWithStartAndExtraExport()
        val rawStats = WasmBinaryInspector.inspect(raw)
        assertTrue(rawStats.hasStartSection)
        assertTrue(rawStats.exports.any { it.name == "cabi_realloc" })

        val dropped = WasmStripper.dropExports(raw, setOf("cabi_realloc"))
        val droppedStats = WasmBinaryInspector.inspect(dropped)
        assertFalse(droppedStats.exports.any { it.name == "cabi_realloc" })

        val reactor = WasmStripper.convertStartToInitialize(dropped)
        val reactorStats = WasmBinaryInspector.inspect(reactor)
        assertFalse(reactorStats.hasStartSection)
        assertTrue(reactorStats.exports.any { it.name == "_initialize" && it.signature == "() -> ()" })

        val verified = ChasmVerifier.verify(
            wasmBytes = reactor,
            smokeCalls = listOf(SmokeCallSpec("ping", expectedI32 = 7)),
        )
        assertTrue(verified.ok, "errors=${verified.errors}")
        assertEquals(true, verified.initOutcome?.ok)
        assertEquals(7, verified.callOutcomes.single().returnI32)
    }

    @Test
    fun `prunes dead array_new_data start loader while preserving live exports`() {
        val out = ByteArrayOutputStream()
        fun section(id: Int, vararg body: Int) {
            out.write(id); out.write(body.size); for (b in body) out.write(b)
        }
        fun name(s: String): IntArray = intArrayOf(s.length) + s.encodeToByteArray().map { it.toInt() and 0xFF }
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        // Type 0: () -> i32, Type 1: () -> (), Type 2: array i64
        section(1, 3, 0x60, 0, 1, 0x7F, 0x60, 0, 0, 0x5E, 0x7E, 0x00)
        // func 0 = ping (type 0), func 1 = start (type 1)
        section(3, 2, 0, 1)
        section(7, 1, *name("ping"), 0x00, 0x00)
        section(8, 1)
        // dataCount = 1
        section(12, 1)
        val pingBody = intArrayOf(0x00, 0x41, 0x2A, 0x0B)
        // 0 locals; i32.const 0; i32.const 2; array.new_data 2 0; drop; end
        val startBody = intArrayOf(0x00, 0x41, 0x00, 0x41, 0x02, 0xFB, 0x09, 0x02, 0x00, 0x1A, 0x0B)
        section(10, 2, pingBody.size, *pingBody, startBody.size, *startBody)
        // data: 1 passive segment (0x01) of 16 zero bytes
        section(11, 1, 0x01, 16, *IntArray(16) { 0 })

        val raw = out.toByteArray()
        val pruned = WasmStripper.pruneDeadInitStringTable(raw)
        assertTrue(pruned.size < raw.size)
        val stats = WasmBinaryInspector.inspect(pruned)
        assertFalse(stats.hasStartSection)
        assertEquals(0, stats.dataSegmentCount)
        assertFalse(stats.hasDataCountSection)

        val verified = ChasmVerifier.verify(pruned, smokeCalls = listOf(SmokeCallSpec("ping", expectedI32 = 42)))
        assertTrue(verified.ok, "errors=${verified.errors}")
        assertEquals(42, verified.callOutcomes.single().returnI32)
    }

    @Test
    fun `ensures empty _initialize export when absent and is idempotent when present`() {
        val raw = WasmStripper.stripCustomSections(buildSampleModule(includeCustomSections = false))
        assertFalse(WasmBinaryInspector.inspect(raw).exports.any { it.name == "_initialize" })

        val withInit = WasmStripper.ensureExportedEmptyFunction(raw)
        val initStats = WasmBinaryInspector.inspect(withInit)
        assertTrue(initStats.exports.any { it.name == "_initialize" && it.signature == "() -> ()" })
        // Idempotent when already exported.
        assertTrue(withInit.contentEquals(WasmStripper.ensureExportedEmptyFunction(withInit)))

        val verified = ChasmVerifier.verify(
            wasmBytes = withInit,
            mockI32Returns = mapOf("env.host_probe" to 10),
            smokeCalls = listOf(SmokeCallSpec("run", intArgs = listOf(5), expectedI32 = 15)),
        )
        assertTrue(verified.ok, "errors=${verified.errors}")
        assertEquals(true, verified.initOutcome?.ok)
    }

    @Test
    fun `resolves function names from symbol map and falls back to export names`() {
        val stripped = WasmStripper.stripCustomSections(buildSampleModule(includeCustomSections = false))
        val fallbackStats = WasmBinaryInspector.inspect(stripped)
        assertEquals("export:run", fallbackStats.functionSizes.single().name)

        val mappedStats = WasmBinaryInspector.inspect(stripped, symbolMap = mapOf(1 to "sample.runImpl"))
        assertEquals("sample.runImpl", mappedStats.functionSizes.single().name)

        val numericOnlyStats = WasmBinaryInspector.inspect(stripped, symbolMap = mapOf(1 to "0"))
        assertEquals("export:run", numericOnlyStats.functionSizes.single().name)
    }

    @Test
    fun `audits source ABI metadata, relaxes debug contracts, and formats report diffs`() {
        val raw = buildSampleModule(includeCustomSections = true)
        val stripped = WasmStripper.stripCustomSections(raw)
        val rawStats = WasmBinaryInspector.inspect(raw)
        val strippedStats = WasmBinaryInspector.inspect(stripped)

        val metaJson = """
            {
              "schemaVersion": 1,
              "capabilities": ["probe", "unused-cap"],
              "exports": [
                {"name": "run", "kotlinFqName": "pkg.run", "signature": "(i32) -> i32", "noAlloc": true, "fuelBudget": 500}
              ],
              "imports": [
                {"module": "env", "name": "host_probe", "kotlinFqName": "pkg.probe", "signature": "() -> i32", "capabilities": ["probe"]}
              ]
            }
        """.trimIndent()
        val parsed = AbiMetadata.parseSourceJson(metaJson)
        val audit = AbiMetadata.audit(parsed, strippedStats)
        assertEquals(setOf("probe"), audit.usedCapabilities)
        assertEquals(setOf("unused-cap"), audit.unusedCapabilities)
        assertEquals(emptyList(), audit.undocumentedImports)
        assertEquals(mapOf("run" to 500L), audit.fuelBudgetsByExport)

        val descriptor = AbiMetadata.formatDescriptorJson("demo", "0.1.0", "demo.wasm", "tiny", "chasm", strippedStats, parsed)
        assertTrue(descriptor.contains("\"capabilities\": [\"probe\"]"))
        assertTrue(descriptor.contains("\"fuelBudget\": 500"))

        val strictContract = WasmContract(
            allowedImports = mapOf("env" to setOf("host_probe")),
            forbidCustomSections = true,
            maxRawBytes = 100,
            maxInitFuel = 50,
            requireDocumentedCapabilities = true,
        )
        assertTrue(strictContract.evaluate(rawStats, audit).isNotEmpty())
        val [debugContract, relaxed] = strictContract.relaxedForDebug()
        assertEquals(emptyList(), debugContract.evaluate(rawStats, audit))
        assertTrue("forbidCustomSections" in relaxed)
        assertTrue("maxRawBytes" in relaxed)

        val baseJson = SizeReport.formatJson("demo", "debug", "chasm", null, rawStats, audit)
        val curJson = SizeReport.formatJson("demo", "tiny", "chasm", rawStats, strippedStats, audit)
        val diff = SizeReport.diff(SizeReport.parseReportJson(baseJson), SizeReport.parseReportJson(curJson))
        assertTrue(diff.rawDelta < 0)
        val diffText = SizeReport.formatDiffText(diff)
        assertTrue(diffText.contains("k2wasm diff: demo"))
    }

    @Test
    fun `supports mock memory writes, sequential responses, and fuel budget enforcement`() {
        // Module: imports env.read(ptr:i32, cap:i32)->i32, exports memory(1), read_first()->i32
        val out = ByteArrayOutputStream()
        fun section(id: Int, vararg body: Int) {
            out.write(id); out.write(body.size); for (b in body) out.write(b)
        }
        fun name(s: String): IntArray = intArrayOf(s.length) + s.encodeToByteArray().map { it.toInt() and 0xFF }
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        // Type 0: (i32, i32) -> i32, Type 1: () -> i32
        section(1, 2, 0x60, 2, 0x7F, 0x7F, 1, 0x7F, 0x60, 0, 1, 0x7F)
        section(2, 1, *name("env"), *name("read"), 0x00, 0x00)
        section(3, 1, 1)
        section(5, 1, 0x00, 1)
        section(7, 2, *name("memory"), 0x02, 0x00, *name("read_first"), 0x00, 0x01)
        // call 0 (16, 4); drop; i32.const 16; i32.load align=2 offset=0; end
        val body = intArrayOf(0x00, 0x41, 16, 0x41, 4, 0x10, 0x00, 0x1A, 0x41, 16, 0x28, 0x02, 0x00, 0x0B)
        section(10, 1, body.size, *body)
        val wasm = out.toByteArray()

        val result = ChasmVerifier.verify(
            wasmBytes = wasm,
            mockMemoryWrites = listOf(
                MockMemoryWrite("env.read", byteArrayOf(0x07, 0x00, 0x00, 0x00)),
                MockMemoryWrite("env.read", byteArrayOf(0x2A, 0x00, 0x00, 0x00)),
            ),
            smokeCalls = listOf(
                SmokeCallSpec("read_first", expectedI32 = 7),
                SmokeCallSpec("read_first", expectedI32 = 42),
            ),
        )
        assertTrue(result.ok, "errors=${result.errors}")
        assertEquals(listOf(7, 42), result.callOutcomes.map { it.returnI32 })

        // Verify @WasmFuelBudget map triggers failure when exceeded (0 is strictly below consumed >= 1).
        val overBudget = ChasmVerifier.verify(
            wasmBytes = wasm,
            exportFuelBudgets = mapOf("read_first" to 0L),
            smokeCalls = listOf(SmokeCallSpec("read_first")),
        )
        assertFalse(overBudget.ok, "Expected fuel budget failure, fuel=${overBudget.callOutcomes.single().fuelConsumed}")
        assertTrue(overBudget.errors.any { it.contains("exceeding budget of 0") }, "errors=${overBudget.errors}")
    }

    private fun buildModuleWithStartAndExtraExport(): ByteArray {
        val out = ByteArrayOutputStream()
        fun section(id: Int, vararg body: Int) {
            out.write(id); out.write(body.size); for (b in body) out.write(b)
        }
        fun name(s: String): IntArray = intArrayOf(s.length) + s.encodeToByteArray().map { it.toInt() and 0xFF }
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        // Type 0: () -> (), Type 1: () -> i32
        section(1, 2, 0x60, 0, 0, 0x60, 0, 1, 0x7F)
        // func 0 = init (type 0), func 1 = ping (type 1), func 2 = cabi_realloc stub (type 1)
        section(3, 3, 0, 1, 1)
        section(7, 2, *name("ping"), 0x00, 0x01, *name("cabi_realloc"), 0x00, 0x02)
        // start = func 0
        section(8, 0)
        // code
        val initBody = intArrayOf(0x00, 0x0B)
        val pingBody = intArrayOf(0x00, 0x41, 0x07, 0x0B)
        section(10, 3, initBody.size, *initBody, pingBody.size, *pingBody, pingBody.size, *pingBody)
        return out.toByteArray()
    }

    @Test
    fun `produces deterministic SHA-256 ZIP bundles`() {
        val dir = Files.createTempDirectory("k2wasm-zip-test").toFile()
        try {
            val zipA = File(dir, "a.zip")
            val zipB = File(dir, "b.zip")
            val shaA = DeterministicZipPacker.pack(zipA, mapOf("b.txt" to "two".toByteArray(), "a.txt" to "one".toByteArray()))
            val shaB = DeterministicZipPacker.pack(zipB, mapOf("a.txt" to "one".toByteArray(), "b.txt" to "two".toByteArray()))
            assertEquals(shaA, shaB)
            assertTrue(zipA.readBytes().contentEquals(zipB.readBytes()))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Builds a tiny Wasm 1.0 module: imports env.host_probe()->i32, exports memory(1) & run(i32)->i32 = host_probe() + arg0. */
    private fun buildSampleModule(includeCustomSections: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        fun section(id: Int, vararg body: Int) {
            out.write(id)
            out.write(body.size)
            for (b in body) out.write(b)
        }
        fun name(s: String): IntArray = intArrayOf(s.length) + s.encodeToByteArray().map { it.toInt() and 0xFF }

        // Magic + version
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        // Type: 0=() -> i32, 1=(i32) -> i32
        section(1, 2, 0x60, 0, 1, 0x7F, 0x60, 1, 0x7F, 1, 0x7F)
        // Import: env.host_probe (func 0, type 0)
        section(2, 1, *name("env"), *name("host_probe"), 0x00, 0x00)
        // Function: func 1 has type 1
        section(3, 1, 1)
        // Memory: min 1 page
        section(5, 1, 0x00, 1)
        // Export: memory (0), run (func 1)
        section(7, 2, *name("memory"), 0x02, 0x00, *name("run"), 0x00, 0x01)
        // Code: call 0; local.get 0; i32.add; end
        val body = intArrayOf(0x00, 0x10, 0x00, 0x20, 0x00, 0x6A, 0x0B)
        section(10, 1, body.size, *body)

        if (includeCustomSections) {
            // Custom "name" section: subsection 1 (func names): 1 entry: func 1 -> "run_impl"
            val fnName = name("run_impl")
            val sub = intArrayOf(1, 1, *fnName)
            section(0, *name("name"), 1, sub.size, *sub)
            // Custom "producers" section
            section(0, *name("producers"), 0)
        }
        return out.toByteArray()
    }
}
