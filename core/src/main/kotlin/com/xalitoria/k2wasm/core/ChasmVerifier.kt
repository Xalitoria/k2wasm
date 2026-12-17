package com.xalitoria.k2wasm.core

import io.github.charlietap.chasm.config.StoreConfig
import io.github.charlietap.chasm.embedding.addFuel
import io.github.charlietap.chasm.embedding.exports
import io.github.charlietap.chasm.embedding.function
import io.github.charlietap.chasm.embedding.instance
import io.github.charlietap.chasm.embedding.invoke
import io.github.charlietap.chasm.embedding.memory.readBytes
import io.github.charlietap.chasm.embedding.memory.writeBytes
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.remainingFuel
import io.github.charlietap.chasm.embedding.resetFuel
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.Import
import io.github.charlietap.chasm.embedding.shapes.Memory
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.store
import io.github.charlietap.chasm.embedding.validate
import io.github.charlietap.chasm.host.HostFunction
import io.github.charlietap.chasm.host.readF32
import io.github.charlietap.chasm.host.readF64
import io.github.charlietap.chasm.host.readI32
import io.github.charlietap.chasm.host.readI64
import io.github.charlietap.chasm.host.writeF32
import io.github.charlietap.chasm.host.writeF64
import io.github.charlietap.chasm.host.writeI32
import io.github.charlietap.chasm.host.writeI64
import io.github.charlietap.chasm.runtime.type.ExternalType
import io.github.charlietap.chasm.runtime.value.ExecutionValue
import io.github.charlietap.chasm.runtime.value.NumberValue
import io.github.charlietap.chasm.type.NumberType
import io.github.charlietap.chasm.type.ValueType

import java.io.Serializable

/** Typed numeric WebAssembly value used for [SmokeCallSpec] arguments and expected returns. */
sealed interface WasmValue : Serializable {
    fun format(): String

    data class I32(val value: Int) : WasmValue {
        override fun format(): String = value.toString()
    }

    data class I64(val value: Long) : WasmValue {
        override fun format(): String = "${value}L"
    }

    data class F32(val value: Float) : WasmValue {
        override fun format(): String = "${value}f"
    }

    data class F64(val value: Double) : WasmValue {
        override fun format(): String = value.toString()
    }
}

/**
 * Configures a mock host import that writes [bytes] into the guest module's exported linear
 * `"memory"` at the pointer passed in [ptrParamIndex] (clamped by [capParamIndex] when set) and
 * optionally returns [returnI32] (defaults to the number of bytes written when the import returns
 * `i32`).
 */
data class MockMemoryWrite(
    val qualifiedImportName: String,
    val bytes: ByteArray,
    val ptrParamIndex: Int = 0,
    val capParamIndex: Int? = 1,
    val returnI32: Int? = null,
) : Serializable {
    init {
        require(ptrParamIndex >= 0) {
            "ptrParamIndex for '$qualifiedImportName' must be >= 0 (got $ptrParamIndex)."
        }
        require(capParamIndex == null || capParamIndex >= 0) {
            "capParamIndex for '$qualifiedImportName' must be >= 0 (got $capParamIndex)."
        }
    }
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MockMemoryWrite) return false
        return qualifiedImportName == other.qualifiedImportName &&
            ptrParamIndex == other.ptrParamIndex &&
            capParamIndex == other.capParamIndex &&
            returnI32 == other.returnI32 &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = qualifiedImportName.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + ptrParamIndex
        result = 31 * result + (capParamIndex ?: 0)
        result = 31 * result + (returnI32 ?: 0)
        return result
    }
}

/** Requests snapshotting a `(ptr, len)` slice of guest linear memory when [qualifiedImportName] is called. */
data class HostCallMemoryCapture(
    val qualifiedImportName: String,
    val ptrParamIndex: Int = 0,
    val lenParamIndex: Int = 1,
) : Serializable {
    init {
        require(ptrParamIndex >= 0) {
            "ptrParamIndex for '$qualifiedImportName' must be >= 0 (got $ptrParamIndex)."
        }
        require(lenParamIndex >= 0) {
            "lenParamIndex for '$qualifiedImportName' must be >= 0 (got $lenParamIndex)."
        }
    }
}

/** Snapshot of guest linear-memory bytes read during a recorded host-import invocation. */
data class CapturedMemorySlice(
    val ptrParamIndex: Int,
    val lenParamIndex: Int,
    val bytes: ByteArray,
) : Serializable {
    fun toHex(): String = bytes.toHexStringLower()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CapturedMemorySlice) return false
        return ptrParamIndex == other.ptrParamIndex &&
            lenParamIndex == other.lenParamIndex &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = ptrParamIndex
        result = 31 * result + lenParamIndex
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

/** A single outbound call from the guest module to a bound host import during verification. */
data class RecordedHostCall(
    val qualifiedImportName: String,
    val args: List<WasmValue?> = emptyList(),
    val memorySlices: List<CapturedMemorySlice> = emptyList(),
) : Serializable {
    fun format(): String {
        val argsText = args.joinToString(", ") { it?.format() ?: "<ref>" }
        if (memorySlices.isEmpty()) return "$qualifiedImportName($argsText)"
        val slicesText = memorySlices.joinToString(", ") { "[${it.ptrParamIndex}:${it.lenParamIndex}]=0x${it.toHex()}" }
        return "$qualifiedImportName($argsText) {$slicesText}"
    }
}

/**
 * Assertion over outbound host-import calls captured by [ChasmVerifier].
 *
 * When [expectedArgs] is `null`, any argument list (regardless of arity) matches. When non-null,
 * argument count must match and each non-null element must match the recorded argument at that
 * index; `null` elements act as per-argument wildcards (for example, matching a dynamic linear
 * memory pointer alongside an asserted entity ID).
 *
 * When [expectedCount] is `null`, at least one matching call is required; set `expectedCount = 0`
 * to assert that no matching call occurred. When [expectedBytes] is non-null, [ptrParamIndex] and
 * [lenParamIndex] must be provided so [ChasmVerifier] snapshots the slice from guest linear memory
 * at invocation time (before a subsequent call can overwrite the scratch buffer).
 */
data class ExpectedHostCall(
    val qualifiedImportName: String,
    val expectedArgs: List<WasmValue?>? = null,
    val expectedCount: Int? = null,
    val ptrParamIndex: Int? = null,
    val lenParamIndex: Int? = null,
    val expectedBytes: ByteArray? = null,
) : Serializable {
    init {
        require(expectedCount == null || expectedCount >= 0) {
            "expectedCount for '$qualifiedImportName' must be >= 0 (got $expectedCount)."
        }
        require((ptrParamIndex == null) == (lenParamIndex == null)) {
            "ptrParamIndex and lenParamIndex for '$qualifiedImportName' must both be set or both be null."
        }
        require(ptrParamIndex == null || ptrParamIndex >= 0) {
            "ptrParamIndex for '$qualifiedImportName' must be >= 0 (got $ptrParamIndex)."
        }
        require(lenParamIndex == null || lenParamIndex >= 0) {
            "lenParamIndex for '$qualifiedImportName' must be >= 0 (got $lenParamIndex)."
        }
        require(expectedBytes == null || ptrParamIndex != null) {
            "expectedBytes for '$qualifiedImportName' requires both ptrParamIndex and lenParamIndex."
        }
    }

    fun formatMatcher(): String {
        val argsText = expectedArgs?.joinToString(", ") { it?.format() ?: "_" } ?: "*"
        val bytesText = expectedBytes?.let { " [${ptrParamIndex}:${lenParamIndex}]=0x${it.toHexStringLower()}" } ?: ""
        return "$qualifiedImportName($argsText)$bytesText"
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExpectedHostCall) return false
        return qualifiedImportName == other.qualifiedImportName &&
            expectedArgs == other.expectedArgs &&
            expectedCount == other.expectedCount &&
            ptrParamIndex == other.ptrParamIndex &&
            lenParamIndex == other.lenParamIndex &&
            ((expectedBytes == null && other.expectedBytes == null) ||
                (expectedBytes != null && other.expectedBytes != null && expectedBytes.contentEquals(other.expectedBytes)))
    }

    override fun hashCode(): Int {
        var result = qualifiedImportName.hashCode()
        result = 31 * result + (expectedArgs?.hashCode() ?: 0)
        result = 31 * result + (expectedCount ?: 0)
        result = 31 * result + (ptrParamIndex ?: 0)
        result = 31 * result + (lenParamIndex ?: 0)
        result = 31 * result + (expectedBytes?.contentHashCode() ?: 0)
        return result
    }
}

private fun ByteArray.toHexStringLower(): String {
    if (isEmpty()) return ""
    val hex = "0123456789abcdef"
    val chars = CharArray(size * 2)
    for (i in indices) {
        val b = this[i].toInt() and 0xFF
        chars[i * 2] = hex[b ushr 4]
        chars[i * 2 + 1] = hex[b and 0x0F]
    }
    return String(chars)
}

/** A single smoke-test invocation executed inside Chasm 2.5.0 during verification. */
data class SmokeCallSpec(
    val exportName: String,
    val intArgs: List<Int> = emptyList(),
    val expectedI32: Int? = null,
    val expectTrap: Boolean = false,
    val maxFuel: Long? = null,
    val wasmArgs: List<WasmValue>? = null,
    val expectedValue: WasmValue? = null,
    val expectedHostCalls: List<ExpectedHostCall> = emptyList(),
) {
    fun effectiveArgs(): List<WasmValue> = wasmArgs ?: intArgs.map { WasmValue.I32(it) }
    fun effectiveExpected(): WasmValue? = expectedValue ?: expectedI32?.let { WasmValue.I32(it) }
}

/** Outcome of a single Chasm invocation. */
data class SmokeCallOutcome(
    val exportName: String,
    val ok: Boolean,
    val returnI32: Int? = null,
    val returnDisplay: String? = null,
    val argsDisplay: String = "",
    val trappedAsExpected: Boolean = false,
    val trapReason: String? = null,
    val fuelConsumed: Long = 0L,
    val durationMicros: Double = 0.0,
    val recordedCalls: List<RecordedHostCall> = emptyList(),
    val error: String? = null,
)

/** Complete Chasm 2.5.0 verification result (decode, validate, instantiate, `_initialize`, smoke calls). */
data class ChasmVerificationResult(
    val decoded: Boolean,
    val validated: Boolean,
    val instantiated: Boolean,
    val instantiateFuelConsumed: Long = 0L,
    val instantiateDurationMicros: Double = 0.0,
    val initOutcome: SmokeCallOutcome? = null,
    val callOutcomes: List<SmokeCallOutcome> = emptyList(),
    val recordedCalls: List<RecordedHostCall> = emptyList(),
    val stdoutLines: List<String> = emptyList(),
    val stderrLines: List<String> = emptyList(),
    val stubbedImports: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
) {
    val ok: Boolean get() = decoded && validated && errors.isEmpty()
}

/**
 * Embedded Chasm 2.5.0 Wasm 3.0 validator and fuel-metered smoke-test runner.
 *
 * Uses the exact same Chasm 2.5.0 WebAssembly 3.0 interpreter on JVM that Kotlin/Native hosts embed,
 * catching incompatible opcodes, GC/EH validation errors, missing imports, startup traps, and
 * fuel regressions directly at build time.
 */
object ChasmVerifier {
    const val DEFAULT_FUEL_BUDGET: Long = 10_000_000L

    fun verify(
        wasmBytes: ByteArray,
        instantiateModule: Boolean = true,
        invokeInitialize: Boolean = true,
        autoStubHostImports: Boolean = true,
        mockI32Returns: Map<String, Int> = emptyMap(),
        mockI64Returns: Map<String, Long> = emptyMap(),
        mockMemoryWrites: List<MockMemoryWrite> = emptyList(),
        memoryCaptures: List<HostCallMemoryCapture> = emptyList(),
        expectedHostCalls: List<ExpectedHostCall> = emptyList(),
        exportFuelBudgets: Map<String, Long> = emptyMap(),
        fuelBudgetPerCall: Long = DEFAULT_FUEL_BUDGET,
        maxInitFuel: Long? = null,
        smokeCalls: List<SmokeCallSpec> = emptyList(),
    ): ChasmVerificationResult {
        val errors = mutableListOf<String>()
        val decoded = when (val result = module(wasmBytes)) {
            is ChasmResult.Success -> result.result
            is ChasmResult.Error -> return ChasmVerificationResult(
                decoded = false,
                validated = false,
                instantiated = false,
                errors = listOf("Chasm decode failed: ${result.error.error}"),
            )
        }
        val validated = when (val result = validate(decoded)) {
            is ChasmResult.Success -> result.result
            is ChasmResult.Error -> return ChasmVerificationResult(
                decoded = true,
                validated = false,
                instantiated = false,
                errors = listOf("Chasm validation failed: ${result.error.error}"),
            )
        }
        if (!instantiateModule) {
            return ChasmVerificationResult(decoded = true, validated = true, instantiated = false)
        }

        val wasmStore = store(StoreConfig(meterFuel = true))
        addFuel(wasmStore, fuelBudgetPerCall)

        val memoryHolder = arrayOfNulls<Memory>(1)
        val stdoutLines = mutableListOf<String>()
        val stderrLines = mutableListOf<String>()
        val stubbedImports = mutableListOf<String>()
        val boundImports = mutableListOf<Import>()
        val allRecordedCalls = mutableListOf<RecordedHostCall>()
        val activeCallLogHolder = arrayOfNulls<MutableList<RecordedHostCall>>(1)
        val capturesByImport = LinkedHashMap<String, MutableSet<Pair<Int, Int>>>()
        fun registerCapture(qualifiedName: String, ptrIdx: Int, lenIdx: Int) {
            capturesByImport.getOrPut(qualifiedName) { LinkedHashSet() }.add(ptrIdx to lenIdx)
        }
        for (cap in memoryCaptures) registerCapture(cap.qualifiedImportName, cap.ptrParamIndex, cap.lenParamIndex)
        for (exp in expectedHostCalls) {
            if (exp.ptrParamIndex != null && exp.lenParamIndex != null) {
                registerCapture(exp.qualifiedImportName, exp.ptrParamIndex, exp.lenParamIndex)
            }
        }
        for (spec in smokeCalls) {
            for (exp in spec.expectedHostCalls) {
                if (exp.ptrParamIndex != null && exp.lenParamIndex != null) {
                    registerCapture(exp.qualifiedImportName, exp.ptrParamIndex, exp.lenParamIndex)
                }
            }
        }

        val memoryWritesByImport = mockMemoryWrites.groupBy { it.qualifiedImportName }
        for (imp in validated.imports) {
            val externalType = imp.type
            if (externalType !is ExternalType.Function) {
                errors.add("Cannot auto-stub non-function import '${imp.moduleName}.${imp.entityName}'.")
                continue
            }
            val qualified = "${imp.moduleName}.${imp.entityName}"
            val fnType = externalType.functionType
            val paramTypes = fnType.params.types
            val resultTypes = fnType.results.types
            val signatureText = WasmBinaryInspector.formatFunctionType(fnType)
            val slicesToCapture = capturesByImport[qualified]?.toList().orEmpty()
            var captureInvalid = false
            for ((ptrIdx, lenIdx) in slicesToCapture) {
                if (!paramTypes.isI32At(ptrIdx) || !paramTypes.isI32At(lenIdx)) {
                    errors.add(
                        "Memory capture for import '$qualified' requires i32 parameter indices ($ptrIdx, $lenIdx), " +
                            "but import signature is '$signatureText'.",
                    )
                    captureInvalid = true
                }
            }
            if (captureInvalid) continue

            val expectedWasiSig = if (imp.moduleName == "wasi_snapshot_preview1") {
                WasmContract.SAFE_WASI_PREVIEW1_SIGNATURES[imp.entityName]
            } else {
                null
            }
            val writeSpecs = memoryWritesByImport[qualified]?.takeIf { it.isNotEmpty() }
            val delegateFn: HostFunction = when {
                expectedWasiSig != null -> {
                    if (signatureText != expectedWasiSig) {
                        errors.add("WASI import '$qualified' has signature '$signatureText', expected '$expectedWasiSig'.")
                        continue
                    }
                    buildSafeWasiFunction(imp.entityName, wasmStore, memoryHolder, stdoutLines, stderrLines)
                        ?: error("Missing safe WASI stub for '${imp.entityName}'.")
                }
                writeSpecs != null -> {
                    val writeErrors = validateMemoryWriteSpecs(qualified, writeSpecs, paramTypes, resultTypes, signatureText)
                    if (writeErrors.isNotEmpty()) {
                        errors.addAll(writeErrors)
                        continue
                    }
                    buildMemoryWriteStub(wasmStore, memoryHolder, writeSpecs, paramTypes, resultTypes)
                }
                else -> {
                    if (!autoStubHostImports && qualified !in mockI32Returns && qualified !in mockI64Returns) {
                        errors.add("Unbound host import '$qualified' (enable autoStubHostImports or provide a mock return).")
                        continue
                    }
                    buildNumericStub(qualified, resultTypes, mockI32Returns, mockI64Returns) ?: run {
                        errors.add("Cannot auto-stub import '$qualified' returning non-numeric value types.")
                        continue
                    }
                }
            }
            val recordedFn = wrapRecording(
                qualifiedName = qualified,
                paramTypes = paramTypes,
                store = wasmStore,
                memoryHolder = memoryHolder,
                slicesToCapture = slicesToCapture,
                allCalls = allRecordedCalls,
                activeCallHolder = activeCallLogHolder,
                delegate = delegateFn,
            )
            boundImports.add(Import(imp.moduleName, imp.entityName, function(wasmStore, fnType, recordedFn)))
            stubbedImports.add(qualified)
        }

        if (errors.isNotEmpty()) {
            return ChasmVerificationResult(
                decoded = true,
                validated = true,
                instantiated = false,
                stubbedImports = stubbedImports,
                errors = errors,
            )
        }

        val instStartNanos = System.nanoTime()
        val wasmInstance = when (val instResult = instance(wasmStore, validated, boundImports)) {
            is ChasmResult.Success -> instResult.result
            is ChasmResult.Error -> return ChasmVerificationResult(
                decoded = true,
                validated = true,
                instantiated = false,
                instantiateFuelConsumed = consumedFuel(wasmStore, fuelBudgetPerCall),
                instantiateDurationMicros = (System.nanoTime() - instStartNanos) / 1_000.0,
                stubbedImports = stubbedImports,
                errors = listOf("Chasm instantiation failed: ${instResult.error.error}"),
            )
        }
        val instantiateFuel = consumedFuel(wasmStore, fuelBudgetPerCall)
        val instantiateMicros = (System.nanoTime() - instStartNanos) / 1_000.0

        val exportedList = exports(wasmInstance)
        memoryHolder[0] = exportedList.firstOrNull { it.name == "memory" }?.value as? Memory

        fun runCall(exportName: String, args: List<ExecutionValue>, argsDisplay: String, budget: Long): SmokeCallOutcome {
            resetFuel(wasmStore)
            addFuel(wasmStore, budget)
            val perCallLog = mutableListOf<RecordedHostCall>()
            activeCallLogHolder[0] = perCallLog
            val startNanos = System.nanoTime()
            val callResult = try {
                invoke(wasmStore, wasmInstance, exportName, args)
            } catch (exit: ProcExitSignal) {
                val elapsedMicros = (System.nanoTime() - startNanos) / 1_000.0
                val consumed = consumedFuel(wasmStore, budget)
                return SmokeCallOutcome(
                    exportName = exportName,
                    ok = exit.code == 0,
                    returnI32 = exit.code,
                    returnDisplay = exit.code.toString(),
                    argsDisplay = argsDisplay,
                    fuelConsumed = consumed,
                    durationMicros = elapsedMicros,
                    recordedCalls = perCallLog.toList(),
                    error = if (exit.code == 0) null else "proc_exit(${exit.code})",
                )
            } finally {
                activeCallLogHolder[0] = null
            }
            val elapsedMicros = (System.nanoTime() - startNanos) / 1_000.0
            val consumed = consumedFuel(wasmStore, budget)
            return when (callResult) {
                is ChasmResult.Success -> {
                    val first = callResult.result.firstOrNull()
                    val i32 = (first as? NumberValue.I32)?.value
                    val display = first?.toWasmValue()?.format()
                    SmokeCallOutcome(
                        exportName = exportName,
                        ok = true,
                        returnI32 = i32,
                        returnDisplay = display,
                        argsDisplay = argsDisplay,
                        fuelConsumed = consumed,
                        durationMicros = elapsedMicros,
                        recordedCalls = perCallLog.toList(),
                    )
                }
                is ChasmResult.Error -> SmokeCallOutcome(
                    exportName = exportName,
                    ok = false,
                    argsDisplay = argsDisplay,
                    fuelConsumed = consumed,
                    durationMicros = elapsedMicros,
                    recordedCalls = perCallLog.toList(),
                    error = callResult.error.error,
                )
            }
        }

        val exportNames = exportedList.map { it.name }.toSet()
        val effectiveMaxInitFuel = maxInitFuel ?: exportFuelBudgets["_initialize"]
        var initOutcome: SmokeCallOutcome? = null
        if (invokeInitialize && "_initialize" in exportNames) {
            val outcome = runCall("_initialize", emptyList(), "", fuelBudgetPerCall)
            initOutcome = outcome
            if (!outcome.ok) {
                errors.add("Reactor '_initialize' failed: ${outcome.error}")
            } else if (effectiveMaxInitFuel != null && outcome.fuelConsumed > effectiveMaxInitFuel) {
                errors.add(
                    "Reactor '_initialize' consumed ${outcome.fuelConsumed} fuel, exceeding budget of $effectiveMaxInitFuel.",
                )
            }
        }

        val totalInitFuel = instantiateFuel + (initOutcome?.fuelConsumed ?: 0L)
        if (errors.isEmpty() && effectiveMaxInitFuel != null && totalInitFuel > effectiveMaxInitFuel) {
            errors.add("Startup (instantiate + _initialize) consumed $totalInitFuel fuel, exceeding budget of $effectiveMaxInitFuel.")
        }

        val callOutcomes = mutableListOf<SmokeCallOutcome>()
        if (errors.isEmpty()) {
            for (spec in smokeCalls) {
                val typedArgs = spec.effectiveArgs()
                val argsDisplay = typedArgs.joinToString(", ") { it.format() }
                if (spec.exportName !in exportNames) {
                    val outcome = SmokeCallOutcome(spec.exportName, ok = false, argsDisplay = argsDisplay, error = "Export not found")
                    callOutcomes.add(outcome)
                    errors.add("Smoke call failed: export '${spec.exportName}' not found.")
                    continue
                }
                val args = typedArgs.map { it.toExecutionValue() }
                val rawOutcome = runCall(spec.exportName, args, argsDisplay, fuelBudgetPerCall)
                val effectiveMaxFuel = spec.maxFuel ?: exportFuelBudgets[spec.exportName]
                val finalOutcome = if (spec.expectTrap) {
                    if (rawOutcome.ok) {
                        errors.add(
                            "Smoke call '${spec.exportName}($argsDisplay)' succeeded with ${rawOutcome.returnDisplay ?: "void"}, expected a trap.",
                        )
                        rawOutcome.copy(ok = false, error = "Expected a trap")
                    } else {
                        val callErrors = evaluateHostCallExpectations(
                            scopeLabel = "Smoke call '${spec.exportName}($argsDisplay)'",
                            recorded = rawOutcome.recordedCalls,
                            expectations = spec.expectedHostCalls,
                            errors = errors,
                        )
                        if (callErrors.isEmpty()) {
                            rawOutcome.copy(ok = true, trappedAsExpected = true, trapReason = rawOutcome.error, error = null)
                        } else {
                            rawOutcome.copy(ok = false, trappedAsExpected = true, trapReason = rawOutcome.error, error = callErrors.joinToString(" "))
                        }
                    }
                } else if (!rawOutcome.ok) {
                    errors.add("Smoke call '${spec.exportName}($argsDisplay)' failed: ${rawOutcome.error}")
                    rawOutcome
                } else {
                    val callErrors = mutableListOf<String>()
                    val expected = spec.effectiveExpected()
                    if (expected != null && rawOutcome.returnDisplay != expected.format()) {
                        val detail = "returned ${rawOutcome.returnDisplay ?: "void"}, expected ${expected.format()}."
                        callErrors.add(detail)
                        errors.add("Smoke call '${spec.exportName}($argsDisplay)' $detail")
                    }
                    if (effectiveMaxFuel != null && rawOutcome.fuelConsumed > effectiveMaxFuel) {
                        val detail = "consumed ${rawOutcome.fuelConsumed} fuel, exceeding budget of $effectiveMaxFuel."
                        callErrors.add(detail)
                        errors.add("Smoke call '${spec.exportName}($argsDisplay)' $detail")
                    }
                    callErrors.addAll(
                        evaluateHostCallExpectations(
                            scopeLabel = "Smoke call '${spec.exportName}($argsDisplay)'",
                            recorded = rawOutcome.recordedCalls,
                            expectations = spec.expectedHostCalls,
                            errors = errors,
                        ),
                    )
                    if (callErrors.isEmpty()) {
                        rawOutcome
                    } else {
                        rawOutcome.copy(ok = false, error = callErrors.joinToString(" "))
                    }
                }
                callOutcomes.add(finalOutcome)
            }
        }

        if (expectedHostCalls.isNotEmpty() && errors.isEmpty()) {
            evaluateHostCallExpectations(
                scopeLabel = "Verification run",
                recorded = allRecordedCalls,
                expectations = expectedHostCalls,
                errors = errors,
            )
        }

        return ChasmVerificationResult(
            decoded = true,
            validated = true,
            instantiated = true,
            instantiateFuelConsumed = instantiateFuel,
            instantiateDurationMicros = instantiateMicros,
            initOutcome = initOutcome,
            callOutcomes = callOutcomes,
            recordedCalls = allRecordedCalls.toList(),
            stdoutLines = stdoutLines,
            stderrLines = stderrLines,
            stubbedImports = stubbedImports,
            errors = errors,
        )
    }

    private fun consumedFuel(store: Store, budget: Long): Long {
        val remaining = (remainingFuel(store) as? ChasmResult.Success)?.result ?: 0L
        return (budget - remaining).coerceAtLeast(0L)
    }

    private fun WasmValue.toExecutionValue(): ExecutionValue = when (this) {
        is WasmValue.I32 -> NumberValue.I32(value)
        is WasmValue.I64 -> NumberValue.I64(value)
        is WasmValue.F32 -> NumberValue.F32(value)
        is WasmValue.F64 -> NumberValue.F64(value)
    }

    private fun ExecutionValue.toWasmValue(): WasmValue? = when (this) {
        is NumberValue.I32 -> WasmValue.I32(value)
        is NumberValue.I64 -> WasmValue.I64(value)
        is NumberValue.F32 -> WasmValue.F32(value)
        is NumberValue.F64 -> WasmValue.F64(value)
        else -> null
    }

    private fun wrapRecording(
        qualifiedName: String,
        paramTypes: List<ValueType>,
        store: Store,
        memoryHolder: Array<Memory?>,
        slicesToCapture: List<Pair<Int, Int>>,
        allCalls: MutableList<RecordedHostCall>,
        activeCallHolder: Array<MutableList<RecordedHostCall>?>,
        delegate: HostFunction,
    ): HostFunction = HostFunction { params, results ->
        val args = List(paramTypes.size) { index ->
            val type = paramTypes[index]
            if (type is ValueType.Number) {
                when (type.numberType) {
                    NumberType.I32 -> WasmValue.I32(params.readI32(index))
                    NumberType.I64 -> WasmValue.I64(params.readI64(index))
                    NumberType.F32 -> WasmValue.F32(params.readF32(index))
                    NumberType.F64 -> WasmValue.F64(params.readF64(index))
                }
            } else {
                null
            }
        }
        val capturedSlices = if (slicesToCapture.isEmpty()) {
            emptyList()
        } else {
            val mem = memoryHolder[0]
            buildList {
                for ((ptrIdx, lenIdx) in slicesToCapture) {
                    if (paramTypes.isI32At(ptrIdx) && paramTypes.isI32At(lenIdx) && mem != null) {
                        val ptr = params.readI32(ptrIdx)
                        val len = params.readI32(lenIdx)
                        if (ptr >= 0 && len in 0..1_048_576) {
                            val buf = ByteArray(len)
                            val ok = len == 0 || readBytes(store, mem, buf, ptr, len) is ChasmResult.Success
                            if (ok) {
                                add(CapturedMemorySlice(ptrIdx, lenIdx, buf))
                            }
                        }
                    }
                }
            }
        }
        val record = RecordedHostCall(qualifiedName, args, capturedSlices)
        allCalls.add(record)
        activeCallHolder[0]?.add(record)
        with(delegate) { invoke(params, results) }
    }

    private fun evaluateHostCallExpectations(
        scopeLabel: String,
        recorded: List<RecordedHostCall>,
        expectations: List<ExpectedHostCall>,
        errors: MutableList<String>,
    ): List<String> {
        if (expectations.isEmpty()) return emptyList()
        val localErrors = mutableListOf<String>()
        for (exp in expectations) {
            val matches = recorded.count { call -> matchesExpectation(call, exp) }
            val expectedCount = exp.expectedCount
            val mismatch = when {
                expectedCount != null && matches != expectedCount ->
                    "expected ${exp.formatMatcher()} $expectedCount time(s), observed $matches."
                expectedCount == null && matches < 1 ->
                    "expected ${exp.formatMatcher()} at least once, observed 0."
                else -> null
            }
            if (mismatch != null) {
                val observedForImport = recorded.filter { it.qualifiedImportName == exp.qualifiedImportName }
                val suffix = if (observedForImport.isEmpty()) {
                    ""
                } else {
                    " Recorded: ${observedForImport.joinToString("; ") { it.format() }}."
                }
                val detail = "$mismatch$suffix"
                localErrors.add(detail)
                errors.add("$scopeLabel $detail")
            }
        }
        return localErrors
    }

    private fun matchesExpectation(call: RecordedHostCall, exp: ExpectedHostCall): Boolean {
        if (call.qualifiedImportName != exp.qualifiedImportName) return false
        val expectedArgs = exp.expectedArgs
        if (expectedArgs != null) {
            if (call.args.size != expectedArgs.size) return false
            for (i in expectedArgs.indices) {
                val expected = expectedArgs[i] ?: continue
                val actual = call.args[i] ?: return false
                if (actual.format() != expected.format()) return false
            }
        }
        val expectedBytes = exp.expectedBytes
        if (expectedBytes != null) {
            val slice = call.memorySlices.firstOrNull {
                it.ptrParamIndex == exp.ptrParamIndex && it.lenParamIndex == exp.lenParamIndex
            } ?: return false
            if (!slice.bytes.contentEquals(expectedBytes)) return false
        }
        return true
    }

    private fun List<ValueType>.isI32At(index: Int): Boolean {
        val type = getOrNull(index) as? ValueType.Number ?: return false
        return type.numberType == NumberType.I32
    }

    private fun validateMemoryWriteSpecs(
        qualifiedName: String,
        specs: List<MockMemoryWrite>,
        paramTypes: List<ValueType>,
        resultTypes: List<ValueType>,
        signatureText: String,
    ): List<String> {
        val errors = mutableListOf<String>()
        for (spec in specs) {
            if (!paramTypes.isI32At(spec.ptrParamIndex)) {
                errors.add(
                    "Mock memory write for import '$qualifiedName' requires an i32 ptrParamIndex ${spec.ptrParamIndex}, " +
                        "but import signature is '$signatureText'.",
                )
            }
            val capIdx = spec.capParamIndex
            if (capIdx != null && !paramTypes.isI32At(capIdx)) {
                errors.add(
                    "Mock memory write for import '$qualifiedName' requires an i32 capParamIndex $capIdx, " +
                        "but import signature is '$signatureText'.",
                )
            }
        }
        if (resultTypes.any { it !is ValueType.Number }) {
            errors.add(
                "Mock memory write for import '$qualifiedName' requires numeric or void results, " +
                    "but import signature is '$signatureText'.",
            )
        }
        return errors
    }

    private fun buildMemoryWriteStub(
        store: Store,
        memoryHolder: Array<Memory?>,
        specs: List<MockMemoryWrite>,
        paramTypes: List<ValueType>,
        resultTypes: List<ValueType>,
    ): HostFunction {
        var callIndex = 0
        return HostFunction { params, results ->
            val spec = specs[callIndex.coerceAtMost(specs.lastIndex)]
            callIndex++
            val capIdx = spec.capParamIndex
            if (!paramTypes.isI32At(spec.ptrParamIndex) || (capIdx != null && !paramTypes.isI32At(capIdx))) {
                return@HostFunction
            }
            val mem = memoryHolder[0]
            val ptr = params.readI32(spec.ptrParamIndex)
            val cap = capIdx?.let { params.readI32(it) } ?: spec.bytes.size
            val count = spec.bytes.size.coerceAtMost(cap.coerceAtLeast(0))
            val slice = if (count == spec.bytes.size) spec.bytes else spec.bytes.copyOf(count)
            val wroteOk = mem != null && writeBytes(store, mem, ptr, slice) is ChasmResult.Success
            if (resultTypes.isNotEmpty()) {
                val first = resultTypes[0]
                if (first is ValueType.Number) {
                    val code = spec.returnI32 ?: if (wroteOk) count else -1
                    when (first.numberType) {
                        NumberType.I32 -> results.writeI32(0, code)
                        NumberType.I64 -> results.writeI64(0, code.toLong())
                        NumberType.F32 -> results.writeF32(0, code.toFloat())
                        NumberType.F64 -> results.writeF64(0, code.toDouble())
                    }
                }
            }
        }
    }

    private fun buildNumericStub(
        qualifiedName: String,
        resultTypes: List<ValueType>,
        mockI32: Map<String, Int>,
        mockI64: Map<String, Long>,
    ): HostFunction? {
        if (resultTypes.any { it !is ValueType.Number }) return null
        return HostFunction { _, results ->
            for (index in resultTypes.indices) {
                val numberType = (resultTypes[index] as ValueType.Number).numberType
                when (numberType) {
                    NumberType.I32 -> results.writeI32(index, if (index == 0) mockI32[qualifiedName] ?: 0 else 0)
                    NumberType.I64 -> results.writeI64(index, if (index == 0) mockI64[qualifiedName] ?: 0L else 0L)
                    NumberType.F32 -> results.writeF32(index, 0f)
                    NumberType.F64 -> results.writeF64(index, 0.0)
                }
            }
        }
    }

    private class ProcExitSignal(val code: Int) : RuntimeException("proc_exit($code)")

    private fun buildSafeWasiFunction(
        name: String,
        store: Store,
        memoryHolder: Array<Memory?>,
        stdoutLines: MutableList<String>,
        stderrLines: MutableList<String>,
    ): HostFunction? {
        fun writeI32Mem(offset: Int, value: Int): Boolean {
            val mem = memoryHolder[0] ?: return false
            val data = byteArrayOf(
                (value and 0xFF).toByte(),
                ((value ushr 8) and 0xFF).toByte(),
                ((value ushr 16) and 0xFF).toByte(),
                ((value ushr 24) and 0xFF).toByte(),
            )
            return writeBytes(store, mem, offset, data) is ChasmResult.Success
        }

        fun writeI64Mem(offset: Int, value: Long): Boolean {
            val mem = memoryHolder[0] ?: return false
            val data = ByteArray(8) { i -> ((value ushr (i * 8)) and 0xFFL).toByte() }
            return writeBytes(store, mem, offset, data) is ChasmResult.Success
        }

        fun readMem(offset: Int, length: Int): ByteArray? {
            if (offset < 0 || length < 0 || length > 1_048_576) return null
            val mem = memoryHolder[0] ?: return null
            if (length == 0) return ByteArray(0)
            val buf = ByteArray(length)
            return if (readBytes(store, mem, buf, offset, length) is ChasmResult.Success) buf else null
        }

        return when (name) {
            "clock_res_get" -> HostFunction { params, results ->
                val ok = writeI64Mem(params.readI32(1), 1L)
                results.writeI32(0, if (ok) 0 else 21)
            }
            "clock_time_get" -> HostFunction { params, results ->
                val ok = writeI64Mem(params.readI32(2), 1_700_000_000_000_000_000L)
                results.writeI32(0, if (ok) 0 else 21)
            }
            "random_get" -> HostFunction { params, results ->
                val ptr = params.readI32(0)
                val len = params.readI32(1)
                val mem = memoryHolder[0]
                if (mem == null || len < 0 || len > 65_536) {
                    results.writeI32(0, 28)
                } else {
                    val data = ByteArray(len) { i -> (i * 31 + 7).toByte() }
                    results.writeI32(0, if (writeBytes(store, mem, ptr, data) is ChasmResult.Success) 0 else 21)
                }
            }
            "fd_write" -> HostFunction { params, results ->
                val fd = params.readI32(0)
                val iovsPtr = params.readI32(1)
                val iovsLen = params.readI32(2)
                val nwrittenPtr = params.readI32(3)
                if (fd != 1 && fd != 2) {
                    results.writeI32(0, 8) // EBADF
                    return@HostFunction
                }
                val desc = readMem(iovsPtr, iovsLen * 8)
                if (desc == null) {
                    results.writeI32(0, 21)
                    return@HostFunction
                }
                var total = 0
                val text = StringBuilder()
                for (i in 0 until iovsLen) {
                    val base = i * 8
                    val slicePtr = (desc[base].toInt() and 0xFF) or
                        ((desc[base + 1].toInt() and 0xFF) shl 8) or
                        ((desc[base + 2].toInt() and 0xFF) shl 16) or
                        ((desc[base + 3].toInt() and 0xFF) shl 24)
                    val sliceLen = (desc[base + 4].toInt() and 0xFF) or
                        ((desc[base + 5].toInt() and 0xFF) shl 8) or
                        ((desc[base + 6].toInt() and 0xFF) shl 16) or
                        ((desc[base + 7].toInt() and 0xFF) shl 24)
                    val bytes = readMem(slicePtr, sliceLen)
                    if (bytes == null) {
                        results.writeI32(0, 21)
                        return@HostFunction
                    }
                    text.append(String(bytes, Charsets.UTF_8))
                    total += sliceLen
                }
                if (!writeI32Mem(nwrittenPtr, total)) {
                    results.writeI32(0, 21)
                    return@HostFunction
                }
                val target = if (fd == 1) stdoutLines else stderrLines
                for (line in text.toString().replace("\r\n", "\n").split('\n')) {
                    if (line.isNotEmpty() && target.size < 256) target.add(line)
                }
                results.writeI32(0, 0)
            }
            "args_sizes_get", "environ_sizes_get" -> HostFunction { params, results ->
                val ok = writeI32Mem(params.readI32(0), 0) && writeI32Mem(params.readI32(1), 0)
                results.writeI32(0, if (ok) 0 else 21)
            }
            "args_get", "environ_get", "sched_yield" -> HostFunction { _, results ->
                results.writeI32(0, 0)
            }
            "fd_fdstat_get" -> HostFunction { params, results ->
                val fd = params.readI32(0)
                val outPtr = params.readI32(1)
                val mem = memoryHolder[0]
                if (fd != 1 && fd != 2) {
                    results.writeI32(0, 8)
                } else if (mem == null) {
                    results.writeI32(0, 21)
                } else {
                    val stat = ByteArray(24)
                    stat[0] = 2 // CHARACTER_DEVICE
                    stat[8] = (1 shl 6).toByte() // RIGHT_FD_WRITE
                    results.writeI32(0, if (writeBytes(store, mem, outPtr, stat) is ChasmResult.Success) 0 else 21)
                }
            }
            "fd_read" -> HostFunction { params, results ->
                if (params.readI32(0) != 0) {
                    results.writeI32(0, 8)
                } else {
                    results.writeI32(0, if (writeI32Mem(params.readI32(3), 0)) 0 else 21)
                }
            }
            "fd_prestat_get", "fd_prestat_dir_name", "fd_close" -> HostFunction { _, results ->
                results.writeI32(0, 8)
            }
            "fd_seek" -> HostFunction { params, results ->
                val fd = params.readI32(0)
                results.writeI32(0, if (fd in 0..2) 70 else 8)
            }
            "path_open" -> HostFunction { _, results ->
                results.writeI32(0, 63) // EPERM
            }
            "poll_oneoff" -> HostFunction { _, results ->
                results.writeI32(0, 52) // ENOSYS
            }
            "proc_exit" -> HostFunction { params, _ ->
                throw ProcExitSignal(params.readI32(0))
            }
            else -> null
        }
    }
}
