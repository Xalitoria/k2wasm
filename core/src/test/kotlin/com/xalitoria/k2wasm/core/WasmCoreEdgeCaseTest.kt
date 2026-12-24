package com.xalitoria.k2wasm.core

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WasmCoreEdgeCaseTest {
    private fun module(block: ModuleBuilder.() -> Unit): ByteArray =
        ModuleBuilder().apply(block).build()

    private class ModuleBuilder {
        private val out = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        }

        fun section(id: Int, vararg body: Int) {
            out.write(id)
            writeUleb(out, body.size)
            for (b in body) out.write(b and 0xFF)
        }

        fun custom(name: String, vararg payload: Int) {
            val bytes = name(name) + payload
            section(0, *bytes)
        }

        fun name(s: String): IntArray = intArrayOf(s.length) + s.encodeToByteArray().map { it.toInt() and 0xFF }

        fun build(): ByteArray = out.toByteArray()

        private fun writeUleb(stream: ByteArrayOutputStream, value: Int) {
            var rem = value
            do {
                var byte = rem and 0x7F
                rem = rem ushr 7
                if (rem != 0) byte = byte or 0x80
                stream.write(byte)
            } while (rem != 0)
        }
    }

    @Test
    fun `convertStartToInitialize preserves canonical order when tag section 13 is present`() {
        val wasm = module {
            // Type 0: () -> ()
            section(1, 1, 0x60, 0, 0)
            // Func 0: type 0
            section(3, 1, 0)
            // Tag 0 (section 13): attribute=0, type=0 (no export section 7 yet!)
            section(13, 1, 0x00, 0)
            // Start: func 0
            section(8, 0)
            // Code: empty body
            section(10, 1, 2, 0x00, 0x0B)
        }

        val converted = WasmStripper.convertStartToInitialize(wasm)
        val stats = WasmBinaryInspector.inspect(converted)
        val sectionIds = stats.sections.map { it.id }
        assertTrue(sectionIds.indexOf(13) < sectionIds.indexOf(7), "Expected tag (13) before export (7): $sectionIds")
        assertFalse(stats.hasStartSection)
        assertTrue(stats.exports.any { it.name == "_initialize" && it.signature == "() -> ()" })

        val verified = ChasmVerifier.verify(converted)
        assertTrue(verified.ok, "errors=${verified.errors}")
        assertEquals(true, verified.initOutcome?.ok)
    }

    @Test
    fun `convertStartToInitialize emits standalone trampoline when start function type is inside a rec group`() {
        // Simulates Binaryen --closed-world placing the start function's () -> () type inside a
        // multi-type rec group. Exporting it directly fails Component Model validation; wrapping
        // it in a standalone () -> () trampoline preserves iso-recursive typing and calls start.
        val wasm = module {
            // 1 rec group with 2 subtypes: type 0 = (array i64), type 1 = (func () -> ())
            section(1, 1, 0x4E, 2, 0x5E, 0x7E, 0x00, 0x60, 0, 0)
            // 1 defined func using type 1
            section(3, 1, 1)
            // Global 0 (mut i32 = 0) mutated by start function to prove trampoline runs it.
            section(6, 1, 0x7F, 0x01, 0x41, 0x00, 0x0B)
            // Export global 0? No, export a getter func? Even simpler: export start-flag getter using standalone type or verify global mutation.
            // Start section pointing to func 0
            section(8, 0)
            // Code: func 0 sets global 0 = 42
            section(10, 1, 6, 0x00, 0x41, 42, 0x24, 0x00, 0x0B)
        }

        val converted = WasmStripper.convertStartToInitialize(wasm)
        val stats = WasmBinaryInspector.inspect(converted)
        assertFalse(stats.hasStartSection)
        assertEquals(2, stats.definedFunctionCount, "Expected original start func + standalone trampoline")
        assertTrue(stats.exports.any { it.name == "_initialize" && it.signature == "() -> ()" })

        // Verify the standalone void->void type was appended outside the rec group.
        var standaloneVoidTypes: Set<Int> = emptySet()
        WasmSectionScanner.forEachSection(converted, WasmBinaryFormat.CORE_MODULE, readCustomName = false) { section ->
            if (section.id == 1) {
                val typeInfo = WasmSectionScanner.scanTypeSection(converted, section.payloadStart, section.payloadEnd, strictUnknown = true)
                standaloneVoidTypes = typeInfo.standaloneVoidVoidTypes
            }
        }
        assertEquals(setOf(2), standaloneVoidTypes)

        val verified = ChasmVerifier.verify(converted)
        assertTrue(verified.ok, "errors=${verified.errors}")
        assertEquals(true, verified.initOutcome?.ok)
    }

    @Test
    fun `ensureExportedEmptyFunction handles bare header, tag section, memory-only, and rec-group types`() {
        // 1. Bare 8-byte module header with zero sections.
        val bare = byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00)
        val bareInit = WasmStripper.ensureExportedEmptyFunction(bare)
        val bareStats = WasmBinaryInspector.inspect(bareInit)
        assertEquals(listOf(1, 3, 7, 10), bareStats.sections.map { it.id })
        assertTrue(bareStats.exports.any { it.name == "_initialize" && it.signature == "() -> ()" })
        assertTrue(ChasmVerifier.verify(bareInit).ok)

        // 2. Module with tag (13) and no export (7) — export must be inserted AFTER tag.
        val withTag = module {
            section(1, 1, 0x60, 0, 0)
            section(13, 1, 0x00, 0)
        }
        val tagInit = WasmStripper.ensureExportedEmptyFunction(withTag)
        val tagIds = WasmBinaryInspector.inspect(tagInit).sections.map { it.id }
        assertEquals(listOf(1, 3, 13, 7, 10), tagIds)
        assertTrue(ChasmVerifier.verify(tagInit).ok)

        // 3. Module with only memory section (5).
        val memOnly = module {
            section(5, 1, 0x00, 0)
        }
        val memInit = WasmStripper.ensureExportedEmptyFunction(memOnly)
        assertEquals(listOf(1, 3, 5, 7, 10), WasmBinaryInspector.inspect(memInit).sections.map { it.id })
        assertTrue(ChasmVerifier.verify(memInit).ok)

        // 4. Module with () -> () inside a multi-type rec group (must NOT reuse it; must append standalone type).
        val withRec = module {
            // 1 rec entry containing 2 subtypes: (array i64), (func () -> ())
            section(1, 1, 0x4E, 2, 0x5E, 0x7E, 0x00, 0x60, 0, 0)
            section(3, 1, 1)
            section(7, 1, *name("in_rec"), 0x00, 0)
            section(10, 1, 2, 0x00, 0x0B)
        }
        val recInit = WasmStripper.ensureExportedEmptyFunction(withRec)
        val recVerified = ChasmVerifier.verify(recInit)
        assertTrue(recVerified.ok, "errors=${recVerified.errors}")
        assertTrue(WasmBinaryInspector.inspect(recInit).exports.any { it.name == "_initialize" && it.signature == "() -> ()" })
    }

    @Test
    fun `pruneDeadInitStringTable refuses to prune when start or data segment is potentially live`() {
        fun base(
            exportStart: Boolean = false,
            twoDataSegments: Boolean = false,
            activeData: Boolean = false,
            otherBodyExtra: IntArray = intArrayOf(),
            nonzeroOffset: Boolean = false,
            globalHasOpcode: Boolean = false,
            elementHasOpcode: Boolean = false,
        ): ByteArray = module {
            // Type 0: () -> (), Type 1: array i64
            section(1, 2, 0x60, 0, 0, 0x5E, 0x7E, 0x00)
            // Func 0: other, Func 1: start
            section(3, 2, 0, 0)
            if (activeData) section(5, 1, 0x00, 1)
            if (globalHasOpcode) {
                // Global 0: (ref 1) = array.new_data 1 0 (invalid as const, only testing conservative byte guard)
                section(6, 1, 0x7F, 0x00, 0x41, 0x00, 0xFB, 0x09, 0x0B)
            }
            if (exportStart) {
                section(7, 1, *name("s"), 0x00, 1)
            } else {
                section(7, 1, *name("o"), 0x00, 0)
            }
            section(8, 1)
            if (elementHasOpcode) {
                // Element section (9) containing conservative opcode guard bytes.
                section(9, 1, 0x01, 0x00, 0x01, 0xFB, 0x09)
            }
            section(12, if (twoDataSegments) 2 else 1)
            val otherBody = intArrayOf(0x00) + otherBodyExtra + intArrayOf(0x0B)
            val startBody = intArrayOf(
                0x00,
                0x41, if (nonzeroOffset) 1 else 0,
                0x41, 1,
                0xFB, 0x09, 1, 0,
                0x1A,
                0x0B,
            )
            section(10, 2, otherBody.size, *otherBody, startBody.size, *startBody)
            if (twoDataSegments) {
                section(11, 2, 0x01, 8, *IntArray(8), 0x01, 8, *IntArray(8))
            } else if (activeData) {
                section(11, 1, 0x00, 0x41, 0, 0x0B, 8, *IntArray(8))
            } else {
                section(11, 1, 0x01, 8, *IntArray(8))
            }
        }

        val clean = base()
        assertFalse(clean.contentEquals(WasmStripper.pruneDeadInitStringTable(clean)), "Expected clean dead loader to prune")

        for ([label, wasm] in listOf(
            "exportStart" to base(exportStart = true),
            "twoDataSegments" to base(twoDataSegments = true),
            "activeData" to base(activeData = true),
            "otherArrayNewData" to base(otherBodyExtra = intArrayOf(0x41, 0, 0x41, 1, 0xFB, 0x09, 1, 0, 0x1A)),
            "otherDataDrop" to base(otherBodyExtra = intArrayOf(0xFC, 0x09, 0)),
            "nonzeroOffset" to base(nonzeroOffset = true),
            "globalHasOpcode" to base(globalHasOpcode = true),
            "elementHasOpcode" to base(elementHasOpcode = true),
        )) {
            assertTrue(
                wasm.contentEquals(WasmStripper.pruneDeadInitStringTable(wasm)),
                "Case '$label' must NOT be pruned",
            )
        }
    }

    @Test
    fun `stripCustomSections respects preserveNames and dropExports removes empty section 7`() {
        val wasm = module {
            section(1, 1, 0x60, 0, 0)
            section(3, 1, 0)
            section(7, 1, *name("only"), 0x00, 0)
            section(10, 1, 2, 0x00, 0x0B)
            custom("keep_me", 1, 2, 3)
            custom("drop_me", 4, 5)
        }
        assertTrue(wasm.contentEquals(WasmStripper.stripCustomSections(wasm, keepAllCustom = true)))

        val preserved = WasmStripper.stripCustomSections(wasm, preserveNames = setOf("keep_me"))
        val pStats = WasmBinaryInspector.inspect(preserved)
        assertEquals(listOf("custom:keep_me"), pStats.customSections.map { it.name })

        val noExports = WasmStripper.dropExports(preserved, setOf("only"))
        val neStats = WasmBinaryInspector.inspect(noExports)
        assertTrue(neStats.exports.isEmpty())
        assertFalse(neStats.sections.any { it.id == 7 })
        assertTrue(ChasmVerifier.verify(noExports).ok)
    }

    @Test
    fun `ChasmVerifier handles typed values, traps, mismatches, proc_exit, unbound imports, and memory write clamping`() {
        // Module with i64, f32, f64 identity exports + trap export + host import env.ext()->i32.
        val wasm = module {
            section(
                1, 5,
                0x60, 1, 0x7E, 1, 0x7E, // 0: i64 -> i64
                0x60, 1, 0x7D, 1, 0x7D, // 1: f32 -> f32
                0x60, 1, 0x7C, 1, 0x7C, // 2: f64 -> f64
                0x60, 0, 0, // 3: () -> ()
                0x60, 0, 1, 0x7F, // 4: () -> i32
            )
            section(2, 1, *name("env"), *name("ext"), 0x00, 4)
            section(3, 5, 0, 1, 2, 3, 4)
            section(
                7, 5,
                *name("id64"), 0x00, 1,
                *name("idf32"), 0x00, 2,
                *name("idf64"), 0x00, 3,
                *name("boom"), 0x00, 4,
                *name("call_ext"), 0x00, 5,
            )
            val idBody = intArrayOf(0x00, 0x20, 0x00, 0x0B)
            val boomBody = intArrayOf(0x00, 0x00, 0x0B) // unreachable
            val extBody = intArrayOf(0x00, 0x10, 0x00, 0x0B)
            section(
                10, 5,
                idBody.size, *idBody,
                idBody.size, *idBody,
                idBody.size, *idBody,
                boomBody.size, *boomBody,
                extBody.size, *extBody,
            )
        }

        val ok = ChasmVerifier.verify(
            wasmBytes = wasm,
            autoStubHostImports = false,
            mockI32Returns = mapOf("env.ext" to 99),
            smokeCalls = listOf(
                SmokeCallSpec("id64", wasmArgs = listOf(WasmValue.I64(Long.MIN_VALUE)), expectedValue = WasmValue.I64(Long.MIN_VALUE)),
                SmokeCallSpec("idf32", wasmArgs = listOf(WasmValue.F32(-0.0f)), expectedValue = WasmValue.F32(-0.0f)),
                SmokeCallSpec("idf64", wasmArgs = listOf(WasmValue.F64(Double.NaN)), expectedValue = WasmValue.F64(Double.NaN)),
                SmokeCallSpec("boom", expectTrap = true),
                SmokeCallSpec("call_ext", expectedI32 = 99),
            ),
        )
        assertTrue(ok.ok, "errors=${ok.errors}")
        assertTrue(ok.callOutcomes[3].trappedAsExpected)
        assertNull(ok.callOutcomes[3].error)
        assertTrue(ok.callOutcomes.all { it.ok })

        // Return mismatch must mark SmokeCallOutcome.ok = false (not leave it true).
        val mismatch = ChasmVerifier.verify(
            wasmBytes = wasm,
            mockI32Returns = mapOf("env.ext" to 5),
            smokeCalls = listOf(
                SmokeCallSpec("call_ext", expectedI32 = 6),
                SmokeCallSpec("call_ext", expectTrap = true),
                SmokeCallSpec("idf32", wasmArgs = listOf(WasmValue.F32(-0.0f)), expectedValue = WasmValue.F32(0.0f)),
            ),
        )
        assertFalse(mismatch.ok)
        assertFalse(mismatch.callOutcomes[0].ok)
        assertNotNull(mismatch.callOutcomes[0].error)
        assertFalse(mismatch.callOutcomes[1].ok)
        assertFalse(mismatch.callOutcomes[1].trappedAsExpected)
        assertFalse(mismatch.callOutcomes[2].ok)

        // Unbound import with autoStubHostImports = false fails cleanly.
        val unbound = ChasmVerifier.verify(wasmBytes = wasm, autoStubHostImports = false)
        assertFalse(unbound.ok)
        assertTrue(unbound.errors.any { it.contains("Unbound host import 'env.ext'") })

        // Invalid bytes / invalid body.
        val badMagic = ChasmVerifier.verify(byteArrayOf(1, 2, 3))
        assertFalse(badMagic.decoded)
        assertFalse(badMagic.ok)
        val badBody = module {
            section(1, 1, 0x60, 0, 1, 0x7F)
            section(3, 1, 0)
            section(10, 1, 2, 0x00, 0x0B) // missing i32 result on stack
        }
        val badVal = ChasmVerifier.verify(badBody)
        assertTrue(badVal.decoded)
        assertFalse(badVal.validated)
        assertFalse(badVal.ok)

        // proc_exit(0) ok, proc_exit(3) fails.
        val procExit = module {
            section(1, 1, 0x60, 1, 0x7F, 0)
            section(2, 1, *name("wasi_snapshot_preview1"), *name("proc_exit"), 0x00, 0)
            section(3, 1, 0)
            section(7, 1, *name("exit"), 0x00, 1)
            val body = intArrayOf(0x00, 0x20, 0x00, 0x10, 0x00, 0x0B)
            section(10, 1, body.size, *body)
        }
        val exit0 = ChasmVerifier.verify(procExit, smokeCalls = listOf(SmokeCallSpec("exit", intArgs = listOf(0), expectedI32 = 0)))
        assertTrue(exit0.ok, "errors=${exit0.errors}")
        val exit3 = ChasmVerifier.verify(procExit, smokeCalls = listOf(SmokeCallSpec("exit", intArgs = listOf(3))))
        assertFalse(exit3.ok)
        assertTrue(exit3.errors.any { it.contains("proc_exit(3)") })

        // MockMemoryWrite: clamping by cap, custom ptrParamIndex, returnI32 override, and last-entry repeat.
        val memMod = module {
            // 0: (tag:i32, ptr:i32, cap:i32) -> i32, 1: (cap:i32) -> i32, 2: () -> i32
            section(1, 3, 0x60, 3, 0x7F, 0x7F, 0x7F, 1, 0x7F, 0x60, 1, 0x7F, 1, 0x7F, 0x60, 0, 1, 0x7F)
            section(2, 1, *name("env"), *name("fill"), 0x00, 0)
            section(3, 2, 1, 2)
            section(5, 1, 0x00, 1)
            section(7, 3, *name("memory"), 0x02, 0x00, *name("do_fill"), 0x00, 1, *name("read_word"), 0x00, 2)
            val fillBody = intArrayOf(0x00, 0x41, 0x01, 0x41, 0x00, 0x20, 0x00, 0x10, 0x00, 0x0B)
            val readBody = intArrayOf(0x00, 0x41, 0x00, 0x28, 0x02, 0x00, 0x0B)
            section(10, 2, fillBody.size, *fillBody, readBody.size, *readBody)
        }
        val clampRes = ChasmVerifier.verify(
            wasmBytes = memMod,
            mockMemoryWrites = listOf(
                MockMemoryWrite("env.fill", byteArrayOf(0x11, 0x22, 0x33, 0x44), ptrParamIndex = 1, capParamIndex = 2),
                MockMemoryWrite("env.fill", byteArrayOf(0xAA.toByte(), 0xBB.toByte()), ptrParamIndex = 1, capParamIndex = null, returnI32 = 777),
            ),
            smokeCalls = listOf(
                SmokeCallSpec("do_fill", intArgs = listOf(2), expectedI32 = 2), // clamped to 2 bytes
                SmokeCallSpec("read_word", expectedI32 = 0x0000_2211),
                SmokeCallSpec("do_fill", intArgs = listOf(1), expectedI32 = 777), // capParamIndex=null -> writes both bytes, returns 777
                SmokeCallSpec("read_word", expectedI32 = 0x0000_BBAA),
                SmokeCallSpec("do_fill", intArgs = listOf(1), expectedI32 = 777), // repeats last entry
            ),
        )
        assertTrue(clampRes.ok, "errors=${clampRes.errors}")
    }

    @Test
    fun `WasmBinaryInspector rejects corrupt headers, parses target_features and symbol maps`() {
        assertFailsWith<IllegalArgumentException> { WasmBinaryInspector.inspect(byteArrayOf(0, 1, 2)) }
        assertFailsWith<IllegalArgumentException> { WasmBinaryInspector.inspect(byteArrayOf(0, 0, 0, 0, 1, 0, 0, 0)) }
        assertFailsWith<IllegalArgumentException> { WasmBinaryInspector.inspect(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 2, 0, 0, 0)) }
        assertFailsWith<IllegalArgumentException> {
            WasmBinaryInspector.inspect(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 1, 0, 0, 0, 1, 10, 0))
        }

        val withFeatures = module {
            custom("target_features", 2, '+'.code, 4, 's'.code, 'i'.code, 'm'.code, 'd'.code, '-'.code, 3, 'a'.code, 't'.code, 'o'.code)
        }
        val stats = WasmBinaryInspector.inspect(withFeatures)
        assertTrue("simd" in stats.detectedFeatures())
        assertFalse("ato" in stats.detectedFeatures())

        val symFile = Files.createTempFile("k2wasm-sym", ".sym").toFile()
        try {
            symFile.writeText("\n0:pkg.fn:with:colon\nbadline\nnotanint:foo\n2:\n3: cleanName \n")
            val map = WasmBinaryInspector.parseSymbolMap(symFile)
            assertEquals(mapOf(0 to "pkg.fn:with:colon", 3 to "cleanName"), map)
        } finally {
            symFile.delete()
        }
    }

    @Test
    fun `MiniJson parses escapes and numbers and rejects malformed input`() {
        val tricky = "line1\nline2\t\"quoted\"\\slash\b\u000C\r\u0007café"
        val json = """{"s": ${MiniJson.quote(tricky)}, "u": "\u0041\/", "n": -42, "f": 1.5e2, "b": true, "z": null, "a": [1, {}]}"""
        val parsed = MiniJson.parseObject(json)
        assertEquals(tricky, parsed["s"])
        assertEquals("A/", parsed["u"])
        assertEquals(-42L, parsed["n"])
        assertEquals(150.0, parsed["f"])
        assertEquals(true, parsed["b"])
        assertNull(parsed["z"])
        assertEquals(listOf(1L, emptyMap<String, Any?>()), parsed["a"])

        for (bad in listOf("", "[]", "{}", "{\"a\": 1} trailing", "{\"a\": \"unterminated", "{\"a\": \"\\x\"}", "{\"a\": tru}")) {
            if (bad == "{}") {
                assertEquals(emptyMap(), MiniJson.parseObject(bad))
            } else {
                assertFailsWith<IllegalArgumentException>("Expected failure for: $bad") { MiniJson.parseObject(bad) }
            }
        }
    }

    @Test
    fun `WasmContract relaxedForDebug respects explicit forbiddenImportModules and profile aliases parse`() {
        assertEquals(OptimizationProfile.DEBUG, OptimizationProfile.parse("dev"))
        assertEquals(OptimizationProfile.BALANCED, OptimizationProfile.parse("Os"))
        assertEquals(OptimizationProfile.FAST, OptimizationProfile.parse("O3"))
        assertEquals(OptimizationProfile.TINY, OptimizationProfile.parse("Oz"))
        assertEquals(OptimizationProfile.ULTRA_TINY, OptimizationProfile.parse("ultra_tiny"))
        assertFailsWith<IllegalArgumentException> { OptimizationProfile.parse("turbo") }

        assertEquals(WasmRuntimeTarget.CHASM, WasmRuntimeTarget.parse("chasm-2.5"))
        assertEquals(WasmRuntimeTarget.WASMTIME, WasmRuntimeTarget.parse("wasmtime"))
        assertEquals(WasmRuntimeTarget.PORTABLE_WASM_3, WasmRuntimeTarget.parse("portable"))
        assertEquals(WasmRuntimeTarget.CONSERVATIVE_GC, WasmRuntimeTarget.parse("conservative_gc"))
        assertFailsWith<IllegalArgumentException> { WasmRuntimeTarget.parse("v8") }

        val tiny = ResolvedOptimizationSettings.resolve(OptimizationProfile.TINY, WasmRuntimeTarget.CHASM)
        assertFalse(tiny.trapsNeverHappen, "trapsNeverHappen must be disabled when useTrapsInsteadOfExceptions=true")
        for (profile in OptimizationProfile.entries) {
            val resolved = ResolvedOptimizationSettings.resolve(profile, WasmRuntimeTarget.CHASM)
            assertFalse(resolved.fastMath, "fastMath must default to false for ${profile.cliName}")
            assertFalse("--fast-math" in BinaryenPipeline.wasmOptArgs(resolved))
        }
        val optInFastMath = ResolvedOptimizationSettings.resolve(
            OptimizationProfile.FAST,
            WasmRuntimeTarget.CHASM,
            OptimizationOverrides(fastMath = true),
        )
        assertTrue("--fast-math" in BinaryenPipeline.wasmOptArgs(optInFastMath))

        val noWasi = WasmContract(
            allowedImports = mapOf("env" to setOf("ping")),
            expectedImportSignatures = mapOf("env.ping" to "() -> i32"),
            forbiddenImportModules = setOf("wasi_snapshot_preview1"),
            forbidCustomSections = true,
            maxCompressedBytes = 100,
        )
        val [relaxed, notes] = noWasi.relaxedForDebug()
        assertFalse("wasi_snapshot_preview1" in relaxed.allowedImports)
        assertEquals(mapOf("env.ping" to "() -> i32"), relaxed.expectedImportSignatures)
        assertTrue("forbidCustomSections" in notes)
        assertTrue("maxCompressedBytes" in notes)
        assertEquals(18, WasmContract.SAFE_WASI_PREVIEW1_SIGNATURES.size)
        assertEquals(WasmContract.SAFE_WASI_PREVIEW1_FUNCTIONS, WasmContract.SAFE_WASI_PREVIEW1_SIGNATURES.keys)

        // When WASI is not forbidden, relaxedForDebug also merges SAFE_WASI_PREVIEW1_SIGNATURES
        // without overriding explicit user-pinned signatures.
        val allowWasi = WasmContract(
            allowedImports = mapOf("env" to setOf("ping")),
            expectedImportSignatures = mapOf(
                "env.ping" to "() -> i32",
                "wasi_snapshot_preview1.sched_yield" to "() -> ()",
            ),
        )
        val [relaxedWasi, wasiNotes] = allowWasi.relaxedForDebug()
        assertTrue("safe-wasi-imports (un-DCE'd dev stdlib)" in wasiNotes)
        assertEquals("(i32, i32) -> i32", relaxedWasi.expectedImportSignatures["wasi_snapshot_preview1.random_get"])
        assertEquals("() -> ()", relaxedWasi.expectedImportSignatures["wasi_snapshot_preview1.sched_yield"])
        assertEquals(19, relaxedWasi.expectedImportSignatures.size)
    }

    @Test
    fun `WasmContract verifies expectedImportSignatures on present imports and ignores unused entries`() {
        val wasm = module {
            // Type 0: (i32, i64) -> i32
            section(1, 1, 0x60, 2, 0x7F, 0x7E, 1, 0x7F)
            section(2, 1, *name("host"), *name("emit"), 0x00, 0x00)
        }
        val stats = WasmBinaryInspector.inspect(wasm)

        val okContract = WasmContract(
            allowedImports = mapOf("host" to setOf("emit", "unused")),
            expectedImportSignatures = mapOf(
                "host.emit" to "(i32, i64) -> i32",
                "host.unused" to "() -> ()",
            ),
        )
        assertEquals(emptyList(), okContract.evaluate(stats))

        val badContract = WasmContract(
            allowedImports = mapOf("host" to setOf("emit")),
            expectedImportSignatures = mapOf("host.emit" to "(i32, i32) -> i32"),
        )
        val violations = badContract.evaluate(stats)
        assertEquals(1, violations.size, "violations=$violations")
        assertTrue(violations.single().contains("host.emit"))
        assertTrue(violations.single().contains("(i32, i64) -> i32"))
        assertTrue(violations.single().contains("(i32, i32) -> i32"))
    }

    @Test
    fun `ChasmVerifier records outbound host calls, captures memory slices, and enforces expectations`() {
        // Imports:
        //   0: env.write(ptr: i32, len: i32) -> i32
        //   1: env.notify(a: i32, b: i64, c: f32, d: f64) -> ()
        // Exports:
        //   memory (1 page)
        //   send(flag: i32) -> i32:
        //     stores 0xDEADBEEF (BE bytes DE AD BE EF) at mem[16..19] and calls env.write(16, 4)
        //     if flag != 0, calls env.notify(7, 99L, 1.5f, -2.5)
        //     returns flag
        val wasm = module {
            section(
                1,
                3,
                0x60, 2, 0x7F, 0x7F, 1, 0x7F, // type 0: (i32, i32) -> i32
                0x60, 4, 0x7F, 0x7E, 0x7D, 0x7C, 0, // type 1: (i32, i64, f32, f64) -> ()
                0x60, 1, 0x7F, 1, 0x7F, // type 2: (i32) -> i32
            )
            section(
                2,
                2,
                *name("env"), *name("write"), 0x00, 0x00,
                *name("env"), *name("notify"), 0x00, 0x01,
            )
            section(3, 1, 2)
            section(5, 1, 0x00, 1)
            section(7, 2, *name("memory"), 0x02, 0x00, *name("send"), 0x00, 0x02)
            val body = intArrayOf(
                0x00, // 0 locals
                0x41, 16, 0x41, 0x2A, 0x3A, 0x00, 0x00, // [16] = 0x2A
                0x41, 17, 0x41, 0x10, 0x3A, 0x00, 0x00, // [17] = 0x10
                0x41, 18, 0x41, 0x7F, 0x3A, 0x00, 0x00, // [18] = 0xFF (sleb128 0x7F == -1)
                0x41, 16, 0x41, 3, 0x10, 0x00, 0x1A, // call env.write(16, 3); drop
                // Overwrite [16] afterward to prove snapshot happens at call time, not after export returns.
                0x41, 16, 0x41, 0x00, 0x3A, 0x00, 0x00,
                0x20, 0x00, 0x04, 0x40, // if (flag != 0)
                0x41, 7, // i32 7
                0x42, 0xE3, 0x00, // i64 99 (sleb128: 0x63 -> 0xE3 0x00 signed positive)
                0x43, 0x00, 0x00, 0xC0, 0x3F, // f32 1.5f
                0x44, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x04, 0xC0, // f64 -2.5
                0x10, 0x01, // call env.notify
                0x0B, // end if
                0x20, 0x00, // return flag
                0x0B,
            )
            section(10, 1, body.size, *body)
        }

        val ok = ChasmVerifier.verify(
            wasmBytes = wasm,
            smokeCalls = listOf(
                SmokeCallSpec(
                    exportName = "send",
                    intArgs = listOf(0),
                    expectedI32 = 0,
                    expectedHostCalls = listOf(
                        ExpectedHostCall("env.write", expectedCount = 1, ptrParamIndex = 0, lenParamIndex = 1, expectedBytes = byteArrayOf(0x2A, 0x10, 0xFF.toByte())),
                        ExpectedHostCall("env.notify", expectedCount = 0),
                    ),
                ),
                SmokeCallSpec(
                    exportName = "send",
                    intArgs = listOf(1),
                    expectedI32 = 1,
                    expectedHostCalls = listOf(
                        ExpectedHostCall(
                            qualifiedImportName = "env.notify",
                            expectedArgs = listOf(WasmValue.I32(7), WasmValue.I64(99L), WasmValue.F32(1.5f), WasmValue.F64(-2.5)),
                            expectedCount = 1,
                        ),
                    ),
                ),
            ),
            expectedHostCalls = listOf(
                ExpectedHostCall("env.write", expectedCount = 2),
                ExpectedHostCall("env.notify"),
            ),
        )
        assertTrue(ok.ok, "errors=${ok.errors}")
        assertEquals(3, ok.recordedCalls.size)
        assertEquals(1, ok.callOutcomes[0].recordedCalls.size)
        assertEquals(2, ok.callOutcomes[1].recordedCalls.size)

        val badBytes = ChasmVerifier.verify(
            wasmBytes = wasm,
            smokeCalls = listOf(
                SmokeCallSpec(
                    exportName = "send",
                    intArgs = listOf(0),
                    expectedHostCalls = listOf(
                        ExpectedHostCall("env.write", ptrParamIndex = 0, lenParamIndex = 1, expectedBytes = byteArrayOf(0x00, 0x10, 0xFF.toByte())),
                    ),
                ),
            ),
        )
        assertFalse(badBytes.ok)
        assertFalse(badBytes.callOutcomes.single().ok)
        assertTrue(badBytes.errors.single().contains("0x2a10ff"), "errors=${badBytes.errors}")

        val unexpectedCall = ChasmVerifier.verify(
            wasmBytes = wasm,
            smokeCalls = listOf(
                SmokeCallSpec(
                    exportName = "send",
                    intArgs = listOf(1),
                    expectedHostCalls = listOf(ExpectedHostCall("env.notify", expectedCount = 0)),
                ),
            ),
        )
        assertFalse(unexpectedCall.ok)
        assertFalse(unexpectedCall.callOutcomes.single().ok)
        assertTrue(unexpectedCall.errors.single().contains("expected env.notify(*) 0 time(s), observed 1"))
    }

    @Test
    fun `ChasmVerifier supports per-argument wildcards and rejects negative or non-i32 stub parameter indices`() {
        assertFailsWith<IllegalArgumentException> { ExpectedHostCall("env.x", ptrParamIndex = -1, lenParamIndex = 0) }
        assertFailsWith<IllegalArgumentException> { ExpectedHostCall("env.x", ptrParamIndex = 0, lenParamIndex = -2) }
        assertFailsWith<IllegalArgumentException> { HostCallMemoryCapture("env.x", ptrParamIndex = -1, lenParamIndex = 0) }
        assertFailsWith<IllegalArgumentException> { HostCallMemoryCapture("env.x", ptrParamIndex = 0, lenParamIndex = -1) }
        assertFailsWith<IllegalArgumentException> { MockMemoryWrite("env.x", byteArrayOf(1), ptrParamIndex = -1) }
        assertFailsWith<IllegalArgumentException> { MockMemoryWrite("env.x", byteArrayOf(1), ptrParamIndex = 0, capParamIndex = -1) }

        // env.chat(entityId: i32, ptr: i32, len: i32) -> ()
        val chatMod = module {
            section(
                1,
                2,
                0x60, 3, 0x7F, 0x7F, 0x7F, 0, // 0: (i32, i32, i32) -> ()
                0x60, 0, 0, // 1: () -> ()
            )
            section(2, 1, *name("env"), *name("chat"), 0x00, 0)
            section(3, 1, 1)
            section(5, 1, 0x00, 1)
            section(7, 2, *name("memory"), 0x02, 0x00, *name("say"), 0x00, 1)
            val body = intArrayOf(
                0x00,
                0x41, 8, 0x41, 0xE8, 0x00, 0x3A, 0x00, 0x00, // 'h' (0x68 in sleb128)
                0x41, 9, 0x41, 0xE9, 0x00, 0x3A, 0x00, 0x00, // 'i' (0x69 in sleb128)
                0x41, 42, 0x41, 8, 0x41, 2, 0x10, 0x00, // env.chat(42, 8, 2)
                0x0B,
            )
            section(10, 1, body.size, *body)
        }
        val wildcardOk = ChasmVerifier.verify(
            wasmBytes = chatMod,
            smokeCalls = listOf(
                SmokeCallSpec(
                    exportName = "say",
                    expectedHostCalls = listOf(
                        ExpectedHostCall(
                            qualifiedImportName = "env.chat",
                            expectedArgs = listOf(WasmValue.I32(42), null, null),
                            expectedCount = 1,
                            ptrParamIndex = 1,
                            lenParamIndex = 2,
                            expectedBytes = byteArrayOf(0x68, 0x69),
                        ),
                    ),
                ),
            ),
        )
        assertTrue(wildcardOk.ok, "errors=${wildcardOk.errors}")

        val wildcardWrongEntity = ChasmVerifier.verify(
            wasmBytes = chatMod,
            smokeCalls = listOf(
                SmokeCallSpec(
                    exportName = "say",
                    expectedHostCalls = listOf(
                        ExpectedHostCall(
                            qualifiedImportName = "env.chat",
                            expectedArgs = listOf(WasmValue.I32(99), null, null),
                            expectedCount = 1,
                        ),
                    ),
                ),
            ),
        )
        assertFalse(wildcardWrongEntity.ok)
        assertTrue(wildcardWrongEntity.errors.single().contains("env.chat(99, _, _)"), "${wildcardWrongEntity.errors}")

        val wildcardWrongArity = ChasmVerifier.verify(
            wasmBytes = chatMod,
            smokeCalls = listOf(
                SmokeCallSpec(
                    exportName = "say",
                    expectedHostCalls = listOf(
                        ExpectedHostCall(
                            qualifiedImportName = "env.chat",
                            expectedArgs = listOf(WasmValue.I32(42), null),
                            expectedCount = 1,
                        ),
                    ),
                ),
            ),
        )
        assertFalse(wildcardWrongArity.ok)

        // Mismatched WASI import signature is rejected before instantiation instead of crashing readI32.
        val badWasi = module {
            section(1, 1, 0x60, 1, 0x7F, 1, 0x7F) // (i32) -> i32 (wrong for clock_time_get)
            section(2, 1, *name("wasi_snapshot_preview1"), *name("clock_time_get"), 0x00, 0)
        }
        val badWasiRes = ChasmVerifier.verify(badWasi)
        assertFalse(badWasiRes.ok)
        assertFalse(badWasiRes.instantiated)
        assertTrue(
            badWasiRes.errors.single().contains("wasi_snapshot_preview1.clock_time_get") &&
                badWasiRes.errors.single().contains("(i32) -> i32") &&
                badWasiRes.errors.single().contains("(i32, i64, i32) -> i32"),
            "${badWasiRes.errors}",
        )

        // Non-i32 parameter index in memory capture and MockMemoryWrite is rejected before instantiation.
        val nonI32Import = module {
            section(1, 1, 0x60, 2, 0x7E, 0x7F, 1, 0x7F) // (i64, i32) -> i32
            section(2, 1, *name("env"), *name("rw"), 0x00, 0)
        }
        val badCapture = ChasmVerifier.verify(
            wasmBytes = nonI32Import,
            memoryCaptures = listOf(HostCallMemoryCapture("env.rw", ptrParamIndex = 0, lenParamIndex = 1)),
        )
        assertFalse(badCapture.ok)
        assertFalse(badCapture.instantiated)
        assertTrue(badCapture.errors.single().contains("Memory capture for import 'env.rw'"), "${badCapture.errors}")

        val badWritePtr = ChasmVerifier.verify(
            wasmBytes = nonI32Import,
            mockMemoryWrites = listOf(MockMemoryWrite("env.rw", byteArrayOf(1), ptrParamIndex = 0, capParamIndex = 1)),
        )
        assertFalse(badWritePtr.ok)
        assertFalse(badWritePtr.instantiated)
        assertTrue(badWritePtr.errors.single().contains("i32 ptrParamIndex 0"), "${badWritePtr.errors}")

        val badWriteCap = ChasmVerifier.verify(
            wasmBytes = nonI32Import,
            mockMemoryWrites = listOf(MockMemoryWrite("env.rw", byteArrayOf(1), ptrParamIndex = 1, capParamIndex = 5)),
        )
        assertFalse(badWriteCap.ok)
        assertFalse(badWriteCap.instantiated)
        assertTrue(badWriteCap.errors.single().contains("i32 capParamIndex 5"), "${badWriteCap.errors}")
    }

    @Test
    fun `WASMTIME disables stack-switching by default and supports per-proposal overrides and wildcard custom sections`() {
        assertEquals(WasmRuntimeTarget.WASMTIME, WasmRuntimeTarget.parse("wasmtime-50"))
        assertFalse(WasmRuntimeTarget.WASMTIME.supportsStackSwitching)

        val defaultWt = ResolvedOptimizationSettings.resolve(OptimizationProfile.BALANCED, WasmRuntimeTarget.WASMTIME)
        assertFalse(defaultWt.enableStackSwitching)
        assertTrue(defaultWt.enableSimd)
        assertTrue("-Xwasm-use-stack-switching-proposal=false" in BinaryenPipeline.kotlinLinkCompilerArgs(defaultWt))
        assertFalse("--enable-stack-switching" in BinaryenPipeline.wasmOptArgs(defaultWt))
        assertTrue("--enable-simd" in BinaryenPipeline.wasmOptArgs(defaultWt))
        assertTrue("stack-switching" in defaultWt.forbiddenFeatureNames())
        assertFalse("simd" in defaultWt.forbiddenFeatureNames())

        val overridden = ResolvedOptimizationSettings.resolve(
            profile = OptimizationProfile.TINY,
            runtimeTarget = WasmRuntimeTarget.WASMTIME,
            overrides = OptimizationOverrides(
                enableStackSwitching = true,
                enableSimd = false,
                preserveCustomSections = setOf("component-type:*", "producers"),
            ),
        )
        assertFalse("-Xwasm-use-stack-switching-proposal=false" in BinaryenPipeline.kotlinLinkCompilerArgs(overridden))
        assertTrue("--enable-stack-switching" in BinaryenPipeline.wasmOptArgs(overridden))
        assertFalse("--enable-simd" in BinaryenPipeline.wasmOptArgs(overridden))
        assertTrue("--strip-debug" in BinaryenPipeline.wasmOptArgs(overridden))
        assertFalse("--strip-producers" in BinaryenPipeline.wasmOptArgs(overridden))
        assertFalse("stack-switching" in overridden.forbiddenFeatureNames())
        assertTrue("simd" in overridden.forbiddenFeatureNames())
        assertTrue("relaxed-simd" in overridden.forbiddenFeatureNames())

        // Trailing-* prefix preservation in WasmStripper and WasmContract.
        val withComponentType = module {
            custom("component-type:demo:addon@0.1.0", 1, 2)
            custom("component-type:extra", 3)
            custom("producers", 4)
            custom("drop_me", 5)
        }
        val stripped = WasmStripper.stripCustomSections(withComponentType, preserveNames = setOf("component-type:*"))
        val stats = WasmBinaryInspector.inspect(stripped)
        assertEquals(
            listOf("custom:component-type:demo:addon@0.1.0", "custom:component-type:extra"),
            stats.customSections.map { it.name },
        )
        val allowPrefix = WasmContract(forbidCustomSections = true, allowedCustomSections = setOf("component-type:*"))
        assertEquals(emptyList(), allowPrefix.evaluate(stats))
        val rejectOther = WasmContract(forbidCustomSections = true, allowedCustomSections = setOf("other:*"))
        assertEquals(2, rejectOther.evaluate(stats).size)
    }

    @Test
    fun `WasmBinaryInspector detects and inspects Component Model binaries and ComponentPipeline builds wasm-tools args`() {
        val core = module {
            section(1, 1, 0x60, 0, 0)
            section(2, 1, *name("wasi_snapshot_preview1"), *name("random_get"), 0x00, 0)
            section(3, 1, 0)
            section(8, 0)
            section(10, 1, 2, 0x00, 0x0B)
        }
        assertEquals(WasmBinaryFormat.CORE_MODULE, WasmBinaryInspector.detectFormat(core))

        val component = ByteArrayOutputStream().apply {
            // \0asm, version=0x0d (13), layer=0x01
            write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x0D, 0x00, 0x01, 0x00))
            // section 1: core:module (payload: 8-byte bare header)
            write(1); write(8); write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
            // section 2: core:instance (dummy 1-byte payload)
            write(2); write(1); write(0)
            // section 0: custom:producers
            val nm = "producers".encodeToByteArray()
            write(0); write(1 + nm.size + 1); write(nm.size); write(nm); write(0)
        }.toByteArray()

        assertEquals(WasmBinaryFormat.COMPONENT, WasmBinaryInspector.detectFormat(component))
        val coreErr = assertFailsWith<IllegalArgumentException> { WasmBinaryInspector.inspect(component) }
        assertTrue(coreErr.message.orEmpty().contains("WebAssembly Component"), coreErr.message)
        assertFailsWith<IllegalArgumentException> { WasmBinaryInspector.inspectComponent(core) }

        val compStats = WasmBinaryInspector.inspectComponent(component)
        assertEquals(WasmBinaryInspector.COMPONENT_VERSION, compStats.version)
        assertEquals(WasmBinaryInspector.COMPONENT_LAYER, compStats.layer)
        assertEquals(component.size, compStats.rawBytes)
        assertEquals(1, compStats.coreModuleCount)
        assertEquals(1, compStats.coreInstanceCount)
        assertEquals(0, compStats.componentCount)
        assertEquals(listOf("core:module", "core:instance", "custom:producers"), compStats.sections.map { it.name })

        assertEquals(
            listOf("component", "embed", "--world", "addon", "--encoding", "utf16", "--features=a,b", "--extra", "wit", "in.wasm", "-o", "out.wasm"),
            ComponentPipeline.embedArgs("wit", "in.wasm", "out.wasm", world = "addon", encoding = "UTF16", witFeatures = listOf("a", "b"), extraArgs = listOf("--extra")),
        )
        assertFailsWith<IllegalArgumentException> { ComponentPipeline.embedArgs("wit", "in.wasm", "out.wasm", encoding = "latin1") }
        assertEquals(
            listOf("component", "new", "--adapt", "wasi_snapshot_preview1=p1.wasm", "--adapt", "bare.wasm", "in.wasm", "-o", "out.wasm"),
            ComponentPipeline.newArgs("in.wasm", "out.wasm", adapters = listOf("wasi_snapshot_preview1" to "p1.wasm", null to "bare.wasm")),
        )
        val tinySettings = ResolvedOptimizationSettings.resolve(OptimizationProfile.TINY, WasmRuntimeTarget.WASMTIME)
        assertEquals(listOf("component-model", "gc", "tail-call", "simd"), ComponentPipeline.defaultValidateFeatures(tinySettings))
        val balancedSettings = ResolvedOptimizationSettings.resolve(OptimizationProfile.BALANCED, WasmRuntimeTarget.CHASM)
        assertEquals(listOf("component-model", "gc", "exceptions", "tail-call"), ComponentPipeline.defaultValidateFeatures(balancedSettings))
        assertEquals(listOf("validate", "--features=component-model,gc", "c.wasm"), ComponentPipeline.validateArgs("c.wasm", listOf("component-model", "gc")))

        val hints = ComponentPipeline.failureHints(WasmBinaryInspector.inspect(core), hasWitInput = false, adapterModuleNames = emptyList())
        assertEquals(4, hints.size, "hints=$hints")

        // SizeReport suppresses the cabi_realloc hint when componentMode = true.
        val withRealloc = module {
            section(1, 1, 0x60, 0, 0)
            section(3, 1, 0)
            section(7, 1, *name("cabi_realloc"), 0x00, 0)
            section(10, 1, 2, 0x00, 0x0B)
        }
        val reallocStats = WasmBinaryInspector.inspect(withRealloc)
        assertTrue(SizeReport.analyzeHints(reallocStats, "tiny", componentMode = false).any { it.contains("cabi_realloc") })
        assertFalse(SizeReport.analyzeHints(reallocStats, "tiny", componentMode = true).any { it.contains("cabi_realloc") })

        assertNull(ComponentPipeline.findExecutable("definitely-not-a-real-wasm-tools-binary-xyz"))
    }
}
