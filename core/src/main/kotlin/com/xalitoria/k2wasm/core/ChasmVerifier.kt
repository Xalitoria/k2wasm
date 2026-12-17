package com.xalitoria.k2wasm.core

import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.config.StoreConfig
import io.github.charlietap.chasm.embedding.error.ChasmError
import io.github.charlietap.chasm.embedding.error.TrapReason
import io.github.charlietap.chasm.embedding.addFuel
import io.github.charlietap.chasm.embedding.exports
import io.github.charlietap.chasm.embedding.function
import io.github.charlietap.chasm.embedding.instance
import io.github.charlietap.chasm.embedding.invoke
import io.github.charlietap.chasm.embedding.memory
import io.github.charlietap.chasm.embedding.memory.readBytes
import io.github.charlietap.chasm.embedding.memory.writeBytes
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.remainingFuel
import io.github.charlietap.chasm.embedding.resetFuel
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.Import
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Memory
import io.github.charlietap.chasm.embedding.shapes.Module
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
public sealed interface WasmValue : Serializable {
    public fun format(): String

    public data class I32(val value: Int) : WasmValue {
        override fun format(): String = value.toString()
    }

    public data class I64(val value: Long) : WasmValue {
        override fun format(): String = "${value}L"
    }

    public data class F32(val value: Float) : WasmValue {
        override fun format(): String = "${value}f"
    }

    public data class F64(val value: Double) : WasmValue {
        override fun format(): String = value.toString()
    }
}

/** Host-agnostic accessor for guest linear memory supplied to [CustomHostImport] callbacks. */
public interface GuestMemoryAccess {
    /** Reads [length] bytes starting at [offset], returning `null` if out of bounds or invalid. */
    public fun read(offset: Int, length: Int): ByteArray?

    /** Writes [bytes] starting at [offset], returning `false` if out of bounds or invalid. */
    public fun write(offset: Int, bytes: ByteArray): Boolean
}

/**
 * Host-agnostic callback for binding stateful, argument-dependent, or multi-value mock host imports
 * in [ChasmVerifier] without exposing Chasm's internal types.
 */
public fun interface CustomHostImport {
    public fun invoke(args: List<WasmValue?>, memory: GuestMemoryAccess?): List<WasmValue>
}

/**
 * Configures a mock host import that writes [bytes] into the guest module's linear memory at the
 * pointer passed in [ptrParamIndex] (clamped by [capParamIndex] when set) and optionally returns
 * [returnI32] (defaults to the number of bytes written when the import returns `i32`).
 */
public data class MockMemoryWrite(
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
public data class HostCallMemoryCapture(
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
public data class CapturedMemorySlice(
    val ptrParamIndex: Int,
    val lenParamIndex: Int,
    val bytes: ByteArray,
) : Serializable {
    public fun toHex(): String = WasmSectionScanner.bytesToHexLower(bytes)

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
public data class RecordedHostCall(
    val qualifiedImportName: String,
    val args: List<WasmValue?> = emptyList(),
    val memorySlices: List<CapturedMemorySlice> = emptyList(),
) : Serializable {
    public fun format(): String {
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
public data class ExpectedHostCall(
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

    public fun formatMatcher(): String {
        val argsText = expectedArgs?.joinToString(", ") { it?.format() ?: "_" } ?: "*"
        val bytesText = expectedBytes?.let { " [${ptrParamIndex}:${lenParamIndex}]=0x${WasmSectionScanner.bytesToHexLower(it)}" } ?: ""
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

/** A single smoke-test invocation executed inside Chasm 2.5.0 during verification. */
public data class SmokeCallSpec(
    val exportName: String,
    val intArgs: List<Int> = emptyList(),
    val expectedI32: Int? = null,
    /**
     * When `true`, expects the call to end in a WebAssembly trap (for example `unreachable`, division
     * by zero, out-of-bounds memory/table/array access, invalid cast/null reference, or call-stack
     * exhaustion) or an uncaught WebAssembly exception (`ThrownException`/`UncaughtException`, so
     * Kotlin `require`/`check`/`throw` assertions stay consistent across `debug`/`balanced`/`fast`
     * and `tiny`/`ultra-tiny`). Fuel exhaustion, host failures (`RuntimeException` or
     * `HostFunctionError`), `proc_exit`, `GuestHeapOutOfMemory`, `Interrupted`, and invocation errors
     * (missing/non-function export or argument mismatch) never satisfy `expectTrap = true`.
     */
    val expectTrap: Boolean = false,
    val maxFuel: Long? = null,
    val wasmArgs: List<WasmValue>? = null,
    val expectedValue: WasmValue? = null,
    val expectedHostCalls: List<ExpectedHostCall> = emptyList(),
) {
    init {
        require(exportName.isNotBlank()) { "SmokeCallSpec exportName must not be blank." }
        require(wasmArgs == null || intArgs.isEmpty()) {
            "SmokeCallSpec '$exportName' cannot specify both intArgs and wasmArgs."
        }
        require(expectedValue == null || expectedI32 == null) {
            "SmokeCallSpec '$exportName' cannot specify both expectedI32 and expectedValue."
        }
        require(maxFuel == null || maxFuel >= 0L) {
            "SmokeCallSpec '$exportName' maxFuel must be >= 0 (got $maxFuel)."
        }
    }

    public fun effectiveArgs(): List<WasmValue> = wasmArgs ?: intArgs.map { WasmValue.I32(it) }
    public fun effectiveExpected(): WasmValue? = expectedValue ?: expectedI32?.let { WasmValue.I32(it) }
}

/** Structured configuration for [ChasmVerifier.verify]. */
public data class ChasmVerificationRequest(
    val instantiateModule: Boolean = true,
    val invokeInitialize: Boolean = true,
    val autoStubHostImports: Boolean = true,
    val mockI32Returns: Map<String, Int> = emptyMap(),
    val mockI64Returns: Map<String, Long> = emptyMap(),
    val mockF32Returns: Map<String, Float> = emptyMap(),
    val mockF64Returns: Map<String, Double> = emptyMap(),
    /** Qualified import names explicitly bound as void (`() -> ()`) stubs (useful when `autoStubHostImports = false`). */
    val mockVoidImports: Set<String> = emptySet(),
    val mockMemoryWrites: List<MockMemoryWrite> = emptyList(),
    val customHostImports: Map<String, CustomHostImport> = emptyMap(),
    /** When `true`, provisions a matching linear memory automatically for an imported `memory` external. */
    val autoProvisionImportedMemory: Boolean = false,
    val memoryCaptures: List<HostCallMemoryCapture> = emptyList(),
    val expectedHostCalls: List<ExpectedHostCall> = emptyList(),
    val exportFuelBudgets: Map<String, Long> = emptyMap(),
    val fuelBudgetPerCall: Long = ChasmVerifier.DEFAULT_FUEL_BUDGET,
    val maxInitFuel: Long? = null,
    val smokeCalls: List<SmokeCallSpec> = emptyList(),
    val memoryExportName: String = "memory",
    val initializeExportName: String = "_initialize",
    /**
     * When `true`, configured mocks, memory captures, or host-call expectations whose qualified
     * import name is absent from the verified module fail verification instead of emitting warnings.
     * Defaults to `false` so imports legitimately eliminated by DCE across profiles do not fail builds.
     */
    val failOnUnusedMocks: Boolean = false,
) {
    init {
        require(fuelBudgetPerCall > 0L) {
            "fuelBudgetPerCall must be > 0 (got $fuelBudgetPerCall)."
        }
        require(maxInitFuel == null || maxInitFuel >= 0L) {
            "maxInitFuel must be >= 0 (got $maxInitFuel)."
        }
        require(memoryExportName.isNotBlank()) { "memoryExportName must not be blank." }
        require(initializeExportName.isNotBlank()) { "initializeExportName must not be blank." }
    }
}

/** Outcome of a single Chasm invocation. */
public data class SmokeCallOutcome(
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
    val fuelExhausted: Boolean = false,
    /**
     * `true` only when the call ended in a WebAssembly runtime trap or uncaught guest WebAssembly
     * exception (excluding fuel exhaustion, host failures, `proc_exit`, `GuestHeapOutOfMemory`,
     * `Interrupted`, and invocation/setup errors such as missing exports or argument mismatches).
     */
    val isTrap: Boolean = false,
    /** `true` when a host import failed (either via an escaping `RuntimeException` or Chasm `HostFunctionError`). */
    val isHostFailure: Boolean = false,
    /** Non-null when the invocation terminated via WASI `proc_exit(code)`. */
    val exitCode: Int? = null,
)

/** Complete Chasm 2.5.0 verification result (decode, validate, instantiate, `_initialize`, smoke calls). */
public data class ChasmVerificationResult(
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
    /** Qualified import names configured in mocks, captures, or expectations that were absent from the module. */
    val unusedMocks: List<String> = emptyList(),
    /** Non-fatal diagnostics (for example unused mocks when `failOnUnusedMocks = false`). */
    val warnings: List<String> = emptyList(),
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
public object ChasmVerifier {
    public const val DEFAULT_FUEL_BUDGET: Long = 10_000_000L
    private const val MAX_FD_WRITE_IOVS: Int = 1_024
    private const val MAX_FD_WRITE_BYTES: Int = 1_048_576
    private const val MAX_CAPTURED_OUTPUT_LINES: Int = 256
    private const val MAX_CAPTURED_OUTPUT_CHARS: Int = 2 * 1_048_576
    private const val MAX_MEMORY_READ_BYTES: Int = 1_048_576

    private val REAL_TRAP_REASONS: Set<TrapReason> = setOf(
        TrapReason.UNREACHABLE,
        TrapReason.MEMORY_OUT_OF_BOUNDS,
        TrapReason.INTEGER_DIVIDE_BY_ZERO,
        TrapReason.INTEGER_OVERFLOW,
        TrapReason.INVALID_CONVERSION,
        TrapReason.TABLE_OUT_OF_BOUNDS,
        TrapReason.INDIRECT_CALL_TYPE_MISMATCH,
        TrapReason.NULL_REFERENCE,
        TrapReason.CAST_FAILURE,
        TrapReason.ARRAY_OUT_OF_BOUNDS,
        TrapReason.CALL_STACK_EXHAUSTED,
        TrapReason.MEMORY_GROW_FAILED,
        TrapReason.TABLE_GROW_FAILED,
        // Uncaught Wasm exceptions represent Kotlin `throw`/`require` in non-trap profiles (debug/balanced/fast).
        TrapReason.UNCAUGHT_EXCEPTION,
    )

    // Chasm 2.5.0 omits `ExecutionError.trap` when `ThrownException` unwinds or `faultIp` is unknown
    // (for example `CallStackExhausted` during initial stack allocation). Match only exact trap names.
    private val KNOWN_TRAP_ERROR_NAMES: Set<String> = setOf(
        "Unreachable",
        "MemoryOperationOutOfBounds",
        "CannotDivideIntegerByZero",
        "IntegerOverflow",
        "ConvertOperationFailed",
        "TableOperationOutOfBounds",
        "IndirectCallHasIncorrectFunctionType",
        "NullReferenceExpected",
        "NonNullReferenceExpected",
        "UnexpectedReferenceValue",
        "IndirectCallOnANonFunctionReference",
        "FailedToCastReference",
        "ArrayOperationOutOfBounds",
        "CallStackExhausted",
        "MemoryGrowFailed",
        "TableGrowFailed",
        "ThrownException",
        "UncaughtException",
    )

    /** Verifies [wasmBytes] using a structured [ChasmVerificationRequest]. */
    public fun verify(wasmBytes: ByteArray, request: ChasmVerificationRequest): ChasmVerificationResult {
        try {
            WasmSectionScanner.validateCoreModuleFraming(wasmBytes)
        } catch (e: MalformedWasmException) {
            return ChasmVerificationResult(
                decoded = false,
                validated = false,
                instantiated = false,
                errors = listOf("Wasm decode failed: ${e.message}"),
            )
        }
        val decoded = try {
            when (val result = module(wasmBytes)) {
                is ChasmResult.Success -> result.result
                is ChasmResult.Error -> return ChasmVerificationResult(
                    decoded = false,
                    validated = false,
                    instantiated = false,
                    errors = listOf("Chasm decode failed: ${result.error.error}"),
                )
            }
        } catch (e: RuntimeException) {
            return ChasmVerificationResult(
                decoded = false,
                validated = false,
                instantiated = false,
                errors = listOf("Chasm decode failed (${e::class.simpleName}): ${e.message ?: "no message"}"),
            )
        }
        val validated = try {
            when (val result = validate(decoded)) {
                is ChasmResult.Success -> result.result
                is ChasmResult.Error -> return ChasmVerificationResult(
                    decoded = true,
                    validated = false,
                    instantiated = false,
                    errors = listOf("Chasm validation failed: ${result.error.error}"),
                )
            }
        } catch (e: RuntimeException) {
            return ChasmVerificationResult(
                decoded = true,
                validated = false,
                instantiated = false,
                errors = listOf("Chasm validation failed (${e::class.simpleName}): ${e.message ?: "no message"}"),
            )
        }
        if (!request.instantiateModule) {
            return ChasmVerificationResult(decoded = true, validated = true, instantiated = false)
        }

        val state = VerificationState(
            store = store(StoreConfig(meterFuel = true)),
            request = request,
        )
        bindAllImports(validated, state)
        if (state.errors.isNotEmpty()) {
            return ChasmVerificationResult(
                decoded = true,
                validated = true,
                instantiated = false,
                stubbedImports = state.stubbedImports,
                unusedMocks = state.unusedMocks,
                warnings = state.warnings,
                errors = state.errors,
            )
        }

        val initExportBudget = request.exportFuelBudgets[request.initializeExportName]
        val effectiveMaxInitFuel = listOfNotNull(request.maxInitFuel, initExportBudget).minOrNull()
        val combinedInitLimit = request.maxInitFuel ?: initExportBudget
        val startupBudget = combinedInitLimit?.let { saturatingPlusOne(it) } ?: request.fuelBudgetPerCall
        addFuel(state.store, startupBudget)

        val instStartNanos = System.nanoTime()
        val wasmInstance = instantiateSafely(validated, state, startupBudget, instStartNanos)
            ?: return ChasmVerificationResult(
                decoded = true,
                validated = true,
                instantiated = false,
                instantiateFuelConsumed = state.instantiateFuel,
                instantiateDurationMicros = state.instantiateMicros,
                stubbedImports = state.stubbedImports,
                unusedMocks = state.unusedMocks,
                warnings = state.warnings,
                stdoutLines = state.stdoutLines,
                stderrLines = state.stderrLines,
                recordedCalls = state.allRecordedCalls.toList(),
                errors = state.errors,
            )
        state.instantiateFuel = consumedFuel(state.store, startupBudget)
        state.instantiateMicros = (System.nanoTime() - instStartNanos) / 1_000.0

        val exportedList = exports(wasmInstance)
        val exportedMemory = exportedList.firstOrNull { it.name == request.memoryExportName }?.value as? Memory
        if (exportedMemory != null) {
            state.memoryHolder[0] = exportedMemory
        }
        if (state.memoryHolder[0] == null && state.importsRequiringMemory.isNotEmpty()) {
            state.errors.add(
                "Module does not export linear memory '${request.memoryExportName}', required by mockBytes/memory capture " +
                    "for: ${state.importsRequiringMemory.sorted().joinToString()}.",
            )
            return state.toResult(instantiated = true, initOutcome = null, callOutcomes = emptyList())
        }

        val exportNames = exportedList.mapTo(HashSet()) { it.name }
        val exportTypes: Map<String, ExternalType> = try {
            validated.exports.associate { it.name to it.type }
        } catch (_: RuntimeException) {
            emptyMap()
        }
        var initOutcome: SmokeCallOutcome? = null
        if (request.invokeInitialize && request.initializeExportName in exportNames) {
            val initCallBudget = effectiveMaxInitFuel?.let { saturatingPlusOne(it) } ?: request.fuelBudgetPerCall
            val outcome = invokeExport(wasmInstance, state, request.initializeExportName, emptyList(), "", initCallBudget)
            initOutcome = outcome
            if (effectiveMaxInitFuel != null && outcome.fuelExhausted) {
                state.errors.add(
                    "Reactor '${request.initializeExportName}' consumed ${outcome.fuelConsumed} fuel, exceeding budget of $effectiveMaxInitFuel.",
                )
            } else if (!outcome.ok) {
                state.errors.add("Reactor '${request.initializeExportName}' failed: ${outcome.error}")
            } else if (effectiveMaxInitFuel != null && outcome.fuelConsumed > effectiveMaxInitFuel) {
                state.errors.add(
                    "Reactor '${request.initializeExportName}' consumed ${outcome.fuelConsumed} fuel, exceeding budget of $effectiveMaxInitFuel.",
                )
            }
        }

        val totalInitFuel = state.instantiateFuel + (initOutcome?.fuelConsumed ?: 0L)
        if (state.errors.isEmpty() && combinedInitLimit != null && totalInitFuel > combinedInitLimit) {
            state.errors.add(
                "Startup (instantiate + ${request.initializeExportName}) consumed $totalInitFuel fuel, exceeding budget of $combinedInitLimit.",
            )
        }

        val callOutcomes = mutableListOf<SmokeCallOutcome>()
        if (state.errors.isEmpty()) {
            for (spec in request.smokeCalls) {
                callOutcomes.add(executeSmokeCall(wasmInstance, exportNames, exportTypes, state, spec))
            }
        }

        if (request.expectedHostCalls.isNotEmpty() && state.errors.isEmpty()) {
            evaluateHostCallExpectations(
                scopeLabel = "Verification run",
                recorded = state.allRecordedCalls,
                expectations = request.expectedHostCalls,
                errors = state.errors,
            )
        }

        return state.toResult(instantiated = true, initOutcome = initOutcome, callOutcomes = callOutcomes)
    }

    public fun verify(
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
    ): ChasmVerificationResult = verify(
        wasmBytes = wasmBytes,
        request = ChasmVerificationRequest(
            instantiateModule = instantiateModule,
            invokeInitialize = invokeInitialize,
            autoStubHostImports = autoStubHostImports,
            mockI32Returns = mockI32Returns,
            mockI64Returns = mockI64Returns,
            mockMemoryWrites = mockMemoryWrites,
            memoryCaptures = memoryCaptures,
            expectedHostCalls = expectedHostCalls,
            exportFuelBudgets = exportFuelBudgets,
            fuelBudgetPerCall = fuelBudgetPerCall,
            maxInitFuel = maxInitFuel,
            smokeCalls = smokeCalls,
        ),
    )

    private class VerificationState(
        val store: Store,
        val request: ChasmVerificationRequest,
    ) {
        val memoryHolder: Array<Memory?> = arrayOfNulls(1)
        val stdoutLines: MutableList<String> = mutableListOf()
        val stderrLines: MutableList<String> = mutableListOf()
        var capturedOutputChars: Int = 0
        val stubbedImports: MutableList<String> = mutableListOf()
        val unusedMocks: MutableList<String> = mutableListOf()
        val warnings: MutableList<String> = mutableListOf()
        val boundImports: MutableList<Import> = mutableListOf()
        val allRecordedCalls: MutableList<RecordedHostCall> = mutableListOf()
        val activeCallLogHolder: Array<MutableList<RecordedHostCall>?> = arrayOfNulls(1)
        val importsRequiringMemory: MutableSet<String> = LinkedHashSet()
        val errors: MutableList<String> = mutableListOf()
        var instantiateFuel: Long = 0L
        var instantiateMicros: Double = 0.0

        val guestMemoryAccess: GuestMemoryAccess = object : GuestMemoryAccess {
            override fun read(offset: Int, length: Int): ByteArray? {
                if (offset < 0 || length < 0 || length > MAX_MEMORY_READ_BYTES) return null
                val mem = memoryHolder[0] ?: return null
                if (length == 0) return ByteArray(0)
                val buf = ByteArray(length)
                return if (readBytes(store, mem, buf, offset, length) is ChasmResult.Success) buf else null
            }

            override fun write(offset: Int, bytes: ByteArray): Boolean {
                if (offset < 0 || bytes.size > MAX_MEMORY_READ_BYTES) return false
                val mem = memoryHolder[0] ?: return false
                if (bytes.isEmpty()) return true
                return writeBytes(store, mem, offset, bytes) is ChasmResult.Success
            }
        }

        fun toResult(
            instantiated: Boolean,
            initOutcome: SmokeCallOutcome?,
            callOutcomes: List<SmokeCallOutcome>,
        ): ChasmVerificationResult = ChasmVerificationResult(
            decoded = true,
            validated = true,
            instantiated = instantiated,
            instantiateFuelConsumed = instantiateFuel,
            instantiateDurationMicros = instantiateMicros,
            initOutcome = initOutcome,
            callOutcomes = callOutcomes,
            recordedCalls = allRecordedCalls.toList(),
            stdoutLines = stdoutLines,
            stderrLines = stderrLines,
            stubbedImports = stubbedImports,
            unusedMocks = unusedMocks,
            warnings = warnings,
            errors = errors,
        )
    }

    private fun collectCapturesByImport(request: ChasmVerificationRequest): Map<String, List<Pair<Int, Int>>> {
        val captures = LinkedHashMap<String, MutableSet<Pair<Int, Int>>>()
        fun add(name: String, ptrIdx: Int, lenIdx: Int) {
            captures.getOrPut(name) { LinkedHashSet() }.add(ptrIdx to lenIdx)
        }
        for (cap in request.memoryCaptures) add(cap.qualifiedImportName, cap.ptrParamIndex, cap.lenParamIndex)
        for (exp in request.expectedHostCalls) {
            if (exp.ptrParamIndex != null && exp.lenParamIndex != null) add(exp.qualifiedImportName, exp.ptrParamIndex, exp.lenParamIndex)
        }
        for (spec in request.smokeCalls) {
            for (exp in spec.expectedHostCalls) {
                if (exp.ptrParamIndex != null && exp.lenParamIndex != null) add(exp.qualifiedImportName, exp.ptrParamIndex, exp.lenParamIndex)
            }
        }
        return captures.mapValues { (_, set) -> set.toList() }
    }

    private fun bindAllImports(validated: Module, state: VerificationState) {
        val request = state.request
        val capturesByImport = collectCapturesByImport(request)
        val memoryWritesByImport = request.mockMemoryWrites.groupBy { it.qualifiedImportName }

        for (imp in validated.imports) {
            val qualified = "${imp.moduleName}.${imp.entityName}"
            val externalType = imp.type
            if (externalType is ExternalType.Memory && request.autoProvisionImportedMemory) {
                val allocated = memory(state.store, externalType.memoryType)
                if (state.memoryHolder[0] == null) state.memoryHolder[0] = allocated
                state.boundImports.add(Import(imp.moduleName, imp.entityName, allocated))
                state.stubbedImports.add(qualified)
                continue
            }
            if (externalType !is ExternalType.Function) {
                val hint = if (externalType is ExternalType.Memory) " (set autoProvisionImportedMemory = true to provision it)" else ""
                state.errors.add("Cannot auto-stub non-function import '$qualified'$hint.")
                continue
            }

            val fnType = externalType.functionType
            val paramTypes = fnType.params.types
            val resultTypes = fnType.results.types
            val signatureText = WasmBinaryInspector.formatFunctionType(fnType)
            val slicesToCapture = capturesByImport[qualified].orEmpty()
            var captureInvalid = false
            for ((ptrIdx, lenIdx) in slicesToCapture) {
                if (!paramTypes.isI32At(ptrIdx) || !paramTypes.isI32At(lenIdx)) {
                    state.errors.add(
                        "Memory capture for import '$qualified' requires i32 parameter indices ($ptrIdx, $lenIdx), " +
                            "but import signature is '$signatureText'.",
                    )
                    captureInvalid = true
                }
            }
            if (captureInvalid) continue
            if (slicesToCapture.isNotEmpty()) {
                state.importsRequiringMemory.add(qualified)
            }

            val customHandler = request.customHostImports[qualified]
            val writeSpecs = memoryWritesByImport[qualified]?.takeIf { it.isNotEmpty() }
            val explicitMockCount = listOf(
                qualified in request.mockI32Returns,
                qualified in request.mockI64Returns,
                qualified in request.mockF32Returns,
                qualified in request.mockF64Returns,
                qualified in request.mockVoidImports,
            ).count { it }
            val totalConfiguredMocks = explicitMockCount +
                (if (customHandler != null) 1 else 0) +
                (if (writeSpecs != null) 1 else 0)
            if (totalConfiguredMocks > 1) {
                state.errors.add("Conflicting mock entries configured for import '$qualified'; specify at most one.")
                continue
            }
            val expectedWasiSig = if (imp.moduleName == "wasi_snapshot_preview1") {
                WasmContract.SAFE_WASI_PREVIEW1_SIGNATURES[imp.entityName]
            } else {
                null
            }

            // Explicit user mocks override default WASI stubs.
            val delegateFn: HostFunction = when {
                customHandler != null -> {
                    buildCustomHostFunction(qualified, paramTypes, resultTypes, state, customHandler)
                }
                writeSpecs != null -> {
                    val writeErrors = validateMemoryWriteSpecs(qualified, writeSpecs, paramTypes, resultTypes, signatureText)
                    if (writeErrors.isNotEmpty()) {
                        state.errors.addAll(writeErrors)
                        continue
                    }
                    state.importsRequiringMemory.add(qualified)
                    buildMemoryWriteStub(state.store, state.memoryHolder, writeSpecs, paramTypes, resultTypes)
                }
                explicitMockCount == 1 -> {
                    val mockError = validateExplicitMock(qualified, resultTypes, signatureText, request)
                    if (mockError != null) {
                        state.errors.add(mockError)
                        continue
                    }
                    buildNumericStub(qualified, resultTypes, request) ?: run {
                        state.errors.add("Cannot mock import '$qualified' returning non-numeric value types ('$signatureText').")
                        continue
                    }
                }
                expectedWasiSig != null -> {
                    if (signatureText != expectedWasiSig) {
                        state.errors.add("WASI import '$qualified' has signature '$signatureText', expected '$expectedWasiSig'.")
                        continue
                    }
                    buildSafeWasiFunction(imp.entityName, state)
                        ?: error("Missing safe WASI stub for '${imp.entityName}'.")
                }
                else -> {
                    if (!request.autoStubHostImports) {
                        state.errors.add("Unbound host import '$qualified' (enable autoStubHostImports or provide a mock).")
                        continue
                    }
                    buildNumericStub(qualified, resultTypes, request) ?: run {
                        state.errors.add("Cannot auto-stub import '$qualified' returning non-numeric value types ('$signatureText').")
                        continue
                    }
                }
            }
            val recordedFn = wrapRecording(
                qualifiedName = qualified,
                paramTypes = paramTypes,
                state = state,
                slicesToCapture = slicesToCapture,
                delegate = delegateFn,
            )
            state.boundImports.add(Import(imp.moduleName, imp.entityName, function(state.store, fnType, recordedFn)))
            state.stubbedImports.add(qualified)
        }

        // Report configured mocks, captures, or expectations targeting imports absent from the final module.
        val presentImports = validated.imports.mapTo(LinkedHashSet()) { "${it.moduleName}.${it.entityName}" }
        val configuredNames = sortedSetOf<String>().apply {
            addAll(request.mockI32Returns.keys)
            addAll(request.mockI64Returns.keys)
            addAll(request.mockF32Returns.keys)
            addAll(request.mockF64Returns.keys)
            addAll(request.mockVoidImports)
            addAll(request.customHostImports.keys)
            request.mockMemoryWrites.forEach { add(it.qualifiedImportName) }
            request.memoryCaptures.forEach { add(it.qualifiedImportName) }
            request.expectedHostCalls.forEach { add(it.qualifiedImportName) }
            request.smokeCalls.forEach { spec -> spec.expectedHostCalls.forEach { add(it.qualifiedImportName) } }
        }
        val missing = configuredNames.filterNot { it in presentImports }
        if (missing.isNotEmpty()) {
            state.unusedMocks.addAll(missing)
            val available = if (presentImports.isEmpty()) "none" else presentImports.sorted().joinToString()
            val message = "Configured mock/capture/expectation targets absent import(s): ${missing.joinToString()} " +
                "(may be eliminated by DCE or misspelled; module imports: $available)."
            if (request.failOnUnusedMocks) {
                state.errors.add(message)
            } else {
                state.warnings.add(message)
            }
        }
    }

    private fun validateExplicitMock(
        qualified: String,
        resultTypes: List<ValueType>,
        signatureText: String,
        request: ChasmVerificationRequest,
    ): String? {
        val first = (resultTypes.firstOrNull() as? ValueType.Number)?.numberType
        return when {
            qualified in request.mockVoidImports ->
                if (resultTypes.isEmpty()) null else "mockVoid configured for '$qualified', but signature is '$signatureText'."
            qualified in request.mockI32Returns ->
                if (first == NumberType.I32) null else "mockI32 configured for '$qualified', but signature is '$signatureText'."
            qualified in request.mockI64Returns ->
                if (first == NumberType.I64) null else "mockI64 configured for '$qualified', but signature is '$signatureText'."
            qualified in request.mockF32Returns ->
                if (first == NumberType.F32) null else "mockF32 configured for '$qualified', but signature is '$signatureText'."
            qualified in request.mockF64Returns ->
                if (first == NumberType.F64) null else "mockF64 configured for '$qualified', but signature is '$signatureText'."
            else -> null
        }
    }

    private fun instantiateSafely(
        validated: Module,
        state: VerificationState,
        budget: Long,
        startNanos: Long,
    ): Instance? {
        return try {
            when (val instResult = instance(state.store, validated, state.boundImports, config = RuntimeConfig(debugInfo = true))) {
                is ChasmResult.Success -> instResult.result
                is ChasmResult.Error -> {
                    state.instantiateFuel = consumedFuel(state.store, budget)
                    state.instantiateMicros = (System.nanoTime() - startNanos) / 1_000.0
                    state.errors.add("Chasm instantiation failed: ${instResult.error.error}")
                    null
                }
            }
        } catch (exit: ProcExitSignal) {
            state.instantiateFuel = consumedFuel(state.store, budget)
            state.instantiateMicros = (System.nanoTime() - startNanos) / 1_000.0
            state.errors.add("Chasm instantiation exited via proc_exit(${exit.code}).")
            null
        } catch (e: RuntimeException) {
            state.instantiateFuel = consumedFuel(state.store, budget)
            state.instantiateMicros = (System.nanoTime() - startNanos) / 1_000.0
            state.errors.add("Chasm instantiation threw ${e::class.simpleName}: ${e.message ?: "no message"}")
            null
        }
    }

    private fun invokeExport(
        wasmInstance: Instance,
        state: VerificationState,
        exportName: String,
        args: List<ExecutionValue>,
        argsDisplay: String,
        budget: Long,
    ): SmokeCallOutcome {
        resetFuel(state.store)
        addFuel(state.store, budget)
        val perCallLog = mutableListOf<RecordedHostCall>()
        state.activeCallLogHolder[0] = perCallLog
        val startNanos = System.nanoTime()
        val callResult = try {
            invoke(state.store, wasmInstance, exportName, args)
        } catch (exit: ProcExitSignal) {
            val elapsedMicros = (System.nanoTime() - startNanos) / 1_000.0
            val consumed = consumedFuel(state.store, budget)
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
                exitCode = exit.code,
            )
        } catch (e: RuntimeException) {
            val elapsedMicros = (System.nanoTime() - startNanos) / 1_000.0
            val consumed = consumedFuel(state.store, budget)
            return SmokeCallOutcome(
                exportName = exportName,
                ok = false,
                argsDisplay = argsDisplay,
                fuelConsumed = consumed,
                durationMicros = elapsedMicros,
                recordedCalls = perCallLog.toList(),
                error = "Host exception (${e::class.simpleName}): ${e.message ?: "no message"}",
                isHostFailure = true,
            )
        } finally {
            state.activeCallLogHolder[0] = null
        }
        val elapsedMicros = (System.nanoTime() - startNanos) / 1_000.0
        val consumed = consumedFuel(state.store, budget)
        return when (callResult) {
            is ChasmResult.Success -> {
                val results = callResult.result
                val first = results.firstOrNull()
                val i32 = (first as? NumberValue.I32)?.value
                val display = when (results.size) {
                    0 -> null
                    1 -> formatExecutionValue(results[0])
                    else -> results.joinToString(", ", "(", ")") { formatExecutionValue(it) }
                }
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
            is ChasmResult.Error -> {
                val (exhausted, hostFailure, trap) = classifyExecutionError(callResult.error)
                SmokeCallOutcome(
                    exportName = exportName,
                    ok = false,
                    argsDisplay = argsDisplay,
                    fuelConsumed = consumed,
                    durationMicros = elapsedMicros,
                    recordedCalls = perCallLog.toList(),
                    error = callResult.error.error,
                    fuelExhausted = exhausted,
                    isTrap = trap,
                    isHostFailure = hostFailure,
                )
            }
        }
    }

    internal data class ClassifiedExecutionError(
        val fuelExhausted: Boolean,
        val isHostFailure: Boolean,
        val isTrap: Boolean,
    )

    internal fun classifyExecutionError(error: ChasmError.ExecutionError): ClassifiedExecutionError {
        val errText = error.error
        val reason = error.trap?.reason
        val exhausted = reason == TrapReason.FUEL_EXHAUSTED ||
            errText == "FuelExhausted" ||
            errText.contains("FuelExhausted", ignoreCase = true) ||
            errText.contains("out of fuel", ignoreCase = true)
        if (exhausted) return ClassifiedExecutionError(fuelExhausted = true, isHostFailure = false, isTrap = false)
        val hostFailure = reason == TrapReason.HOST_FUNCTION_FAILURE ||
            errText.startsWith("HostFunctionError(") ||
            errText.startsWith("HostFunctionInconsistentWithType(")
        if (hostFailure) return ClassifiedExecutionError(fuelExhausted = false, isHostFailure = true, isTrap = false)
        val isTrap = if (reason != null) {
            reason in REAL_TRAP_REASONS
        } else {
            errText in KNOWN_TRAP_ERROR_NAMES
        }
        return ClassifiedExecutionError(fuelExhausted = false, isHostFailure = false, isTrap = isTrap)
    }

    private fun wasmValueMatchesType(value: WasmValue, expected: ValueType): Boolean {
        val numType = (expected as? ValueType.Number)?.numberType ?: return false
        return when (value) {
            is WasmValue.I32 -> numType == NumberType.I32
            is WasmValue.I64 -> numType == NumberType.I64
            is WasmValue.F32 -> numType == NumberType.F32
            is WasmValue.F64 -> numType == NumberType.F64
        }
    }

    private fun wasmValueTypeName(value: WasmValue): String = when (value) {
        is WasmValue.I32 -> "i32"
        is WasmValue.I64 -> "i64"
        is WasmValue.F32 -> "f32"
        is WasmValue.F64 -> "f64"
    }

    private fun executeSmokeCall(
        wasmInstance: Instance,
        exportNames: Set<String>,
        exportTypes: Map<String, ExternalType>,
        state: VerificationState,
        spec: SmokeCallSpec,
    ): SmokeCallOutcome {
        val typedArgs = spec.effectiveArgs()
        val argsDisplay = typedArgs.joinToString(", ") { it.format() }
        if (spec.exportName !in exportNames) {
            state.errors.add("Smoke call failed: export '${spec.exportName}' not found.")
            return SmokeCallOutcome(spec.exportName, ok = false, argsDisplay = argsDisplay, error = "Export not found")
        }
        val exportType = exportTypes[spec.exportName]
        if (exportType != null && exportType !is ExternalType.Function) {
            val detail = "Export '${spec.exportName}' is not a function (${exportType::class.simpleName ?: "unknown"})."
            state.errors.add("Smoke call failed: $detail")
            return SmokeCallOutcome(spec.exportName, ok = false, argsDisplay = argsDisplay, error = detail)
        }
        if (exportType is ExternalType.Function) {
            val fnType = exportType.functionType
            val params = fnType.params.types
            val sigText = WasmBinaryInspector.formatFunctionType(fnType)
            if (typedArgs.size != params.size) {
                val detail = "passed ${typedArgs.size} argument(s), but export signature is '$sigText'."
                state.errors.add("Smoke call '${spec.exportName}($argsDisplay)' failed: $detail")
                return SmokeCallOutcome(spec.exportName, ok = false, argsDisplay = argsDisplay, error = detail)
            }
            for (idx in typedArgs.indices) {
                if (!wasmValueMatchesType(typedArgs[idx], params[idx])) {
                    val detail = "argument #$idx has type ${wasmValueTypeName(typedArgs[idx])}, expected signature '$sigText'."
                    state.errors.add("Smoke call '${spec.exportName}($argsDisplay)' failed: $detail")
                    return SmokeCallOutcome(spec.exportName, ok = false, argsDisplay = argsDisplay, error = detail)
                }
            }
        }
        val effectiveMaxFuel = spec.maxFuel ?: state.request.exportFuelBudgets[spec.exportName]
        // Seed store fuel with effectiveMaxFuel + 1 so calls within budget finish and runaway calls stop promptly.
        val storeBudget = effectiveMaxFuel?.let { saturatingPlusOne(it) } ?: state.request.fuelBudgetPerCall
        val rawOutcome = invokeExport(wasmInstance, state, spec.exportName, typedArgs.map { it.toExecutionValue() }, argsDisplay, storeBudget)

        return if (spec.expectTrap) {
            when {
                rawOutcome.ok -> {
                    state.errors.add(
                        "Smoke call '${spec.exportName}($argsDisplay)' succeeded with ${rawOutcome.returnDisplay ?: "void"}, expected a trap.",
                    )
                    rawOutcome.copy(ok = false, error = "Expected a trap")
                }
                rawOutcome.fuelExhausted -> {
                    val limitLabel = effectiveMaxFuel ?: state.request.fuelBudgetPerCall
                    val detail = "exhausted fuel budget ($limitLabel) instead of trapping."
                    state.errors.add("Smoke call '${spec.exportName}($argsDisplay)' $detail")
                    rawOutcome.copy(ok = false, trappedAsExpected = false, error = detail)
                }
                rawOutcome.isHostFailure || rawOutcome.exitCode != null || !rawOutcome.isTrap -> {
                    val detail = "${rawOutcome.error ?: "failed"} (expected a WebAssembly trap)."
                    state.errors.add("Smoke call '${spec.exportName}($argsDisplay)' $detail")
                    rawOutcome.copy(ok = false, trappedAsExpected = false, error = detail)
                }
                else -> {
                    if (effectiveMaxFuel != null && rawOutcome.fuelConsumed > effectiveMaxFuel) {
                        val detail = "consumed ${rawOutcome.fuelConsumed} fuel before trapping, exceeding budget of $effectiveMaxFuel."
                        state.errors.add("Smoke call '${spec.exportName}($argsDisplay)' $detail")
                        return rawOutcome.copy(ok = false, trappedAsExpected = true, trapReason = rawOutcome.error, error = detail)
                    }
                    val callErrors = evaluateHostCallExpectations(
                        scopeLabel = "Smoke call '${spec.exportName}($argsDisplay)'",
                        recorded = rawOutcome.recordedCalls,
                        expectations = spec.expectedHostCalls,
                        errors = state.errors,
                    )
                    if (callErrors.isEmpty()) {
                        rawOutcome.copy(ok = true, trappedAsExpected = true, trapReason = rawOutcome.error, error = null)
                    } else {
                        rawOutcome.copy(ok = false, trappedAsExpected = true, trapReason = rawOutcome.error, error = callErrors.joinToString(" "))
                    }
                }
            }
        } else if (effectiveMaxFuel != null && rawOutcome.fuelExhausted) {
            val detail = "consumed ${rawOutcome.fuelConsumed} fuel, exceeding budget of $effectiveMaxFuel."
            state.errors.add("Smoke call '${spec.exportName}($argsDisplay)' $detail")
            rawOutcome.copy(ok = false, error = detail)
        } else if (!rawOutcome.ok) {
            state.errors.add("Smoke call '${spec.exportName}($argsDisplay)' failed: ${rawOutcome.error}")
            rawOutcome
        } else {
            val callErrors = mutableListOf<String>()
            val expected = spec.effectiveExpected()
            if (expected != null && rawOutcome.returnDisplay != expected.format()) {
                val detail = "returned ${rawOutcome.returnDisplay ?: "void"}, expected ${expected.format()}."
                callErrors.add(detail)
                state.errors.add("Smoke call '${spec.exportName}($argsDisplay)' $detail")
            }
            if (effectiveMaxFuel != null && rawOutcome.fuelConsumed > effectiveMaxFuel) {
                val detail = "consumed ${rawOutcome.fuelConsumed} fuel, exceeding budget of $effectiveMaxFuel."
                callErrors.add(detail)
                state.errors.add("Smoke call '${spec.exportName}($argsDisplay)' $detail")
            }
            callErrors.addAll(
                evaluateHostCallExpectations(
                    scopeLabel = "Smoke call '${spec.exportName}($argsDisplay)'",
                    recorded = rawOutcome.recordedCalls,
                    expectations = spec.expectedHostCalls,
                    errors = state.errors,
                ),
            )
            if (callErrors.isEmpty()) rawOutcome else rawOutcome.copy(ok = false, error = callErrors.joinToString(" "))
        }
    }

    private fun saturatingPlusOne(value: Long): Long =
        if (value == Long.MAX_VALUE) Long.MAX_VALUE else value + 1L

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

    private fun formatExecutionValue(value: ExecutionValue): String = when (value) {
        is NumberValue.I32 -> value.value.toString()
        is NumberValue.I64 -> "${value.value}L"
        is NumberValue.F32 -> "${value.value}f"
        is NumberValue.F64 -> value.value.toString()
        else -> {
            val simple = value::class.simpleName.orEmpty()
            if (simple.contains("Vector", ignoreCase = true) || simple.contains("V128", ignoreCase = true)) {
                "<v128>"
            } else {
                "<ref>"
            }
        }
    }

    private inline fun readArgs(
        paramTypes: List<ValueType>,
        getI32: (Int) -> Int,
        getI64: (Int) -> Long,
        getF32: (Int) -> Float,
        getF64: (Int) -> Double,
    ): List<WasmValue?> =
        List(paramTypes.size) { index ->
            val type = paramTypes[index]
            if (type is ValueType.Number) {
                when (type.numberType) {
                    NumberType.I32 -> WasmValue.I32(getI32(index))
                    NumberType.I64 -> WasmValue.I64(getI64(index))
                    NumberType.F32 -> WasmValue.F32(getF32(index))
                    NumberType.F64 -> WasmValue.F64(getF64(index))
                }
            } else {
                null
            }
        }

    private fun buildCustomHostFunction(
        qualifiedName: String,
        paramTypes: List<ValueType>,
        resultTypes: List<ValueType>,
        state: VerificationState,
        handler: CustomHostImport,
    ): HostFunction = HostFunction { params, results ->
        val args = readArgs(paramTypes, { params.readI32(it) }, { params.readI64(it) }, { params.readF32(it) }, { params.readF64(it) })
        val memAccess = if (state.memoryHolder[0] != null) state.guestMemoryAccess else null
        val returned = handler.invoke(args, memAccess)
        require(returned.size == resultTypes.size) {
            "Custom host import '$qualifiedName' returned ${returned.size} value(s), expected ${resultTypes.size}."
        }
        for (i in resultTypes.indices) {
            val expectedType = resultTypes[i] as? ValueType.Number
                ?: throw IllegalArgumentException("Custom host import '$qualifiedName' cannot return non-numeric result at index $i.")
            val actual = returned[i]
            when (expectedType.numberType) {
                NumberType.I32 -> results.writeI32(i, (actual as? WasmValue.I32)?.value
                    ?: throw IllegalArgumentException("Custom host import '$qualifiedName' result $i expected I32, got ${actual::class.simpleName}."))
                NumberType.I64 -> results.writeI64(i, (actual as? WasmValue.I64)?.value
                    ?: throw IllegalArgumentException("Custom host import '$qualifiedName' result $i expected I64, got ${actual::class.simpleName}."))
                NumberType.F32 -> results.writeF32(i, (actual as? WasmValue.F32)?.value
                    ?: throw IllegalArgumentException("Custom host import '$qualifiedName' result $i expected F32, got ${actual::class.simpleName}."))
                NumberType.F64 -> results.writeF64(i, (actual as? WasmValue.F64)?.value
                    ?: throw IllegalArgumentException("Custom host import '$qualifiedName' result $i expected F64, got ${actual::class.simpleName}."))
            }
        }
    }

    private fun wrapRecording(
        qualifiedName: String,
        paramTypes: List<ValueType>,
        state: VerificationState,
        slicesToCapture: List<Pair<Int, Int>>,
        delegate: HostFunction,
    ): HostFunction = HostFunction { params, results ->
        val args = readArgs(paramTypes, { params.readI32(it) }, { params.readI64(it) }, { params.readF32(it) }, { params.readF64(it) })
        val capturedSlices = if (slicesToCapture.isEmpty()) {
            emptyList()
        } else {
            buildList {
                for ((ptrIdx, lenIdx) in slicesToCapture) {
                    if (paramTypes.isI32At(ptrIdx) && paramTypes.isI32At(lenIdx)) {
                        val ptr = params.readI32(ptrIdx)
                        val len = params.readI32(lenIdx)
                        val buf = state.guestMemoryAccess.read(ptr, len)
                        if (buf != null) {
                            add(CapturedMemorySlice(ptrIdx, lenIdx, buf))
                        }
                    }
                }
            }
        }
        val record = RecordedHostCall(qualifiedName, args, capturedSlices)
        state.allRecordedCalls.add(record)
        state.activeCallLogHolder[0]?.add(record)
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
            for (index in resultTypes.indices) {
                val numberType = (resultTypes[index] as ValueType.Number).numberType
                if (index == 0) {
                    val code = spec.returnI32 ?: if (wroteOk) count else -1
                    when (numberType) {
                        NumberType.I32 -> results.writeI32(0, code)
                        NumberType.I64 -> results.writeI64(0, code.toLong())
                        NumberType.F32 -> results.writeF32(0, code.toFloat())
                        NumberType.F64 -> results.writeF64(0, code.toDouble())
                    }
                } else {
                    when (numberType) {
                        NumberType.I32 -> results.writeI32(index, 0)
                        NumberType.I64 -> results.writeI64(index, 0L)
                        NumberType.F32 -> results.writeF32(index, 0f)
                        NumberType.F64 -> results.writeF64(index, 0.0)
                    }
                }
            }
        }
    }

    private fun buildNumericStub(
        qualifiedName: String,
        resultTypes: List<ValueType>,
        request: ChasmVerificationRequest,
    ): HostFunction? {
        if (resultTypes.any { it !is ValueType.Number }) return null
        return HostFunction { _, results ->
            for (index in resultTypes.indices) {
                val numberType = (resultTypes[index] as ValueType.Number).numberType
                when (numberType) {
                    NumberType.I32 -> results.writeI32(index, if (index == 0) request.mockI32Returns[qualifiedName] ?: 0 else 0)
                    NumberType.I64 -> results.writeI64(index, if (index == 0) request.mockI64Returns[qualifiedName] ?: 0L else 0L)
                    NumberType.F32 -> results.writeF32(index, if (index == 0) request.mockF32Returns[qualifiedName] ?: 0f else 0f)
                    NumberType.F64 -> results.writeF64(index, if (index == 0) request.mockF64Returns[qualifiedName] ?: 0.0 else 0.0)
                }
            }
        }
    }

    private class ProcExitSignal(val code: Int) : RuntimeException("proc_exit($code)")

    private fun buildSafeWasiFunction(name: String, state: VerificationState): HostFunction? {
        val store = state.store
        val memoryHolder = state.memoryHolder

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

        fun readMem(offset: Int, length: Int): ByteArray? = state.guestMemoryAccess.read(offset, length)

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
                if (iovsLen < 0 || iovsLen > MAX_FD_WRITE_IOVS) {
                    results.writeI32(0, 28) // EINVAL
                    return@HostFunction
                }
                val descBytes = iovsLen.toLong() * 8L
                val desc = if (descBytes <= MAX_MEMORY_READ_BYTES) readMem(iovsPtr, descBytes.toInt()) else null
                if (desc == null) {
                    results.writeI32(0, 21) // EFAULT
                    return@HostFunction
                }
                var total = 0L
                val target = if (fd == 1) state.stdoutLines else state.stderrLines
                val shouldCapture = target.size < MAX_CAPTURED_OUTPUT_LINES && state.capturedOutputChars < MAX_CAPTURED_OUTPUT_CHARS
                val text = if (shouldCapture) StringBuilder() else null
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
                    if (sliceLen < 0 || sliceLen.toLong() > MAX_FD_WRITE_BYTES.toLong() - total) {
                        results.writeI32(0, 28) // EINVAL
                        return@HostFunction
                    }
                    val bytes = readMem(slicePtr, sliceLen)
                    if (bytes == null) {
                        results.writeI32(0, 21) // EFAULT
                        return@HostFunction
                    }
                    total += sliceLen.toLong()
                    if (text != null && state.capturedOutputChars < MAX_CAPTURED_OUTPUT_CHARS) {
                        val decoded = String(bytes, Charsets.UTF_8)
                        val remainingChars = MAX_CAPTURED_OUTPUT_CHARS - state.capturedOutputChars
                        val appendLen = minOf(decoded.length, remainingChars)
                        text.append(decoded, 0, appendLen)
                        state.capturedOutputChars += appendLen
                    }
                }
                if (total > Int.MAX_VALUE.toLong() || !writeI32Mem(nwrittenPtr, total.toInt())) {
                    results.writeI32(0, 21)
                    return@HostFunction
                }
                if (text != null && text.isNotEmpty()) {
                    for (line in text.toString().replace("\r\n", "\n").split('\n')) {
                        if (line.isNotEmpty() && target.size < MAX_CAPTURED_OUTPUT_LINES) target.add(line)
                    }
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
