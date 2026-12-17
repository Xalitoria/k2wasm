package com.xalitoria.k2wasm.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WasmRobustnessAndExtensibilityTest {
    private fun module(block: Builder.() -> Unit): ByteArray = Builder().apply(block).build()

    private class Builder {
        private val out = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        }

        fun section(id: Int, vararg body: Int) {
            out.write(id)
            writeUleb(body.size)
            for (b in body) out.write(b and 0xFF)
        }

        fun raw(vararg bytes: Int) {
            for (b in bytes) out.write(b and 0xFF)
        }

        fun name(s: String): IntArray {
            val encoded = s.encodeToByteArray()
            return intArrayOf(encoded.size) + encoded.map { it.toInt() and 0xFF }
        }

        fun build(): ByteArray = out.toByteArray()

        private fun writeUleb(value: Int) {
            var rem = value
            do {
                var b = rem and 0x7F
                rem = rem ushr 7
                if (rem != 0) b = b or 0x80
                out.write(b)
            } while (rem != 0)
        }
    }

    @Test
    fun `rejects malicious 14-byte infinite-loop LEB128 and malformed framing across all entry points`() {
        // Section 8 (start) with payload length 0xFFFF_FFFA (-6 as signed 32-bit int): previously caused infinite loop.
        val infiniteLoop = byteArrayOf(
            0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00,
            0x08, 0xFA.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x0F,
        )
        assertFailsWith<MalformedWasmException> { WasmBinaryInspector.inspect(infiniteLoop) }
        assertFailsWith<MalformedWasmException> { WasmStripper.stripCustomSections(infiniteLoop) }
        assertFailsWith<MalformedWasmException> { WasmStripper.dropExports(infiniteLoop, setOf("x")) }
        assertFailsWith<MalformedWasmException> { WasmStripper.convertStartToInitialize(infiniteLoop) }
        assertFailsWith<MalformedWasmException> { WasmStripper.ensureExportedEmptyFunction(infiniteLoop) }
        assertFailsWith<MalformedWasmException> { WasmStripper.pruneDeadInitStringTable(infiniteLoop) }

        // 5th-byte overflow ULEB32 (0x80 * 4 + 0x10).
        val overflowUleb = byteArrayOf(
            0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00,
            0x01, 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x10,
        )
        assertFailsWith<MalformedWasmException> { WasmBinaryInspector.inspect(overflowUleb) }

        // Huge ArrayList count (0x7FFF_FFFF) inside export section must throw MalformedWasmException, not OOM/spin.
        val hugeCount = module {
            section(7, 0xFF, 0xFF, 0xFF, 0xFF, 0x07)
        }
        assertFailsWith<MalformedWasmException> { WasmStripper.dropExports(hugeCount, setOf("x")) }
        assertFailsWith<MalformedWasmException> { WasmBinaryInspector.inspect(hugeCount) }
        val hugeVerify = ChasmVerifier.verify(hugeCount)
        assertFalse(hugeVerify.ok)
        assertFalse(hugeVerify.decoded)

        // Huge param/result count in type section must throw MalformedWasmException, not spin.
        val hugeTypeCount = module {
            section(1, 1, 0x60, 0xFF, 0xFF, 0xFF, 0xFF, 0x07)
        }
        assertFailsWith<MalformedWasmException> { WasmStripper.ensureExportedEmptyFunction(hugeTypeCount) }

        // Truncated UTF-8 export name.
        val truncatedName = module {
            section(7, 1, 10, 'a'.code, 'b'.code)
        }
        assertFailsWith<MalformedWasmException> { WasmStripper.dropExports(truncatedName, setOf("ab")) }

        // Component Model binary passed to WasmStripper must be rejected.
        val component = byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x0D, 0x00, 0x01, 0x00)
        assertFailsWith<MalformedWasmException> { WasmStripper.stripCustomSections(component) }
        assertFailsWith<MalformedWasmException> { WasmStripper.dropExports(component, setOf("a")) }
    }

    @Test
    fun `records decodeError with raw fallback imports and fails WasmContract instead of passing vacuously`() {
        // Valid import section (env.evil) + invalid type form 0x7F inside type section causes Chasm decode failure.
        val undecodable = module {
            section(1, 1, 0x7F)
            section(2, 1, *name("env"), *name("evil"), 0x00, 0x00)
            section(7, 1, *name("run"), 0x00, 0x00)
        }
        val stats = WasmBinaryInspector.inspect(undecodable)
        assertNotNull(stats.decodeError, "Expected Chasm decodeError to be captured")
        assertTrue(stats.imports.any { it.qualifiedName == "env.evil" }, "imports=${stats.imports}")
        assertTrue(stats.exports.any { it.name == "run" }, "exports=${stats.exports}")

        val violations = WasmContract().evaluate(stats)
        assertTrue(violations.any { it.contains("decode", ignoreCase = true) }, "violations=$violations")
    }

    @Test
    fun `detects opcode-level simd relaxed-simd tail-call and imported memory64 shared without target_features`() {
        // 1. SIMD v128.const (0xFD 0x0C + 16 bytes) + drop (0x1A).
        val simdBytes = module {
            section(1, 1, 0x60, 0, 0)
            section(3, 1, 0)
            section(10, 1, 21, 0, 0xFD, 0x0C, *IntArray(16) { 0 }, 0x1A, 0x0B)
        }
        val simdStats = WasmBinaryInspector.inspect(simdBytes)
        assertTrue("simd" in simdStats.codeFeatures, "codeFeatures=${simdStats.codeFeatures}")
        assertTrue(WasmContract(forbiddenFeatures = setOf("simd128")).evaluate(simdStats).isNotEmpty())

        // 2. Relaxed-SIMD i8x16.relaxed_swizzle (0xFD 0x80 0x02 = opcode 0x100) after unreachable.
        val relaxedBytes = module {
            section(1, 1, 0x60, 0, 0)
            section(3, 1, 0)
            section(10, 1, 6, 0, 0x00, 0xFD, 0x80, 0x02, 0x0B)
        }
        val relaxedStats = WasmBinaryInspector.inspect(relaxedBytes)
        assertTrue("relaxed-simd" in relaxedStats.codeFeatures, "codeFeatures=${relaxedStats.codeFeatures}")

        // 3. Tail-call return_call 0 (0x12 0x00).
        val tailBytes = module {
            section(1, 1, 0x60, 0, 0)
            section(3, 1, 0)
            section(10, 1, 4, 0, 0x12, 0x00, 0x0B)
        }
        val tailStats = WasmBinaryInspector.inspect(tailBytes)
        assertTrue("tail-call" in tailStats.codeFeatures, "codeFeatures=${tailStats.codeFeatures}")

        // 4. Imported memory64 + shared (flags = 0x07: hasMax | shared | memory64, min=1, max=2).
        val mem64Shared = module {
            section(2, 1, *name("env"), *name("mem"), 0x02, 0x07, 1, 2)
        }
        val memStats = WasmBinaryInspector.inspect(mem64Shared)
        assertTrue(memStats.memories.any { it.imported && it.isMemory64 && it.isShared }, "memories=${memStats.memories}")
        assertTrue("memory64" in memStats.detectedFeatures(), "features=${memStats.detectedFeatures()}")
        assertTrue("threads" in memStats.detectedFeatures(), "features=${memStats.detectedFeatures()}")

        // 4b. Unreferenced struct with v128 field (Kotlin/Wasm rec-group brand struct) does not trigger simd,
        //     whereas referencing it via struct.new_default DOES trigger simd.
        val unusedBrandStruct = module {
            section(1, 1, 0x5F, 1, 0x7B, 0x00) // (type (struct (field v128)))
        }
        assertFalse("simd" in WasmBinaryInspector.inspect(unusedBrandStruct).detectedFeatures())

        val usedSimdStruct = module {
            section(
                1,
                2,
                0x5F, 1, 0x7B, 0x00, // type 0: (struct (field v128))
                0x60, 0, 0, // type 1: () -> ()
            )
            section(3, 1, 1)
            // struct.new_default 0 (0xFB 0x01 0x00), drop (0x1A), end (0x0B)
            section(10, 1, 6, 0, 0xFB, 0x01, 0x00, 0x1A, 0x0B)
        }
        assertTrue("simd" in WasmBinaryInspector.inspect(usedSimdStruct).detectedFeatures())

        // 5. Unknown feature name rejected by WasmContract.
        assertFailsWith<IllegalArgumentException> {
            WasmContract(forbiddenFeatures = setOf("not-a-real-wasm-feature"))
        }

        // 6. enableTailCalls = false symmetrically adds "tail-call" to forbiddenFeatureNames().
        val settings = ResolvedOptimizationSettings.resolve(
            OptimizationProfile.DEBUG,
            WasmRuntimeTarget.CHASM,
            OptimizationOverrides(enableTailCalls = false),
        )
        assertTrue("tail-call" in settings.forbiddenFeatureNames())
    }

    @Test
    fun `enforces optimization settings invariants custom specs and customBinaryenArgs`() {
        val balanced = ResolvedOptimizationSettings.resolve(OptimizationProfile.BALANCED, WasmRuntimeTarget.CHASM)
        assertTrue(balanced.effectiveTrapsNeverHappen)
        val copied = balanced.copy(useTrapsInsteadOfExceptions = true)
        assertFalse(copied.effectiveTrapsNeverHappen, "copy(useTrapsInsteadOfExceptions=true) must disable trapsNeverHappen")

        val explicit = ResolvedOptimizationSettings.resolve(
            OptimizationProfile.TINY,
            WasmRuntimeTarget.CHASM,
            OptimizationOverrides(trapsNeverHappen = true),
        )
        assertTrue(explicit.effectiveTrapsNeverHappen)

        val ultraNoConverge = ResolvedOptimizationSettings.resolve(
            OptimizationProfile.ULTRA_TINY,
            WasmRuntimeTarget.CHASM,
            OptimizationOverrides(converge = false),
        )
        assertFalse("--converge" in BinaryenPipeline.wasmOptArgs(ultraNoConverge))

        val tinyConverge = ResolvedOptimizationSettings.resolve(
            OptimizationProfile.TINY,
            WasmRuntimeTarget.CHASM,
            OptimizationOverrides(converge = true),
        )
        assertTrue("--converge" in BinaryenPipeline.wasmOptArgs(tinyConverge))

        val customArgs = ResolvedOptimizationSettings.resolve(
            OptimizationProfile.TINY,
            WasmRuntimeTarget.CHASM,
            OptimizationOverrides(customBinaryenArgs = listOf("-O2", "--strip-debug")),
        )
        assertEquals(listOf("-O2", "--strip-debug"), BinaryenPipeline.wasmOptArgs(customArgs))

        val customTarget = WasmTargetSpec(
            cliName = "tiny-mvp",
            supportsTailCall = false,
            supportsExceptionHandling = false,
            supportsStackSwitching = false,
            supportsSimd = false,
            supportsMemory64 = false,
            supportsThreads = false,
            supportsMultiValue = false,
            supportsGc = false,
        )
        val customProfile = OptimizationProfile.TINY.toSpec().copy(cliName = "custom-tiny")
        val resolved = ResolvedOptimizationSettings.resolve(customProfile, customTarget)
        assertTrue("gc" in resolved.forbiddenFeatureNames())
        assertTrue("multivalue" in resolved.forbiddenFeatureNames())
        assertNull(resolved.profile)
        assertNull(resolved.runtimeTarget)
        assertFalse(resolved.enableTailCalls)

        val strictMvp = customTarget.copy(
            supportsReferenceTypes = false,
            supportsNontrappingFloatToInt = false,
            supportsSignExt = false,
            supportsMutableGlobals = false,
        )
        val mvpForbidden = strictMvp.forbiddenFeatureNames()
        for (f in listOf("reference-types", "function-references", "nontrapping-fptoint", "sign-ext", "mutable-globals")) {
            assertTrue(f in mvpForbidden, "Expected $f in $mvpForbidden")
        }

        // Independent WasmTargetSpec flags: function-references, multi-memory, extended-const.
        val subsetTarget = customTarget.copy(
            supportsReferenceTypes = true,
            supportsFunctionReferences = false,
            supportsMultiMemory = false,
            supportsExtendedConst = false,
        )
        val subsetForbidden = subsetTarget.forbiddenFeatureNames()
        assertFalse("reference-types" in subsetForbidden, "$subsetForbidden")
        assertTrue("function-references" in subsetForbidden, "$subsetForbidden")
        assertTrue("multi-memory" in subsetForbidden, "$subsetForbidden")
        assertTrue("extended-const" in subsetForbidden, "$subsetForbidden")
        val subsetArgs = BinaryenPipeline.targetFeatureArgs(ResolvedOptimizationSettings.resolve(customProfile, subsetTarget))
        assertFalse("--enable-multimemory" in subsetArgs, "$subsetArgs")
        assertFalse("--enable-extended-const" in subsetArgs, "$subsetArgs")
        val defaultArgs = BinaryenPipeline.targetFeatureArgs(
            ResolvedOptimizationSettings.resolve(OptimizationProfile.TINY, WasmRuntimeTarget.CHASM),
        )
        assertTrue("--enable-multimemory" in defaultArgs, "$defaultArgs")
        assertTrue("--enable-extended-const" in defaultArgs, "$defaultArgs")
        assertFalse("--enable-typed-function-references" in defaultArgs, "$defaultArgs")

        // Contradictory supportsGc = true with disabled reference-types or function-references fails fast.
        val gcFuncRefMismatch = assertFailsWith<IllegalArgumentException> {
            WasmRuntimeTarget.WASMTIME.toSpec().copy(supportsFunctionReferences = false)
        }
        assertTrue(gcFuncRefMismatch.message.orEmpty().contains("supportsGc = false"), "${gcFuncRefMismatch.message}")
        val gcRefTypesMismatch = assertFailsWith<IllegalArgumentException> {
            WasmRuntimeTarget.WASMTIME.toSpec().copy(supportsReferenceTypes = false)
        }
        assertTrue(gcRefTypesMismatch.message.orEmpty().contains("supportsGc = false"), "${gcRefTypesMismatch.message}")

        // Built-in Wasm 3.0 presets keep multi-memory/extended-const enabled; conservative-gc disables both.
        for (preset in listOf(WasmRuntimeTarget.CHASM, WasmRuntimeTarget.WASMTIME, WasmRuntimeTarget.PORTABLE_WASM_3)) {
            assertTrue(preset.toSpec().supportsMultiMemory && preset.toSpec().supportsExtendedConst, "$preset")
        }
        val conservativeSpec = WasmRuntimeTarget.CONSERVATIVE_GC.toSpec()
        assertFalse(conservativeSpec.supportsMultiMemory)
        assertFalse(conservativeSpec.supportsExtendedConst)
        assertTrue("multi-memory" in conservativeSpec.forbiddenFeatureNames())
        assertTrue("extended-const" in conservativeSpec.forbiddenFeatureNames())
        val conservativeArgs = BinaryenPipeline.targetFeatureArgs(
            ResolvedOptimizationSettings.resolve(OptimizationProfile.TINY, WasmRuntimeTarget.CONSERVATIVE_GC),
        )
        assertFalse("--enable-multimemory" in conservativeArgs, "$conservativeArgs")
        assertFalse("--enable-extended-const" in conservativeArgs, "$conservativeArgs")
    }

    @Test
    fun `checks WasmContract missing ABI metadata deduplication and custom rules`() {
        val wasm = module {
            section(1, 1, 0x60, 0, 0)
            section(2, 1, *name("env"), *name("secret"), 0x00, 0x00)
        }
        val stats = WasmBinaryInspector.inspect(wasm)
        val contract = WasmContract(
            requireDocumentedCapabilities = true,
            requiredExports = mapOf("missing" to WasmEntityKind.FUNCTION),
            requiredExportSignatures = mapOf("missing" to "() -> ()"),
            customRules = listOf(
                WasmContractRule { ctx ->
                    listOf(ContractViolation("CUSTOM_WARN", "seen ${ctx.stats.rawBytes}", ContractViolationSeverity.WARNING))
                },
            ),
        )
        val detailed = contract.evaluateDetailed(stats, capabilityAudit = null)
        assertTrue(detailed.any { it.code == "MISSING_ABI_METADATA" && it.severity == ContractViolationSeverity.ERROR }, "$detailed")
        assertEquals(1, detailed.count { it.message.contains("missing") }, "Expected deduplicated missing export: $detailed")
        assertTrue(detailed.any { it.code == "CUSTOM_WARN" && it.severity == ContractViolationSeverity.WARNING })
        assertFalse(contract.evaluate(stats, null).any { it.contains("seen ") })
    }

    @Test
    fun `hardens ChasmVerifier fuel exhaustion fd_write proc_exit mocks and multi-value returns`() {
        // 1. Infinite loop with expectTrap = true must FAIL on fuel exhaustion (not pass as trap).
        val spinWasm = module {
            section(1, 1, 0x60, 0, 0)
            section(3, 1, 0)
            section(7, 1, *name("spin"), 0x00, 0x00)
            // (loop (br 0))
            section(10, 1, 7, 0, 0x03, 0x40, 0x0C, 0x00, 0x0B, 0x0B)
        }
        val spinResult = ChasmVerifier.verify(
            spinWasm,
            ChasmVerificationRequest(
                fuelBudgetPerCall = 100L,
                smokeCalls = listOf(SmokeCallSpec("spin", expectTrap = true)),
            ),
        )
        assertFalse(spinResult.ok, "Infinite loop must not satisfy expectTrap=true: $spinResult")
        assertTrue(spinResult.callOutcomes.single().fuelExhausted)

        // 2. fd_write with iovsLen = 0x2000_0001 returns EINVAL (28) without crashing/OOM.
        val fdWriteWasm = module {
            section(
                1,
                2,
                0x60, 4, 0x7F, 0x7F, 0x7F, 0x7F, 1, 0x7F, // fd_write
                0x60, 0, 1, 0x7F, // test() -> i32
            )
            section(2, 1, *name("wasi_snapshot_preview1"), *name("fd_write"), 0x00, 0x00)
            section(3, 1, 1)
            section(5, 1, 0x00, 1) // 1 page memory
            section(
                7,
                2,
                *name("memory"), 0x02, 0x00,
                *name("test"), 0x00, 0x01,
            )
            // call 0 with (1, 0, 0x2000_0001, 16)
            // 0x2000_0001 in SLEB32: 0x81 0x80 0x80 0x80 0x02
            section(10, 1, 16, 0, 0x41, 1, 0x41, 0, 0x41, 0x81, 0x80, 0x80, 0x80, 0x02, 0x41, 16, 0x10, 0, 0x0B)
        }
        val fdResult = ChasmVerifier.verify(
            fdWriteWasm,
            ChasmVerificationRequest(smokeCalls = listOf(SmokeCallSpec("test", expectedI32 = 28))),
        )
        assertTrue(fdResult.ok, "errors=${fdResult.errors}")

        // 3. proc_exit during start section is caught cleanly (not thrown as unhandled exception).
        val exitStartWasm = module {
            section(1, 2, 0x60, 1, 0x7F, 0, 0x60, 0, 0)
            section(2, 1, *name("wasi_snapshot_preview1"), *name("proc_exit"), 0x00, 0x00)
            section(3, 1, 1)
            section(8, 1) // start = func 1
            section(10, 1, 6, 0, 0x41, 42, 0x10, 0, 0x0B)
        }
        val exitResult = ChasmVerifier.verify(exitStartWasm)
        assertFalse(exitResult.ok)
        assertTrue(exitResult.errors.any { it.contains("proc_exit", ignoreCase = true) || it.contains("42") }, "${exitResult.errors}")

        // 4. Typed mock mismatch (mockI32 on i64 import) fails cleanly.
        val i64ImpWasm = module {
            section(1, 1, 0x60, 0, 1, 0x7E)
            section(2, 1, *name("env"), *name("get64"), 0x00, 0x00)
        }
        val mismatchResult = ChasmVerifier.verify(
            i64ImpWasm,
            ChasmVerificationRequest(mockI32Returns = mapOf("env.get64" to 1)),
        )
        assertFalse(mismatchResult.ok)
        assertTrue(mismatchResult.errors.any { it.contains("env.get64") }, "${mismatchResult.errors}")

        // 5. User mock overrides WASI stub + f32/f64/void/CustomHostImport + multi-value return formatting.
        val richWasm = module {
            section(
                1,
                5,
                0x60, 0, 1, 0x7F, // () -> i32 (sched_yield)
                0x60, 0, 1, 0x7D, // () -> f32
                0x60, 0, 1, 0x7C, // () -> f64
                0x60, 0, 0, // () -> ()
                0x60, 2, 0x7F, 0x7F, 2, 0x7F, 0x7F, // (i32, i32) -> (i32, i32)
            )
            section(
                2,
                5,
                *name("wasi_snapshot_preview1"), *name("sched_yield"), 0x00, 0,
                *name("env"), *name("f32"), 0x00, 1,
                *name("env"), *name("f64"), 0x00, 2,
                *name("env"), *name("noop"), 0x00, 3,
                *name("env"), *name("swap"), 0x00, 4,
            )
            section(3, 4, 0, 1, 2, 4)
            section(
                7,
                4,
                *name("y"), 0x00, 5,
                *name("getF32"), 0x00, 6,
                *name("getF64"), 0x00, 7,
                *name("doSwap"), 0x00, 8,
            )
            section(
                10,
                4,
                4, 0, 0x10, 0, 0x0B,
                6, 0, 0x10, 3, 0x10, 1, 0x0B,
                4, 0, 0x10, 2, 0x0B,
                8, 0, 0x20, 0, 0x20, 1, 0x10, 4, 0x0B,
            )
        }
        val richResult = ChasmVerifier.verify(
            richWasm,
            ChasmVerificationRequest(
                autoStubHostImports = false,
                mockI32Returns = mapOf("wasi_snapshot_preview1.sched_yield" to 99),
                mockF32Returns = mapOf("env.f32" to 2.5f),
                mockF64Returns = mapOf("env.f64" to 7.25),
                mockVoidImports = setOf("env.noop"),
                customHostImports = mapOf(
                    "env.swap" to CustomHostImport { args, _ ->
                        val a = (args[0] as WasmValue.I32).value
                        val b = (args[1] as WasmValue.I32).value
                        listOf(WasmValue.I32(b), WasmValue.I32(a))
                    },
                ),
                smokeCalls = listOf(
                    SmokeCallSpec("y", expectedI32 = 99),
                    SmokeCallSpec("getF32", expectedValue = WasmValue.F32(2.5f)),
                    SmokeCallSpec("getF64", expectedValue = WasmValue.F64(7.25)),
                    SmokeCallSpec("doSwap", intArgs = listOf(3, 8)),
                ),
            ),
        )
        assertTrue(richResult.ok, "errors=${richResult.errors}")
        assertEquals("(8, 3)", richResult.callOutcomes[3].returnDisplay)

        // 6. Missing memory export errors when mockMemoryWrites references a present import.
        val noMemWasm = module {
            section(1, 1, 0x60, 2, 0x7F, 0x7F, 1, 0x7F)
            section(2, 1, *name("env"), *name("fill"), 0x00, 0x00)
        }
        val noMemResult = ChasmVerifier.verify(
            noMemWasm,
            ChasmVerificationRequest(
                mockMemoryWrites = listOf(MockMemoryWrite("env.fill", byteArrayOf(1, 2))),
            ),
        )
        assertFalse(noMemResult.ok)
        assertTrue(noMemResult.errors.any { it.contains("memory", ignoreCase = true) }, "${noMemResult.errors}")

        // 7. SmokeCallSpec rejects mixing intArgs/wasmArgs and expectedI32/expectedValue.
        assertFailsWith<IllegalArgumentException> {
            SmokeCallSpec("x", intArgs = listOf(1), wasmArgs = listOf(WasmValue.I32(1)))
        }
        assertFailsWith<IllegalArgumentException> {
            SmokeCallSpec("x", expectedI32 = 1, expectedValue = WasmValue.I32(1))
        }
    }

    @Test
    fun `runs standalone WasmOptimizationRunner with decoupled ensureReactorInitialize and custom passes`() {
        val bare = byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00)
        var passRan = false
        val result = WasmOptimizationRunner.finalizeModule(
            wasmBytes = bare,
            config = WasmFinalizationConfig(
                convertStartToInitialize = false,
                ensureReactorInitialize = true,
                extraPasses = listOf(
                    WasmBinaryPass { bytes ->
                        passRan = true
                        bytes
                    },
                ),
            ),
        )
        assertTrue(passRan)
        val stats = WasmBinaryInspector.inspect(result.bytes)
        assertTrue(stats.exports.any { it.name == "_initialize" && it.signature == "() -> ()" })

        val badPassErr = assertFailsWith<MalformedWasmException> {
            WasmOptimizationRunner.finalizeModule(
                wasmBytes = bare,
                config = WasmFinalizationConfig(
                    stripCustomSections = false,
                    pruneDeadInitStringTable = false,
                    extraPasses = listOf(WasmBinaryPass { byteArrayOf(0x01, 0x02, 0x03) }),
                ),
            )
        }
        assertTrue(badPassErr.message.orEmpty().contains("WasmBinaryPass #0"), "${badPassErr.message}")

        // SizeReport.analyzeHints checks useTrapsInsteadOfExceptions rather than relying solely on profile name.
        val taggedStats = stats.copy(tagCount = 1)
        val suppressed = SizeReport.analyzeHints(taggedStats, profileName = "custom-size", useTrapsInsteadOfExceptions = true)
        assertTrue(suppressed.none { it.contains("exception tag") }, "$suppressed")
        val emitted = SizeReport.analyzeHints(taggedStats, profileName = "tiny", useTrapsInsteadOfExceptions = false)
        assertTrue(emitted.any { it.contains("exception tag") }, "$emitted")
    }

    @Test
    fun `validates strict MiniJson grammar and depth cap`() {
        val deep = "{\"a\":" + "[".repeat(130) + "]".repeat(130) + "}"
        assertFailsWith<IllegalArgumentException> { MiniJson.parseObject(deep) }
        assertFailsWith<IllegalArgumentException> { MiniJson.parseObject("{\"a\":\"\n\"}") }
        assertFailsWith<IllegalArgumentException> { MiniJson.parseObject("{\"a\":\"\\u-001\"}") }
        for (badNum in listOf("-", "01", "1.", "1e", "1e+", ".5")) {
            assertFailsWith<IllegalArgumentException>("Expected failure for $badNum") { MiniJson.parseObject("{\"n\":$badNum}") }
        }
    }

    @Test
    fun `enforces DeterministicZipPacker normalization collision sorting and compression bounds`() {
        val dir = Files.createTempDirectory("k2wasm-zip-test").toFile()
        try {
            val zipFile = File(dir, "out.zip")
            DeterministicZipPacker.pack(
                zipFile,
                linkedMapOf("/z.txt" to "z".encodeToByteArray(), "a.txt" to "a".encodeToByteArray()),
            )
            ZipFile(zipFile).use { zip ->
                assertEquals(listOf("a.txt", "z.txt"), zip.entries().toList().map { it.name })
            }

            assertFailsWith<IllegalArgumentException> {
                DeterministicZipPacker.pack(
                    zipFile,
                    mapOf("a\\b" to byteArrayOf(1), "a/b" to byteArrayOf(2)),
                )
            }
            for (bad in listOf(".", "..", "a/../b", "a//b", "C:/foo", "a\u0000b")) {
                assertFailsWith<IllegalArgumentException>("Expected rejection for $bad") {
                    DeterministicZipPacker.normalizeEntryPath(bad)
                }
            }
            assertFailsWith<IllegalArgumentException> {
                DeterministicZipPacker.pack(zipFile, mapOf("a.txt" to byteArrayOf()), compressionLevel = 10)
            }
            assertTrue(DeterministicZipPacker.matchesForbiddenPrefix("META-INF/a", "META-INF"))
            assertFalse(DeterministicZipPacker.matchesForbiddenPrefix("META-INFO/a", "META-INF"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `validates AbiMetadata schemaVersion capability union and component-packed descriptor`() {
        assertFailsWith<IllegalArgumentException> { AbiMetadata.parseSourceJson("{}") }
        assertFailsWith<IllegalArgumentException> { AbiMetadata.parseSourceJson("{\"schemaVersion\": 99}") }

        val wasm = module {
            section(1, 1, 0x60, 0, 0)
            section(2, 1, *name("env"), *name("log"), 0x00, 0x00)
        }
        val stats = WasmBinaryInspector.inspect(wasm)
        val meta = SourceAbiMetadata(
            schemaVersion = 1,
            capabilities = listOf("audit", "log"),
            exports = emptyList(),
            imports = listOf(
                SourceImportMeta("env", "log", "a.log", "() -> ()", listOf("log")),
                SourceImportMeta("env", "log", "b.log", "() -> ()", listOf("audit")),
            ),
        )
        val audit = AbiMetadata.audit(meta, stats)
        assertEquals(setOf("audit", "log"), audit.usedCapabilities)

        val compBytes = byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x0D, 0x00, 0x01, 0x00)
        val compStats = WasmBinaryInspector.inspectComponent(compBytes)
        val descriptor = AbiMetadata.formatDescriptorJson(
            moduleName = "demo",
            version = "1.0.0",
            entryFile = "demo.component.wasm",
            profileName = "tiny",
            runtimeTargetName = "wasmtime",
            stats = stats,
            metadata = meta,
            componentStats = compStats,
            packedAsComponent = true,
        )
        assertTrue(descriptor.contains("\"format\": \"component\""), descriptor)
        assertTrue(descriptor.contains("\"sha256\": \"${compStats.sha256Hex}\""), descriptor)
        assertTrue(descriptor.contains("\"coreModule\":"), descriptor)
    }

    @Test
    fun `validates SizeReport schemaVersion duplicate sections signature diffs warnings and BloatHintRule`() {
        assertFailsWith<IllegalArgumentException> { SizeReport.parseReportJson("{}") }
        assertFailsWith<IllegalArgumentException> { SizeReport.parseReportJson("{\"schemaVersion\": 1}") }

        val snapJson = """
            {
              "schemaVersion": 1,
              "module": "m",
              "profile": "tiny",
              "runtimeTarget": "chasm",
              "rawBytes": 100,
              "deflateBytes": 60,
              "gzipBytes": 72,
              "sha256": "abc",
              "definedFunctions": 1,
              "importedFunctions": 1,
              "tags": 0,
              "features": [],
              "sections": [
                {"name": "custom:foo", "totalBytes": 10},
                {"name": "custom:foo", "totalBytes": 15}
              ],
              "imports": [{"module": "env", "name": "f", "signature": "(i32) -> i32"}],
              "exports": [{"name": "e", "signature": "() -> i32"}]
            }
        """.trimIndent()
        val snapA = SizeReport.parseReportJson(snapJson)
        assertEquals(25, snapA.sectionBytes["custom:foo"])
        val snapB = snapA.copy(
            profileName = "fast",
            runtimeTargetName = "wasmtime",
            importSignatures = mapOf("env.f" to "(i64) -> i32"),
            exportSignatures = mapOf("e" to "() -> i64"),
        )
        val diff = SizeReport.diff(snapA, snapB)
        assertEquals(listOf("env.f ((i32) -> i32 -> (i64) -> i32)"), diff.changedImports)
        assertEquals(listOf("e (() -> i32 -> () -> i64)"), diff.changedExports)
        assertEquals(2, diff.warnings.size, "${diff.warnings}")

        val bareStats = WasmBinaryInspector.inspect(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        val hints = SizeReport.analyzeHints(
            bareStats,
            "tiny",
            extraRules = listOf(BloatHintRule { _, _, _, _ -> listOf("custom-hint") }),
        )
        assertTrue("custom-hint" in hints)
    }

    @Test
    fun `resolves Windows PATH separators and executable suffixes in ComponentPipeline findExecutable`() {
        val dir = Files.createTempDirectory("k2wasm-win-path").toFile()
        try {
            val binDir = File(dir, "bin").apply { mkdirs() }
            val exe = File(binDir, "wasm-tools.exe").apply { writeText("stub") }
            val foundViaPath = ComponentPipeline.findExecutable(
                configured = "wasm-tools",
                pathEnv = "${File(dir, "other").absolutePath};${binDir.absolutePath}",
                isWindows = true,
            )
            assertEquals(exe.absolutePath, foundViaPath?.absolutePath)

            val foundExplicit = ComponentPipeline.findExecutable(
                configured = File(binDir, "wasm-tools").absolutePath,
                pathEnv = null,
                isWindows = true,
            )
            assertEquals(exe.absolutePath, foundExplicit?.absolutePath)
            assertContentEquals(byteArrayOf('s'.code.toByte(), 't'.code.toByte(), 'u'.code.toByte(), 'b'.code.toByte()), exe.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `detects all remaining canonical features in stripped modules and fails closed on incomplete scans`() {
        // sign-ext (0xC0 i32.extend8_s)
        val signExt = module {
            section(1, 1, 0x60, 1, 0x7F, 1, 0x7F)
            section(3, 1, 0)
            section(10, 1, 5, 0, 0x20, 0, 0xC0, 0x0B)
        }
        assertTrue("sign-ext" in WasmBinaryInspector.inspect(signExt).detectedFeatures())

        // nontrapping-fptoint (0xFC 0x02 i32.trunc_sat_f64_s)
        val sat = module {
            section(1, 1, 0x60, 1, 0x7C, 1, 0x7F)
            section(3, 1, 0)
            section(10, 1, 6, 0, 0x20, 0, 0xFC, 0x02, 0x0B)
        }
        assertTrue("nontrapping-fptoint" in WasmBinaryInspector.inspect(sat).detectedFeatures())

        // multivalue (2 results)
        val multiVal = module {
            section(1, 1, 0x60, 0, 2, 0x7F, 0x7F)
        }
        assertTrue("multivalue" in WasmBinaryInspector.inspect(multiVal).detectedFeatures())

        // multi-memory (2 memories)
        val multiMem = module {
            section(5, 2, 0x00, 1, 0x00, 1)
        }
        assertTrue("multi-memory" in WasmBinaryInspector.inspect(multiMem).detectedFeatures())

        // reference-types (externref param) + single funcref table stays MVP
        val singleTable = module {
            section(4, 1, 0x70, 0x00, 0)
        }
        assertFalse("reference-types" in WasmBinaryInspector.inspect(singleTable).detectedFeatures())
        val externRef = module {
            section(1, 1, 0x60, 1, 0x6F, 0)
        }
        assertTrue("reference-types" in WasmBinaryInspector.inspect(externRef).detectedFeatures())

        // function-references ((ref 0))
        val typedRef = module {
            section(1, 2, 0x60, 0, 0, 0x60, 1, 0x64, 0, 0)
        }
        assertTrue("function-references" in WasmBinaryInspector.inspect(typedRef).detectedFeatures())

        // mutable-globals: internal mutable global is MVP; exported or imported mutable global is mutable-globals
        val internalMut = module {
            section(6, 1, 0x7F, 0x01, 0x41, 0, 0x0B)
        }
        assertFalse("mutable-globals" in WasmBinaryInspector.inspect(internalMut).detectedFeatures())
        val exportedMut = module {
            section(6, 1, 0x7F, 0x01, 0x41, 0, 0x0B)
            section(7, 1, *name("g"), 0x03, 0)
        }
        assertTrue("mutable-globals" in WasmBinaryInspector.inspect(exportedMut).detectedFeatures())
        val importedMut = module {
            section(2, 1, *name("env"), *name("g"), 0x03, 0x7F, 0x01)
        }
        assertTrue("mutable-globals" in WasmBinaryInspector.inspect(importedMut).detectedFeatures())

        // extended-const (i32.add in global init expr)
        val extConst = module {
            section(6, 1, 0x7F, 0x00, 0x41, 1, 0x41, 2, 0x6A, 0x0B)
        }
        assertTrue("extended-const" in WasmBinaryInspector.inspect(extConst).detectedFeatures())

        // Any non-negative s33 blocktype requires multivalue (even for () -> ()).
        val s33Block = module {
            section(1, 1, 0x60, 0, 0)
            section(3, 1, 0)
            section(10, 1, 5, 0, 0x02, 0x00, 0x0B, 0x0B)
        }
        assertTrue("multivalue" in WasmBinaryInspector.inspect(s33Block).detectedFeatures())

        // table.init/elem.drop/table.copy tag bulk-memory; reference-types only when table index != 0.
        val tableInit0 = module {
            section(1, 1, 0x60, 0, 0)
            section(3, 1, 0)
            section(10, 1, 6, 0, 0xFC, 12, 0, 0, 0x0B)
        }
        val ti0Features = WasmBinaryInspector.inspect(tableInit0).detectedFeatures()
        assertTrue("bulk-memory" in ti0Features && "reference-types" !in ti0Features, "Got $ti0Features")
        val tableInit1 = module {
            section(1, 1, 0x60, 0, 0)
            section(3, 1, 0)
            section(10, 1, 6, 0, 0xFC, 12, 0, 1, 0x0B)
        }
        val ti1Features = WasmBinaryInspector.inspect(tableInit1).detectedFeatures()
        assertTrue("bulk-memory" in ti1Features && "reference-types" in ti1Features, "Got $ti1Features")

        // Element/data segment flag != 0 requires bulk-memory even when table/memory index is 0.
        val elemFlag2 = module {
            section(1, 1, 0x60, 0, 0)
            section(3, 1, 0)
            section(4, 1, 0x70, 0x00, 1)
            section(9, 1, 2, 0, 0x41, 0, 0x0B, 0x00, 1, 0)
            section(10, 1, 2, 0, 0x0B)
        }
        val ef2 = WasmBinaryInspector.inspect(elemFlag2).detectedFeatures()
        assertTrue("bulk-memory" in ef2 && "reference-types" !in ef2, "Got $ef2")

        val dataFlag2 = module {
            section(5, 1, 0x00, 1)
            section(11, 1, 2, 0, 0x41, 0, 0x0B, 1, 0x2A)
        }
        val df2 = WasmBinaryInspector.inspect(dataFlag2).detectedFeatures()
        assertTrue("bulk-memory" in df2 && "multi-memory" !in df2, "Got $df2")

        // Unknown const-expr opcode in multi-global section stops scanning cleanly without mid-expr desync.
        val unknownConstGlobal = module {
            section(6, 2, 0x7F, 0x00, 0xF0, 0x01, 0x0B, 0x7F, 0x00, 0x41, 0, 0x0B)
        }
        assertTrue(WasmBinaryInspector.inspect(unknownConstGlobal).hasUnknownOpcodes)

        // INCOMPLETE_FEATURE_SCAN is ERROR by default when forbiddenFeatures is non-empty, WARNING when opt-out.
        val syntheticUnknown = WasmBinaryInspector.inspect(
            byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00),
        ).copy(hasUnknownOpcodes = true)
        val strictDetailed = WasmContract(forbiddenFeatures = setOf("simd")).evaluateDetailed(syntheticUnknown)
        assertTrue(strictDetailed.any { it.code == "INCOMPLETE_FEATURE_SCAN" && it.severity == ContractViolationSeverity.ERROR })
        val relaxedDetailed = WasmContract(
            forbiddenFeatures = setOf("simd"),
            allowIncompleteFeatureScan = true,
        ).evaluateDetailed(syntheticUnknown)
        assertTrue(relaxedDetailed.any { it.code == "INCOMPLETE_FEATURE_SCAN" && it.severity == ContractViolationSeverity.WARNING })

        // Custom memoryExportName / initializeExportName in WasmContract.
        val customInit = module {
            section(1, 1, 0x60, 0, 0)
            section(3, 1, 0)
            section(5, 1, 0x00, 1)
            section(7, 2, *name("mem"), 0x02, 0, *name("boot"), 0x00, 0)
            section(10, 1, 2, 0, 0x0B)
        }
        val customStats = WasmBinaryInspector.inspect(customInit)
        assertTrue(
            WasmContract(
                requireMemoryExport = true,
                requireReactorInitialize = true,
                memoryExportName = "mem",
                initializeExportName = "boot",
            ).evaluate(customStats).isEmpty(),
        )
    }

    @Test
    fun `rejects nested OOM vector counts and zero-length custom sections before calling Chasm`() {
        val cases = listOf(
            // Zero-length custom section followed by trailing byte (must not read name LEB past payloadEnd).
            "empty-custom" to byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
            // 0x7FFF_FFFF locals inside a single local group.
            "huge-local-group" to module {
                section(1, 1, 0x60, 0, 0)
                section(3, 1, 0)
                section(10, 1, 8, 1, 0xFF, 0xFF, 0xFF, 0xFF, 0x07, 0x7F, 0x0B)
            },
            // Huge br_table target count.
            "huge-br-table" to module {
                section(1, 1, 0x60, 0, 0)
                section(3, 1, 0)
                section(10, 1, 8, 0, 0x0E, 0xFF, 0xFF, 0xFF, 0xFF, 0x07, 0x0B)
            },
            // Huge try_table catch count.
            "huge-try-table" to module {
                section(1, 1, 0x60, 0, 0)
                section(3, 1, 0)
                section(10, 1, 9, 0, 0x1F, 0x40, 0xFF, 0xFF, 0xFF, 0xFF, 0x07, 0x0B)
            },
            // Huge select t* count.
            "huge-select-t" to module {
                section(1, 1, 0x60, 0, 0)
                section(3, 1, 0)
                section(10, 1, 8, 0, 0x1C, 0xFF, 0xFF, 0xFF, 0xFF, 0x07, 0x0B)
            },
            // Huge element segment funcidx vector.
            "huge-element-vec" to module {
                section(9, 1, 0x01, 0x00, 0xFF, 0xFF, 0xFF, 0xFF, 0x07)
            },
            // Huge data segment payload length.
            "huge-data-len" to module {
                section(11, 1, 0x01, 0xFF, 0xFF, 0xFF, 0xFF, 0x07)
            },
            // Huge custom name section map count.
            "huge-name-map" to module {
                section(0, *name("name"), 1, 5, 0xFF, 0xFF, 0xFF, 0xFF, 0x07)
            },
        )
        for ((label, bytes) in cases) {
            assertFailsWith<MalformedWasmException>("Expected MalformedWasmException in inspect($label)") {
                WasmBinaryInspector.inspect(bytes)
            }
            val res = ChasmVerifier.verify(bytes)
            assertFalse(res.ok, "Expected verify($label) failure")
            assertFalse(res.decoded, "Expected verify($label) decoded=false")
        }
    }

    @Test
    fun `rejects host failures and proc_exit under expectTrap, warns on unused mocks, and detects mockBytes conflicts`() {
        val wasm = module {
            section(1, 2, 0x60, 0, 0, 0x60, 1, 0x7F, 0)
            section(
                2,
                2,
                *name("env"), *name("boom"), 0x00, 0,
                *name("wasi_snapshot_preview1"), *name("proc_exit"), 0x00, 1,
            )
            section(3, 2, 0, 0)
            section(7, 2, *name("callBoom"), 0x00, 2, *name("callExit"), 0x00, 3)
            section(10, 2, 4, 0, 0x10, 0, 0x0B, 6, 0, 0x41, 1, 0x10, 1, 0x0B)
        }
        val res = ChasmVerifier.verify(
            wasm,
            ChasmVerificationRequest(
                customHostImports = mapOf("env.boom" to CustomHostImport { _, _ -> throw IllegalStateException("host bug") }),
                mockI32Returns = mapOf("env.typo" to 7),
                smokeCalls = listOf(
                    SmokeCallSpec("callBoom", expectTrap = true),
                    SmokeCallSpec("callExit", expectTrap = true),
                ),
            ),
        )
        assertFalse(res.ok)
        assertTrue(res.callOutcomes[0].isHostFailure)
        assertFalse(res.callOutcomes[0].ok)
        assertEquals(1, res.callOutcomes[1].exitCode)
        assertFalse(res.callOutcomes[1].ok)
        assertEquals(listOf("env.typo"), res.unusedMocks)

        // Wrong arg count, wrong arg type, and non-function export must not satisfy expectTrap = true.
        val sigWasm = module {
            section(1, 1, 0x60, 1, 0x7F, 1, 0x7F)
            section(3, 1, 0)
            section(5, 1, 0x00, 1)
            section(7, 2, *name("memory"), 0x02, 0, *name("id"), 0x00, 0)
            section(10, 1, 4, 0, 0x20, 0, 0x0B)
        }
        val badCalls = ChasmVerifier.verify(
            sigWasm,
            ChasmVerificationRequest(
                smokeCalls = listOf(
                    SmokeCallSpec("id", intArgs = emptyList(), expectTrap = true),
                    SmokeCallSpec("id", wasmArgs = listOf(WasmValue.I64(1L)), expectTrap = true),
                    SmokeCallSpec("memory", expectTrap = true),
                ),
            ),
        )
        assertFalse(badCalls.ok)
        assertTrue(badCalls.callOutcomes.all { !it.ok && !it.isTrap && !it.trappedAsExpected }, "${badCalls.callOutcomes}")

        // classifyExecutionError accepts real traps/uncaught Wasm exceptions and rejects non-trap ExecutionErrors.
        for (nonTrap in listOf(
            "FuelExhausted",
            "HostFunctionError(reason=boom)",
            "GuestHeapOutOfMemory",
            "Interrupted",
            "InvocationOfADeinstantiatedInstance",
            "FunctionNotFound(function=missing)",
            "ProgramFinishedInconsistentState",
        )) {
            val c = ChasmVerifier.classifyExecutionError(io.github.charlietap.chasm.embedding.error.ChasmError.ExecutionError(nonTrap))
            assertFalse(c.isTrap, "Expected isTrap=false for $nonTrap, got $c")
        }
        assertTrue(
            ChasmVerifier.classifyExecutionError(
                io.github.charlietap.chasm.embedding.error.ChasmError.ExecutionError("HostFunctionError(reason=x)"),
            ).isHostFailure,
        )
        for (realTrap in listOf("Unreachable", "CannotDivideIntegerByZero", "ThrownException", "UncaughtException")) {
            val c = ChasmVerifier.classifyExecutionError(io.github.charlietap.chasm.embedding.error.ChasmError.ExecutionError(realTrap))
            assertTrue(c.isTrap, "Expected isTrap=true for $realTrap, got $c")
        }

        // Real Chasm ExecutionError.trap (TrapReason) path with RuntimeConfig(debugInfo = true).
        val trapWasm = module {
            section(1, 1, 0x60, 0, 0)
            section(3, 3, 0, 0, 0)
            section(7, 3, *name("unr"), 0x00, 0, *name("div0"), 0x00, 1, *name("spin"), 0x00, 2)
            section(
                10,
                3,
                3, 0, 0x00, 0x0B,
                8, 0, 0x41, 1, 0x41, 0, 0x6D, 0x1A, 0x0B,
                7, 0, 0x03, 0x40, 0x0C, 0x00, 0x0B, 0x0B,
            )
        }
        val trapStore = io.github.charlietap.chasm.embedding.store(io.github.charlietap.chasm.config.StoreConfig(meterFuel = true))
        val trapMod = (io.github.charlietap.chasm.embedding.module(trapWasm) as io.github.charlietap.chasm.embedding.shapes.ChasmResult.Success).result
        val trapInst = (
            io.github.charlietap.chasm.embedding.instance(
                trapStore,
                trapMod,
                emptyList(),
                config = io.github.charlietap.chasm.config.RuntimeConfig(debugInfo = true),
            ) as io.github.charlietap.chasm.embedding.shapes.ChasmResult.Success
        ).result
        io.github.charlietap.chasm.embedding.addFuel(trapStore, 100L)
        val unrErr = (io.github.charlietap.chasm.embedding.invoke(trapStore, trapInst, "unr") as io.github.charlietap.chasm.embedding.shapes.ChasmResult.Error).error
        assertEquals(io.github.charlietap.chasm.embedding.error.TrapReason.UNREACHABLE, unrErr.trap?.reason)
        assertTrue(ChasmVerifier.classifyExecutionError(unrErr).isTrap)

        io.github.charlietap.chasm.embedding.resetFuel(trapStore)
        io.github.charlietap.chasm.embedding.addFuel(trapStore, 100L)
        val divErr = (io.github.charlietap.chasm.embedding.invoke(trapStore, trapInst, "div0") as io.github.charlietap.chasm.embedding.shapes.ChasmResult.Error).error
        assertEquals(io.github.charlietap.chasm.embedding.error.TrapReason.INTEGER_DIVIDE_BY_ZERO, divErr.trap?.reason)
        assertTrue(ChasmVerifier.classifyExecutionError(divErr).isTrap)

        io.github.charlietap.chasm.embedding.resetFuel(trapStore)
        io.github.charlietap.chasm.embedding.addFuel(trapStore, 5L)
        val spinErr = (io.github.charlietap.chasm.embedding.invoke(trapStore, trapInst, "spin") as io.github.charlietap.chasm.embedding.shapes.ChasmResult.Error).error
        val spinClassified = ChasmVerifier.classifyExecutionError(spinErr)
        assertTrue(spinClassified.fuelExhausted && !spinClassified.isTrap, "$spinErr -> $spinClassified")

        // expectTrap = true with maxFuel exceeded on the trapping instruction fails instead of passing.
        val overBudgetTrap = ChasmVerifier.verify(
            trapWasm,
            ChasmVerificationRequest(smokeCalls = listOf(SmokeCallSpec("unr", expectTrap = true, maxFuel = 0L))),
        )
        assertFalse(overBudgetTrap.ok, "$overBudgetTrap")
        assertTrue(overBudgetTrap.errors.any { it.contains("exceeding budget of 0") }, "${overBudgetTrap.errors}")
        assertTrue(res.warnings.any { it.contains("env.typo") }, "${res.warnings}")

        val strictUnused = ChasmVerifier.verify(
            wasm,
            ChasmVerificationRequest(mockI32Returns = mapOf("env.typo" to 7), failOnUnusedMocks = true),
        )
        assertFalse(strictUnused.ok)
        assertTrue(strictUnused.errors.any { it.contains("env.typo") })

        val memWasm = module {
            section(1, 1, 0x60, 2, 0x7F, 0x7F, 1, 0x7F)
            section(2, 1, *name("env"), *name("fill"), 0x00, 0)
            section(5, 1, 0x00, 1)
            section(7, 1, *name("memory"), 0x02, 0)
        }
        val conflict = ChasmVerifier.verify(
            memWasm,
            ChasmVerificationRequest(
                mockI32Returns = mapOf("env.fill" to 1),
                mockMemoryWrites = listOf(MockMemoryWrite("env.fill", byteArrayOf(1))),
            ),
        )
        assertFalse(conflict.ok)
        assertTrue(conflict.errors.any { it.contains("Conflicting mock") }, "${conflict.errors}")
    }

    @Test
    fun `mutation fuzzing never leaks unexpected exceptions from inspect, stripper, or ChasmVerifier`() {
        val seeds = listOf(
            module {
                section(1, 2, 0x60, 0, 1, 0x7F, 0x60, 0, 0)
                section(2, 1, *name("env"), *name("f"), 0x00, 0)
                section(3, 1, 1)
                section(4, 1, 0x70, 0x00, 1)
                section(5, 1, 0x00, 1)
                section(6, 1, 0x7F, 0x01, 0x41, 0, 0x0B)
                section(7, 2, *name("memory"), 0x02, 0, *name("run"), 0x00, 1)
                section(9, 1, 0x00, 0x41, 0, 0x0B, 1, 0)
                section(10, 1, 5, 0, 0x10, 0, 0x1A, 0x0B)
                section(11, 1, 0x00, 0x41, 0, 0x0B, 2, 1, 2)
                section(0, *name("name"), 1, 4, 1, 1, 1, 'r'.code)
            },
            module {
                section(1, 2, 0x5F, 1, 0x7F, 0x00, 0x60, 0, 0)
                section(3, 1, 1)
                section(7, 1, *name("g"), 0x00, 0)
                section(10, 1, 6, 0, 0xFB, 0x01, 0x00, 0x1A, 0x0B)
            },
            // Synthetic GC rec-group + exception tag + try_table/throw + element/data flag 2 seed.
            module {
                section(1, 2, 0x4E, 1, 0x5F, 1, 0x7F, 0x00, 0x60, 0, 0)
                section(3, 1, 1)
                section(4, 1, 0x70, 0x00, 1)
                section(5, 1, 0x00, 1)
                section(13, 1, 0x00, 1)
                section(7, 1, *name("eh"), 0x00, 0)
                section(9, 1, 2, 0, 0x41, 0, 0x0B, 0x00, 1, 0)
                section(10, 1, 14, 0, 0x02, 0x40, 0x1F, 0x40, 1, 0x00, 0, 0, 0x08, 0, 0x0B, 0x0B, 0x0B)
                section(11, 1, 2, 0, 0x41, 0, 0x0B, 2, 0xAA, 0x55)
            },
        )
        for ((idx, seed) in seeds.withIndex()) {
            assertNull(WasmBinaryInspector.inspect(seed).decodeError, "Fuzz seed #$idx failed to inspect cleanly")
            assertTrue(
                ChasmVerifier.verify(seed, ChasmVerificationRequest(instantiateModule = false)).ok,
                "Fuzz seed #$idx failed Chasm decode/validate",
            )
        }
        val rng = kotlin.random.Random(0xC2FA55L)
        repeat(2_000) { iter ->
            val base = seeds[iter % seeds.size].copyOf()
            val mutations = 1 + rng.nextInt(4)
            var mutated = base
            repeat(mutations) {
                when (rng.nextInt(4)) {
                    0 -> if (mutated.isNotEmpty()) mutated[rng.nextInt(mutated.size)] = rng.nextInt(256).toByte()
                    1 -> if (mutated.size > 1) mutated = mutated.copyOf(rng.nextInt(mutated.size))
                    2 -> if (mutated.size > 8) {
                        val pos = 8 + rng.nextInt(mutated.size - 8)
                        mutated[pos] = 0xFF.toByte()
                    }
                    3 -> mutated = mutated + ByteArray(rng.nextInt(5)) { rng.nextInt(256).toByte() }
                }
            }
            try {
                WasmBinaryInspector.inspect(mutated)
            } catch (_: MalformedWasmException) {
            }
            for (pass in listOf<(ByteArray) -> ByteArray>(
                { WasmStripper.stripCustomSections(it) },
                { WasmStripper.dropExports(it, setOf("run")) },
                { WasmStripper.convertStartToInitialize(it) },
                { WasmStripper.ensureExportedEmptyFunction(it) },
                { WasmStripper.pruneDeadInitStringTable(it) },
            )) {
                try {
                    val ignored = pass(mutated)
                    assertTrue(ignored.isNotEmpty())
                } catch (_: MalformedWasmException) {
                }
            }
            ChasmVerifier.verify(mutated, ChasmVerificationRequest(fuelBudgetPerCall = 1_000L))
        }
    }
}
