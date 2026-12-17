package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.ExpectedHostCall
import com.xalitoria.k2wasm.core.HostCallMemoryCapture
import com.xalitoria.k2wasm.core.MockMemoryWrite
import com.xalitoria.k2wasm.core.OptimizationProfile
import com.xalitoria.k2wasm.core.WasmContract
import com.xalitoria.k2wasm.core.WasmEntityKind
import com.xalitoria.k2wasm.core.WasmRuntimeTarget
import com.xalitoria.k2wasm.core.WasmValue
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.ProjectLayout
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Nested
import java.io.File
import java.io.Serializable
import javax.inject.Inject

/** Whether to emit a WASI reactor (`_initialize`) or a WASI command executable (`_start`). */
enum class WasmBinaryKind {
    /** Emits a reactor module exporting `_initialize()` (ideal for plugins, mods, and embedded libraries). */
    LIBRARY,

    /** Emits a command executable exporting `_start()`. */
    EXECUTABLE,
}

/** Root `k2wasm { ... }` Gradle DSL extension. */
abstract class K2WasmExtension @Inject constructor(
    objects: ObjectFactory,
    project: Project,
) {
    private val projectDir = project.layout.projectDirectory
    internal var onEnableJvmTests: (() -> Unit)? = null

    /** Output base name for the compiled `.wasm` artifact (defaults to `project.name`). */
    val moduleName: Property<String> = objects.property(String::class.java).convention(project.name)

    /** Output file name placed inside [outputDirectory] (defaults to `<moduleName>.wasm`). */
    val outputFileName: Property<String> = objects.property(String::class.java)
        .convention(moduleName.map { "$it.wasm" })

    /** Directory receiving the clean `.wasm`, `.wasm.sha256`, and JSON report (defaults to `build/k2wasm`). */
    val outputDirectory: DirectoryProperty = objects.directoryProperty()
        .convention(project.layout.buildDirectory.dir("k2wasm"))

    /** Rust-inspired optimization profile (`DEBUG`, `BALANCED`, `FAST`, `TINY`, `ULTRA_TINY`). Overridable via `-Pk2wasm.profile=...`. */
    val profile: Property<OptimizationProfile> = objects.property(OptimizationProfile::class.java)
        .convention(
            project.providers.gradleProperty("k2wasm.profile")
                .map(OptimizationProfile::parse)
                .orElse(OptimizationProfile.TINY),
        )

    /** Target WebAssembly runtime engine capability set (defaults to [WasmRuntimeTarget.PORTABLE_WASM_3]). */
    val runtimeTarget: Property<WasmRuntimeTarget> = objects.property(WasmRuntimeTarget::class.java)
        .convention(
            project.providers.gradleProperty("k2wasm.target")
                .map(WasmRuntimeTarget::parse)
                .orElse(WasmRuntimeTarget.PORTABLE_WASM_3),
        )

    /** Reactor (`LIBRARY`, `_initialize`) vs command (`EXECUTABLE`, `_start`). Defaults to [WasmBinaryKind.LIBRARY]. */
    val binaryKind: Property<WasmBinaryKind> = objects.property(WasmBinaryKind::class.java)
        .convention(WasmBinaryKind.LIBRARY)

    /** Automatically adds `com.xalitoria.k2wasm:k2wasm-runtime` to `commonMain` (default `true`). */
    val addRuntimeDependency: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Whether to run Binaryen `wasm-opt` (default `true`). */
    val runBinaryen: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Whether to write `<outputFileName>.sha256` alongside the final `.wasm` (default `true`). */
    val emitSha256: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Whether to hook `k2wasmVerify` into Gradle's standard `check` lifecycle task (default `true`). */
    val wireIntoCheck: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Automatically opts `wasmWasiMain` (and `wasmWasiTest`) into `kotlin.wasm.ExperimentalWasmInterop` (default `true`). */
    val autoOptInWasmInterop: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Registers a `jvm()` target with JUnit 5 for fast `commonTest` unit tests (if not already present). */
    fun enableJvmTests() {
        onEnableJvmTests?.invoke()
    }

    /**
     * When `true` alongside [convertStartToInitialize], emits a minimal empty `_initialize() -> ()`
     * export if the module has no `start` section (for example, after pruning a dead string-table
     * loader). Useful for strict WASI reactor hosts that invoke `_initialize()` unconditionally.
     */
    val ensureReactorInitialize: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /**
     * Keeps Kotlin function names during linking and passes `--symbolmap` to Binaryen so
     * `k2wasmReport` displays readable Kotlin names for the largest optimized functions while still
     * stripping the `name` custom section from the final `.wasm`. Overridable via `-Pk2wasm.symbolMap=true`.
     */
    val emitSymbolMap: Property<Boolean> = objects.property(Boolean::class.java)
        .convention(
            project.providers.gradleProperty("k2wasm.symbolMap")
                .map { it.equals("true", ignoreCase = true) || it == "1" }
                .orElse(false),
        )

    /** Baseline JSON report file used by `k2wasmSaveBaseline` and `k2wasmDiff` (overridable via `-Pk2wasm.baseline=...`). */
    val baselineReportFile: RegularFileProperty = objects.fileProperty()
        .convention(
            project.providers.gradleProperty("k2wasm.baseline")
                .map { path -> projectDir.file(path) }
                .orElse(projectDir.file("k2wasm-baseline.json")),
        )

    /** Optional maximum raw `.wasm` byte growth allowed by `k2wasmDiff` before failing the task. */
    val maxRawRegressionBytes: Property<Long> = objects.property(Long::class.java)

    /** Optional maximum DEFLATE `.wasm` byte growth allowed by `k2wasmDiff` before failing the task. */
    val maxCompressedRegressionBytes: Property<Long> = objects.property(Long::class.java)

    /** Whether to ask Kotlin/Wasm to dump IR declaration sizes for `k2wasmReport` (default `false` to keep normal builds fast). */
    val dumpIrSizes: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    // Fine-grained overrides (when unset, inherit from `profile` + `runtimeTarget`).
    val useTrapsInsteadOfExceptions: Property<Boolean> = objects.property(Boolean::class.java)
    val disableArrayRangeChecks: Property<Boolean> = objects.property(Boolean::class.java)
    val disableDebugInfo: Property<Boolean> = objects.property(Boolean::class.java)
    val disableKClassFqn: Property<Boolean> = objects.property(Boolean::class.java)
    val enableTailCalls: Property<Boolean> = objects.property(Boolean::class.java)
    /** Overrides whether WebAssembly stack-switching is enabled (defaults to [WasmRuntimeTarget.supportsStackSwitching]). */
    val enableStackSwitching: Property<Boolean> = objects.property(Boolean::class.java)
    /** Overrides whether WebAssembly SIMD is enabled (defaults to [WasmRuntimeTarget.supportsSimd]). */
    val enableSimd: Property<Boolean> = objects.property(Boolean::class.java)
    val enableAdvancedOptimizations: Property<Boolean> = objects.property(Boolean::class.java)
    val stripCustomSections: Property<Boolean> = objects.property(Boolean::class.java)
    /**
     * Drops unused Wasm Component Model exports (currently `cabi_realloc`) before Binaryen runs.
     *
     * Kotlin 2.5.0 exports `cabi_realloc` unconditionally on `wasmWasi` libraries, which roots
     * `FreeListAllocator`, `ArrayList`, and `wasi_snapshot_preview1.random_get`. Defaults to `true`
     * for non-DEBUG profiles; set to `false` when targeting the Wasm Component Model.
     */
    val dropComponentModelExports: Property<Boolean> = objects.property(Boolean::class.java)
    /** Additional export names to remove before optimization (e.g. `"memory"` for pure compute modules). */
    val dropExports: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())
    /**
     * Converts Kotlin 2.5.0's Wasm `start` section into a WASI Preview 1 `_initialize` reactor
     * export after Binaryen runs. Useful for strict reactor hosts that forbid `start` sections and
     * invoke `_initialize()` explicitly (defaults to `false`).
     */
    val convertStartToInitialize: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val closedWorld: Property<Boolean> = objects.property(Boolean::class.java)
    val converge: Property<Boolean> = objects.property(Boolean::class.java)
    /** Enables Binaryen `--fast-math` (defaults to `false` across all profiles for strict IEEE-754 semantics). */
    val fastMath: Property<Boolean> = objects.property(Boolean::class.java)
    val ignoreImplicitTraps: Property<Boolean> = objects.property(Boolean::class.java)
    val trapsNeverHappen: Property<Boolean> = objects.property(Boolean::class.java)

    /** Custom section names (or trailing-`*` prefixes such as `"component-type:*"`) to keep even when [stripCustomSections] is enabled. */
    val preserveCustomSections: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())

    /** Extra raw flags appended to `wasm-opt`. */
    val extraBinaryenArgs: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    @get:Nested
    val ir: IrOptionsExtension = objects.newInstance(IrOptionsExtension::class.java)

    @get:Nested
    val contract: ContractExtension = objects.newInstance(ContractExtension::class.java)

    @get:Nested
    val verify: VerifyExtension = objects.newInstance(VerifyExtension::class.java)

    @get:Nested
    val bundle: BundleExtension = objects.newInstance(BundleExtension::class.java, project.layout)

    @get:Nested
    val component: ComponentExtension = objects.newInstance(ComponentExtension::class.java, project.layout, project.providers)

    /** Sets [profile] by name without requiring an enum import (e.g. `"debug"`, `"balanced"`, `"fast"`, `"tiny"`, `"ultra-tiny"`). */
    fun profile(name: String) {
        profile.set(OptimizationProfile.parse(name))
    }

    /** Sets [runtimeTarget] by name without requiring an enum import (e.g. `"chasm"`, `"wasmtime"`, `"wasm3"`, `"conservative-gc"`). */
    fun runtimeTarget(name: String) {
        runtimeTarget.set(WasmRuntimeTarget.parse(name))
    }

    /** Sets [binaryKind] by name (`"library"` / `"reactor"` or `"executable"` / `"command"`). */
    fun binaryKind(name: String) {
        val kind = when (name.trim().lowercase()) {
            "library", "lib", "reactor" -> WasmBinaryKind.LIBRARY
            "executable", "exe", "command", "cli" -> WasmBinaryKind.EXECUTABLE
            else -> throw IllegalArgumentException("Unknown binaryKind '$name' (expected: library | executable)")
        }
        binaryKind.set(kind)
    }

    /**
     * Convenience preset for strict WASI reactor hosts: selects [WasmBinaryKind.LIBRARY], converts
     * `start` sections into `_initialize`, and forbids `start` and unstripped custom sections.
     * Pass [requireInitialize] = `true` to also guarantee an `_initialize() -> ()` export exists.
     */
    fun strictReactor(requireInitialize: Boolean = false) {
        binaryKind.set(WasmBinaryKind.LIBRARY)
        convertStartToInitialize.set(true)
        ensureReactorInitialize.set(requireInitialize)
        contract.forbidStartSection.set(true)
        contract.forbidCustomSections.set(true)
        contract.requireReactorInitialize.set(requireInitialize)
    }

    /**
     * Convenience preset for WebAssembly Component Model (WIT / WASI Preview 2) hosts: configures
     * [strictReactor], keeps `cabi_realloc` ([dropComponentModelExports] = `false`), optionally
     * preserves/allows `component-type:*` custom sections, and enables `component { ... }`.
     *
     * Note: use `profile("balanced")` or `"fast"` to keep Kotlin exception handling intact, or
     * `"tiny"` / `"ultra-tiny"` to turn Kotlin `throw` into traps (avoiding Wasm EH tags).
     */
    fun wasmComponent(
        requireInitialize: Boolean = true,
        preserveComponentTypeSections: Boolean = true,
    ) {
        strictReactor(requireInitialize = requireInitialize)
        dropComponentModelExports.set(false)
        if (preserveComponentTypeSections) {
            preserveCustomSections.add("component-type:*")
            contract.allowedCustomSections.add("component-type:*")
        }
        component.enabled.set(true)
    }

    fun ir(action: Action<IrOptionsExtension>) = action.execute(ir)
    fun contract(action: Action<ContractExtension>) = action.execute(contract)
    fun verify(action: Action<VerifyExtension>) = action.execute(verify)
    fun bundle(action: Action<BundleExtension>) = action.execute(bundle)
    fun component(action: Action<ComponentExtension>) = action.execute(component)
}

abstract class IrOptionsExtension @Inject constructor(objects: ObjectFactory) {
    val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    /** Whether to run IR checks/stripping on `wasmWasiTest` compilations as well (default `false`). */
    val applyToTests: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val stripPreconditionMessages: Property<Boolean> = objects.property(Boolean::class.java)
    val stripAssertions: Property<Boolean> = objects.property(Boolean::class.java)
    val noAllocMode: Property<String> = objects.property(String::class.java).convention("warn")
    val forbiddenApiMode: Property<String> = objects.property(String::class.java).convention("error")
    val forbiddenApiPrefixes: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    fun forbidApi(vararg fqNamePrefixes: String) {
        forbiddenApiPrefixes.addAll(fqNamePrefixes.toList())
    }
}

abstract class ContractExtension @Inject constructor(objects: ObjectFactory) {
    val allowedImportModules: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())
    val allowedImports: MapProperty<String, Set<String>> = objects.mapProperty(
        String::class.java,
        @Suppress("UNCHECKED_CAST") (Set::class.java as Class<Set<String>>),
    ).convention(emptyMap())
    /** Exact formatted signature checks enforced on any matching import present in the `.wasm` (`"module.name" -> "(i32) -> i32"`). */
    val expectedImportSignatures: MapProperty<String, String> = objects.mapProperty(String::class.java, String::class.java).convention(emptyMap())
    val forbiddenImportModules: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())
    val forbiddenImports: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())
    val requiredExports: MapProperty<String, String> = objects.mapProperty(String::class.java, String::class.java).convention(emptyMap())
    val requiredExportSignatures: MapProperty<String, String> = objects.mapProperty(String::class.java, String::class.java).convention(emptyMap())
    val requireMemoryExport: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val requireReactorInitialize: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val forbidStartSection: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val forbidCustomSections: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    /**
     * When `false` (default), `DEBUG` profile verification automatically relaxes size budgets,
     * `forbidCustomSections`, `maxInitFuel`, and un-DCE'd safe WASI imports while keeping required
     * exports, `forbidStartSection`, and forbidden features enforced.
     */
    val strictInDebug: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    /** When `true`, fails verification if any non-WASI import in the final `.wasm` lacks `@WasmCapability`. */
    val requireDocumentedCapabilities: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val allowedCustomSections: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())
    val forbiddenFeatures: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())
    val maxRawBytes: Property<Long> = objects.property(Long::class.java)
    val maxCompressedBytes: Property<Long> = objects.property(Long::class.java)
    val maxInitialMemoryPages: Property<Long> = objects.property(Long::class.java)
    val maxInitFuel: Property<Long> = objects.property(Long::class.java)

    /** Allows the 18 standard sandbox-safe `wasi_snapshot_preview1` imports and checks their exact signatures. */
    fun allowSafeWasiPreview1() {
        allowImports("wasi_snapshot_preview1", WasmContract.SAFE_WASI_PREVIEW1_SIGNATURES)
    }

    /** Allows any import from [moduleNames]. */
    fun allowImportModule(vararg moduleNames: String) {
        allowedImportModules.addAll(moduleNames.toList())
    }

    /** Allows a single import from [moduleName], optionally pinning its exact formatted [signature]. */
    fun allowImport(moduleName: String, entityName: String, signature: String? = null) {
        allowImports(moduleName, entityName)
        if (signature != null) {
            expectImportSignature(moduleName, entityName, signature)
        }
    }

    /** Restricts imports from [moduleName] to the exact listed [entityNames]. */
    fun allowImports(moduleName: String, vararg entityNames: String) {
        val existing = allowedImports.getting(moduleName).orNull ?: emptySet()
        allowedImports.put(moduleName, existing + entityNames.toSet())
    }

    /** Restricts imports from [moduleName] to [signaturesByName] keys and pins each import's exact formatted signature. */
    fun allowImports(moduleName: String, signaturesByName: Map<String, String>) {
        allowImports(moduleName, *signaturesByName.keys.toTypedArray())
        for ((entityName, signature) in signaturesByName) {
            expectImportSignature(moduleName, entityName, signature)
        }
    }

    /** Pins the expected formatted signature for [moduleName].[entityName] whenever that import is present. */
    fun expectImportSignature(moduleName: String, entityName: String, signature: String) {
        expectImportSignature("$moduleName.$entityName", signature)
    }

    /** Pins the expected formatted signature for [qualifiedName] (`"module.name"`) whenever that import is present. */
    fun expectImportSignature(qualifiedName: String, signature: String) {
        expectedImportSignatures.put(qualifiedName, signature)
    }

    /** Requires an export named [name] with optional [kind] and formatted [signature] (e.g. `"(i32) -> i32"`). */
    fun requireExport(name: String, kind: WasmEntityKind? = WasmEntityKind.FUNCTION, signature: String? = null) {
        requiredExports.put(name, kind?.name ?: "*")
        if (signature != null) {
            requiredExportSignatures.put(name, signature)
        }
    }
}

data class SmokeCallConfig(
    val exportName: String,
    val intArgs: List<Int> = emptyList(),
    val expectedI32: Int? = null,
    val expectTrap: Boolean = false,
    val maxFuel: Long? = null,
    val wasmArgs: List<WasmValue>? = null,
    val expectedValue: WasmValue? = null,
    val expectedHostCalls: List<ExpectedHostCall> = emptyList(),
) : Serializable

/** DSL builder for asserting outbound host-import calls emitted during a single smoke call. */
class SmokeCallExpectationsBuilder {
    internal val expectations: MutableList<ExpectedHostCall> = mutableListOf()

    fun i32(value: Int): WasmValue = WasmValue.I32(value)
    fun i64(value: Long): WasmValue = WasmValue.I64(value)
    fun f32(value: Float): WasmValue = WasmValue.F32(value)
    fun f64(value: Double): WasmValue = WasmValue.F64(value)
    /** Wildcard placeholder matching any argument value at that position in [expectCall] / [expectNoCall]. */
    fun anyArg(): WasmValue? = null

    fun expectCall(
        qualifiedImportName: String,
        args: List<WasmValue?>? = null,
        count: Int? = null,
        ptrParamIndex: Int? = null,
        lenParamIndex: Int? = null,
        expectedBytes: ByteArray? = null,
    ) {
        expectations.add(
            ExpectedHostCall(
                qualifiedImportName = qualifiedImportName,
                expectedArgs = args,
                expectedCount = count,
                ptrParamIndex = ptrParamIndex,
                lenParamIndex = lenParamIndex,
                expectedBytes = expectedBytes?.copyOf(),
            ),
        )
    }

    fun expectCallHex(
        qualifiedImportName: String,
        hex: String,
        ptrParamIndex: Int = 0,
        lenParamIndex: Int = 1,
        args: List<WasmValue?>? = null,
        count: Int? = null,
    ) {
        expectCall(
            qualifiedImportName = qualifiedImportName,
            args = args,
            count = count,
            ptrParamIndex = ptrParamIndex,
            lenParamIndex = lenParamIndex,
            expectedBytes = parseHexBytes(qualifiedImportName, hex),
        )
    }

    fun expectNoCall(qualifiedImportName: String, args: List<WasmValue?>? = null) {
        expectations.add(
            ExpectedHostCall(
                qualifiedImportName = qualifiedImportName,
                expectedArgs = args,
                expectedCount = 0,
            ),
        )
    }
}

private fun parseHexBytes(qualifiedImportName: String, hex: String): ByteArray {
    val cleaned = hex.filterNot { it.isWhitespace() || it == '_' }
    require(cleaned.length % 2 == 0) { "Hex payload for '$qualifiedImportName' must have an even number of digits." }
    return ByteArray(cleaned.length / 2) { idx ->
        cleaned.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
    }
}

abstract class VerifyExtension @Inject constructor(objects: ObjectFactory) {
    val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    val runChasm: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    val instantiateModule: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    val invokeInitialize: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    val autoStubHostImports: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    /** Automatically applies `@WasmFuelBudget` annotations to matching smoke calls without an explicit `maxFuel` (default `true`). */
    val enforceFuelBudgets: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    val fuelBudgetPerCall: Property<Long> = objects.property(Long::class.java).convention(10_000_000L)
    val mockI32Returns: MapProperty<String, Int> = objects.mapProperty(String::class.java, Int::class.javaObjectType).convention(emptyMap())
    val mockI64Returns: MapProperty<String, Long> = objects.mapProperty(String::class.java, Long::class.javaObjectType).convention(emptyMap())
    val mockMemoryWrites: ListProperty<MockMemoryWrite> = objects.listProperty(MockMemoryWrite::class.java).convention(emptyList())
    val memoryCaptures: ListProperty<HostCallMemoryCapture> = objects.listProperty(HostCallMemoryCapture::class.java).convention(emptyList())
    val expectedHostCalls: ListProperty<ExpectedHostCall> = objects.listProperty(ExpectedHostCall::class.java).convention(emptyList())
    val smokeCalls: ListProperty<SmokeCallConfig> = objects.listProperty(SmokeCallConfig::class.java).convention(emptyList())

    fun i32(value: Int): WasmValue = WasmValue.I32(value)
    fun i64(value: Long): WasmValue = WasmValue.I64(value)
    fun f32(value: Float): WasmValue = WasmValue.F32(value)
    fun f64(value: Double): WasmValue = WasmValue.F64(value)
    /** Wildcard placeholder matching any argument value at that position in [expectCall] / [expectNoCall]. */
    fun anyArg(): WasmValue? = null

    fun mockI32(qualifiedImportName: String, returnValue: Int) {
        mockI32Returns.put(qualifiedImportName, returnValue)
    }

    fun mockI64(qualifiedImportName: String, returnValue: Long) {
        mockI64Returns.put(qualifiedImportName, returnValue)
    }

    /**
     * Stubs a host import to write [bytes] into guest linear memory at parameter [ptrParamIndex]
     * (clamped by [capParamIndex] when non-null). Call multiple times for the same import name to
     * enqueue sequential payloads (the last entry repeats for subsequent calls).
     */
    fun mockBytes(
        qualifiedImportName: String,
        bytes: ByteArray,
        ptrParamIndex: Int = 0,
        capParamIndex: Int? = 1,
        returnI32: Int? = null,
    ) {
        mockMemoryWrites.add(MockMemoryWrite(qualifiedImportName, bytes.copyOf(), ptrParamIndex, capParamIndex, returnI32))
    }

    /** Hex-string convenience overload for [mockBytes] (whitespace and underscores ignored). */
    fun mockBytesHex(
        qualifiedImportName: String,
        hex: String,
        ptrParamIndex: Int = 0,
        capParamIndex: Int? = 1,
        returnI32: Int? = null,
    ) {
        mockBytes(qualifiedImportName, parseHexBytes(qualifiedImportName, hex), ptrParamIndex, capParamIndex, returnI32)
    }

    /**
     * Asserts that a matching outbound host call occurred across the entire verification run.
     * Pass `null` (or [anyArg]) inside [args] to wildcard a single argument position, or leave
     * [args] `null` to match any argument list.
     */
    fun expectCall(
        qualifiedImportName: String,
        args: List<WasmValue?>? = null,
        count: Int? = null,
        ptrParamIndex: Int? = null,
        lenParamIndex: Int? = null,
        expectedBytes: ByteArray? = null,
    ) {
        expectedHostCalls.add(
            ExpectedHostCall(
                qualifiedImportName = qualifiedImportName,
                expectedArgs = args,
                expectedCount = count,
                ptrParamIndex = ptrParamIndex,
                lenParamIndex = lenParamIndex,
                expectedBytes = expectedBytes?.copyOf(),
            ),
        )
    }

    /** Hex convenience overload for whole-run [expectCall] outbound linear-memory byte assertions. */
    fun expectCallHex(
        qualifiedImportName: String,
        hex: String,
        ptrParamIndex: Int = 0,
        lenParamIndex: Int = 1,
        args: List<WasmValue?>? = null,
        count: Int? = null,
    ) {
        expectCall(qualifiedImportName, args, count, ptrParamIndex, lenParamIndex, parseHexBytes(qualifiedImportName, hex))
    }

    /** Asserts that no matching outbound host call occurred across the entire verification run. */
    fun expectNoCall(qualifiedImportName: String, args: List<WasmValue?>? = null) {
        expectedHostCalls.add(ExpectedHostCall(qualifiedImportName, expectedArgs = args, expectedCount = 0))
    }

    fun smokeCall(
        exportName: String,
        args: List<Int> = emptyList(),
        expectedI32: Int? = null,
        expectTrap: Boolean = false,
        maxFuel: Long? = null,
        configure: SmokeCallExpectationsBuilder.() -> Unit = {},
    ) {
        val builder = SmokeCallExpectationsBuilder().apply(configure)
        smokeCalls.add(SmokeCallConfig(exportName, args, expectedI32, expectTrap, maxFuel, expectedHostCalls = builder.expectations.toList()))
    }

    /** Typed smoke call accepting [i32], [i64], [f32], and [f64] arguments and expected returns. */
    fun smokeCallTyped(
        exportName: String,
        args: List<WasmValue> = emptyList(),
        expected: WasmValue? = null,
        expectTrap: Boolean = false,
        maxFuel: Long? = null,
        configure: SmokeCallExpectationsBuilder.() -> Unit = {},
    ) {
        val builder = SmokeCallExpectationsBuilder().apply(configure)
        smokeCalls.add(
            SmokeCallConfig(
                exportName = exportName,
                expectTrap = expectTrap,
                maxFuel = maxFuel,
                wasmArgs = args,
                expectedValue = expected,
                expectedHostCalls = builder.expectations.toList(),
            ),
        )
    }
}

data class BundleSourceEntry(
    val sourcePath: String,
    val archivePrefix: String,
) : Serializable

abstract class BundleExtension @Inject constructor(objects: ObjectFactory, private val layout: ProjectLayout) {
    val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val outputFile: RegularFileProperty = objects.fileProperty()
    val entryName: Property<String> = objects.property(String::class.java)
    val compressionLevel: Property<Int> = objects.property(Int::class.java).convention(9)
    val emitSha256: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    /** When `true`, includes the generated deterministic `<module>-abi.json` descriptor inside the bundle. */
    val includeAbiDescriptor: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    /** Archive entry path for the bundled ABI descriptor when [includeAbiDescriptor] is `true` (default `"abi.json"`). */
    val abiDescriptorEntryName: Property<String> = objects.property(String::class.java).convention("abi.json")
    val forbiddenArchivePrefixes: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())
    internal val sources: ListProperty<BundleSourceEntry> = objects.listProperty(BundleSourceEntry::class.java).convention(emptyList())

    /**
     * Includes a file or directory (recursively) into the deterministic archive.
     *
     * When [source] is a file, [into] sets its exact directory prefix (empty = archive root).
     * When [source] is a directory, its contents are placed under [into] (or the directory's name when [into] is empty).
     */
    fun include(source: File, into: String = "") {
        sources.add(BundleSourceEntry(source.absolutePath, into.trim('/')))
    }

    /** Convenience overload resolving a path relative to the project directory. */
    fun include(relativePath: String, into: String = "") {
        include(layout.projectDirectory.file(relativePath).asFile, into)
    }

    /** Rejects any bundled file whose archive path starts with one of [prefixes] (e.g. `"assets/minecraft/"`). */
    fun forbidPathPrefix(vararg prefixes: String) {
        forbiddenArchivePrefixes.addAll(prefixes.toList())
    }
}

data class ComponentAdapterEntry(
    val moduleName: String?,
    val adapterPath: String,
) : Serializable

/** Configures optional post-optimization WebAssembly Component Model wrapping via `wasm-tools`. */
abstract class ComponentExtension @Inject constructor(
    objects: ObjectFactory,
    private val layout: ProjectLayout,
    providers: ProviderFactory,
) {
    /** Enables the `k2wasmComponentize` task (default `false`). */
    val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Path or `PATH` command name for `wasm-tools` (overridable via `-Pk2wasm.wasmTools=...`). */
    val wasmToolsExecutable: Property<String> = objects.property(String::class.java)
        .convention(providers.gradleProperty("k2wasm.wasmTools").orElse("wasm-tools"))

    /** Directory containing WIT definitions (mutually exclusive with [witFile]). */
    val witDirectory: DirectoryProperty = objects.directoryProperty()

    /** Single `.wit` file to embed (mutually exclusive with [witDirectory]). */
    val witFile: RegularFileProperty = objects.fileProperty()

    /** Optional WIT world name passed to `wasm-tools component embed --world`. */
    val world: Property<String> = objects.property(String::class.java)

    /** Optional Canonical ABI string encoding (`"utf8"`, `"utf16"`, or `"compact-utf16"`). */
    val encoding: Property<String> = objects.property(String::class.java)

    /** Optional unstable WIT feature names passed to `wasm-tools component embed --features`. */
    val witFeatures: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Extra raw arguments passed to `wasm-tools component embed`. */
    val extraEmbedArgs: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Extra raw arguments passed to `wasm-tools component new`. */
    val extraNewArgs: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    internal val adapters: ListProperty<ComponentAdapterEntry> =
        objects.listProperty(ComponentAdapterEntry::class.java).convention(emptyList())

    /** Runs `wasm-tools validate` on the emitted component (default `true`). */
    val validate: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Explicit feature names for `wasm-tools validate --features` (empty = derived from resolved target/profile). */
    val validateFeatures: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Output file for the componentized `.wasm` (defaults to `<outputDirectory>/<moduleName>.component.wasm`). */
    val outputFile: RegularFileProperty = objects.fileProperty()

    /** Writes `<outputFile>.sha256` alongside the component (default `true`). */
    val emitSha256: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** When `true` (default) and [enabled] is `true`, `k2wasmPack` bundles the component `.wasm` instead of the core module. */
    val packComponent: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** When `true` (default) and [enabled] is `true`, hooks `k2wasmComponentize` into Gradle's `check` lifecycle task. */
    val wireIntoCheck: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Sets either [witDirectory] or [witFile] depending on whether [path] is a directory or `.wit` file. */
    fun wit(path: File) {
        if (path.isDirectory || (!path.exists() && path.extension != "wit")) {
            witFile.unset()
            witDirectory.set(path)
        } else {
            witDirectory.unset()
            witFile.set(path)
        }
    }

    /** Convenience overload resolving a WIT file or directory relative to the project directory. */
    fun wit(relativePath: String) {
        wit(layout.projectDirectory.file(relativePath).asFile)
    }

    /** Adds a core-module adapter passed as `--adapt <moduleName>=<file>` to `wasm-tools component new`. */
    fun adapt(moduleName: String, file: File) {
        adapters.add(ComponentAdapterEntry(moduleName.trim().takeIf { it.isNotEmpty() }, file.absolutePath))
    }

    /** Convenience overload resolving [relativePath] relative to the project directory. */
    fun adapt(moduleName: String, relativePath: String) {
        adapt(moduleName, layout.projectDirectory.file(relativePath).asFile)
    }

    /** Adds an adapter passed as `--adapt <file>` to `wasm-tools component new`. */
    fun adapt(file: File) {
        adapters.add(ComponentAdapterEntry(null, file.absolutePath))
    }

    /** Convenience overload resolving [relativePath] relative to the project directory. */
    fun adapt(relativePath: String) {
        adapt(layout.projectDirectory.file(relativePath).asFile)
    }
}
