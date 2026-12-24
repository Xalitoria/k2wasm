package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.BloatHintRule
import com.xalitoria.k2wasm.core.ComponentPipeline
import com.xalitoria.k2wasm.core.CustomHostImport
import com.xalitoria.k2wasm.core.ExpectedHostCall
import com.xalitoria.k2wasm.core.HostCallMemoryCapture
import com.xalitoria.k2wasm.core.MockMemoryWrite
import com.xalitoria.k2wasm.core.OptimizationOverrides
import com.xalitoria.k2wasm.core.OptimizationProfile
import com.xalitoria.k2wasm.core.OptimizationProfileSpec
import com.xalitoria.k2wasm.core.ResolvedOptimizationSettings
import com.xalitoria.k2wasm.core.WasmBinaryPass
import com.xalitoria.k2wasm.core.WasmContract
import com.xalitoria.k2wasm.core.WasmContractRule
import com.xalitoria.k2wasm.core.WasmEntityKind
import com.xalitoria.k2wasm.core.WasmFeatureNames
import com.xalitoria.k2wasm.core.WasmRuntimeTarget
import com.xalitoria.k2wasm.core.WasmTargetSpec
import com.xalitoria.k2wasm.core.WasmValue
import com.xalitoria.k2wasm.core.WitBindingsConfig
import org.gradle.api.Action
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileCollection
import org.gradle.api.file.ProjectLayout
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.provider.SetProperty
import java.io.File
import java.io.Serializable
import javax.inject.Inject

/** Whether to emit a WASI reactor (`_initialize`) or a WASI command executable (`_start`). */
public enum class WasmBinaryKind {
    /** Emits a reactor module exporting `_initialize()` (ideal for plugins, mods, and embedded libraries). */
    LIBRARY,

    /** Emits a command executable exporting `_start()`. */
    EXECUTABLE,
    ;

    public companion object {
        public fun parse(raw: String): WasmBinaryKind = when (raw.trim().lowercase()) {
            "library", "lib", "reactor" -> LIBRARY
            "executable", "exe", "command", "cli" -> EXECUTABLE
            else -> throw IllegalArgumentException("Unknown binaryKind '$raw' (expected: library | reactor | executable | command).")
        }
    }
}

internal fun parseGradleBooleanProperty(propertyName: String, raw: String): Boolean = when (raw.trim().lowercase()) {
    "true", "1", "yes" -> true
    "false", "0", "no" -> false
    else -> throw IllegalArgumentException(
        "Invalid boolean value '$raw' for Gradle property '-P$propertyName' (expected: true | false).",
    )
}

internal fun validateDiagnosticMode(optionName: String, raw: String): String {
    val normalized = raw.trim().lowercase()
    return when (normalized) {
        "off", "none", "false", "disabled" -> "off"
        "warn", "warning" -> "warn"
        "error", "strict", "true" -> "error"
        else -> throw IllegalArgumentException(
            "Invalid k2wasm $optionName '$raw' (expected: off | warn | error).",
        )
    }
}

/**
 * Root `k2wasm { ... }` Gradle DSL extension.
 *
 * **CLI override precedence**: Across every `-Pk2wasm.*` property (`profile`, `target`,
 * `targetName`, `symbolMap`, `baseline`, `wasmOpt`, `wasmTools`, `wasmtime`), the effective
 * precedence is uniformly **CLI (`-Pk2wasm.*`) > DSL > default**. Build scripts inspecting the
 * active value (including CLI overrides) should read the `effective*` providers.
 */
public abstract class K2WasmExtension @Inject constructor(
    objects: ObjectFactory,
    layout: ProjectLayout,
    providers: ProviderFactory,
    projectName: String,
) {
    private val projectDir = layout.projectDirectory
    internal var onEnableJvmTests: (() -> Unit)? = null

    internal val cliProfile: Provider<OptimizationProfile> =
        providers.gradleProperty("k2wasm.profile").map(OptimizationProfile::parse)
    internal val cliRuntimeTarget: Provider<WasmRuntimeTarget> =
        providers.gradleProperty("k2wasm.target").map(WasmRuntimeTarget::parse)
    internal val cliTargetName: Provider<String> =
        providers.gradleProperty("k2wasm.targetName").trimmedNonEmpty()
    private val cliSymbolMap: Provider<Boolean> =
        providers.gradleProperty("k2wasm.symbolMap").map { parseGradleBooleanProperty("k2wasm.symbolMap", it) }
    private val cliBaseline: Provider<RegularFile> =
        providers.gradleProperty("k2wasm.baseline").map { projectDir.file(it) }
    private val cliWasmOpt: Provider<String> =
        providers.gradleProperty("k2wasm.wasmOpt").trimmedNonEmpty()
    private val cliWasmtime: Provider<Boolean> =
        providers.gradleProperty("k2wasm.wasmtime").map { parseGradleBooleanProperty("k2wasm.wasmtime", it) }

    /**
     * Optional explicit name of the Kotlin/Wasm WASI target managed by `k2wasm`.
     *
     * When unset, `k2wasm` adopts an existing WASI target declared in `kotlin { wasmWasi("...") }`
     * or creates the default `"wasmWasi"` target during project evaluation (so declaring a custom
     * `wasmWasi("server")` never spawns a stray `"wasmWasi"` target). Overridden by
     * `-Pk2wasm.targetName=...` (read [effectiveTargetName] for `CLI > DSL > default`).
     */
    public val targetName: Property<String> = objects.property(String::class.java)

    internal val adoptedTargetName: Property<String> = objects.property(String::class.java)

    /**
     * Active WASI target name after applying `-Pk2wasm.targetName` (CLI > DSL > adopted/`"wasmWasi"`).
     *
     * Adopted `kotlin { wasmWasi("...") }` targets are recorded during `afterEvaluate`, so read this
     * provider lazily (for example via `.map`/`.flatMap` or as a task input) rather than eagerly
     * before project evaluation. Blank CLI/DSL values are ignored.
     */
    public val effectiveTargetName: Provider<String> = cliTargetName
        .orElse(targetName.trimmedNonEmpty())
        .orElse(adoptedTargetName)
        .orElse("wasmWasi")

    /** Output base name for the compiled `.wasm` artifact (defaults to `project.name`). */
    public val moduleName: Property<String> = objects.property(String::class.java).convention(projectName)

    /** Output file name placed inside [outputDirectory] (defaults to `<moduleName>.wasm`). */
    public val outputFileName: Property<String> = objects.property(String::class.java)
        .convention(moduleName.map { "$it.wasm" })

    /** Directory receiving the clean `.wasm`, `.wasm.sha256`, reports, and optional `.sym` file (defaults to `build/k2wasm`). */
    public val outputDirectory: DirectoryProperty = objects.directoryProperty()
        .convention(layout.buildDirectory.dir("k2wasm"))

    /**
     * Rust-inspired optimization profile (`DEBUG`, `BALANCED`, `FAST`, `TINY`, `ULTRA_TINY`).
     * Overridden by `-Pk2wasm.profile=...` (read [effectiveProfile] to observe CLI overrides).
     */
    public val profile: Property<OptimizationProfile> = objects.property(OptimizationProfile::class.java)
        .convention(cliProfile.orElse(OptimizationProfile.TINY))

    /** Active [OptimizationProfile] after applying `-Pk2wasm.profile` (CLI > DSL > default). */
    public val effectiveProfile: Provider<OptimizationProfile> = cliProfile.orElse(profile)

    /** Optional custom [OptimizationProfileSpec] overriding the built-in [profile] preset. */
    public val customProfileSpec: Property<OptimizationProfileSpec> = objects.property(OptimizationProfileSpec::class.java)

    /**
     * Target WebAssembly runtime engine capability set (defaults to [WasmRuntimeTarget.PORTABLE_WASM_3]).
     * Overridden by `-Pk2wasm.target=...` (read [effectiveRuntimeTarget] to observe CLI overrides).
     */
    public val runtimeTarget: Property<WasmRuntimeTarget> = objects.property(WasmRuntimeTarget::class.java)
        .convention(cliRuntimeTarget.orElse(WasmRuntimeTarget.PORTABLE_WASM_3))

    /** Active [WasmRuntimeTarget] after applying `-Pk2wasm.target` (CLI > DSL > default). */
    public val effectiveRuntimeTarget: Provider<WasmRuntimeTarget> = cliRuntimeTarget.orElse(runtimeTarget)

    /** Optional custom [WasmTargetSpec] overriding the built-in [runtimeTarget] preset. */
    public val customTargetSpec: Property<WasmTargetSpec> = objects.property(WasmTargetSpec::class.java)

    /** Reactor (`LIBRARY`, `_initialize`) vs command (`EXECUTABLE`, `_start`). Defaults to [WasmBinaryKind.LIBRARY]. */
    public val binaryKind: Property<WasmBinaryKind> = objects.property(WasmBinaryKind::class.java)
        .convention(WasmBinaryKind.LIBRARY)

    /**
     * Automatically adds `com.xalitoria.k2wasm:k2wasm-runtime` (default `true`).
     *
     * Added to `commonMain` when all declared KMP targets are supported by `k2wasm-runtime`;
     * otherwise added only to the managed WASI target and other supported targets' main source sets
     * so unsupported targets do not break dependency resolution.
     */
    public val addRuntimeDependency: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /**
     * Automatically calls `wasmtime()` on the managed WASI target when no test runner (`nodejs()` /
     * `wasmtime()`) has been configured yet (default `true`, overridable via `-Pk2wasm.wasmtime=false`).
     */
    public val configureWasmtimeTestRunner: Property<Boolean> = objects.property(Boolean::class.java)
        .convention(cliWasmtime.orElse(true))

    /** Active [configureWasmtimeTestRunner] after applying `-Pk2wasm.wasmtime` (CLI > DSL > default). */
    public val effectiveConfigureWasmtimeTestRunner: Provider<Boolean> = cliWasmtime.orElse(configureWasmtimeTestRunner)

    /** Whether to run Binaryen `wasm-opt` (default `true`). */
    public val runBinaryen: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Optional custom `wasm-opt` path or `PATH` command name (overridable via `-Pk2wasm.wasmOpt=...`). */
    public val wasmOptExecutable: Property<String> = objects.property(String::class.java)
        .convention(cliWasmOpt)

    /** Active [wasmOptExecutable] after applying `-Pk2wasm.wasmOpt` (CLI > DSL > default). */
    public val effectiveWasmOptExecutable: Provider<String> = cliWasmOpt.orElse(wasmOptExecutable)

    /** Whether to write `<outputFileName>.sha256` alongside the final `.wasm` (default `true`). */
    public val emitSha256: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Whether to hook `k2wasmVerify` (and enabled `k2wasmComponentize`) into Gradle's `check` task (default `true`). */
    public val wireIntoCheck: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Automatically opts `<targetName>Main` and `<targetName>Test` into `kotlin.wasm.ExperimentalWasmInterop` (default `true`). */
    public val autoOptInWasmInterop: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Registers a `jvm()` target with JUnit 5 for fast `commonTest` unit tests (if not already present). */
    public fun enableJvmTests() {
        onEnableJvmTests?.invoke()
    }

    /**
     * Ensures the final core module exports a `_initialize() -> ()` function (adding a minimal
     * empty function when absent). Works both standalone and alongside [convertStartToInitialize].
     */
    public val ensureReactorInitialize: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /**
     * Keeps Kotlin function names during linking and passes `--symbolmap` to Binaryen so
     * `k2wasmReport` displays readable Kotlin names while keeping the final `.wasm` stripped.
     * Overridden by `-Pk2wasm.symbolMap=true|false` (read [effectiveSymbolMap] for CLI overrides).
     */
    public val emitSymbolMap: Property<Boolean> = objects.property(Boolean::class.java)
        .convention(cliSymbolMap.orElse(false))

    /** Active [emitSymbolMap] after applying `-Pk2wasm.symbolMap` (CLI > DSL > default). */
    public val effectiveSymbolMap: Provider<Boolean> = cliSymbolMap.orElse(emitSymbolMap)

    /** Baseline JSON report file used by `k2wasmSaveBaseline` and `k2wasmDiff` (overridden by `-Pk2wasm.baseline=...`). */
    public val baselineReportFile: RegularFileProperty = objects.fileProperty()
        .convention(cliBaseline.orElse(projectDir.file("k2wasm-baseline.json")))

    /** Active [baselineReportFile] after applying `-Pk2wasm.baseline` (CLI > DSL > default). */
    public val effectiveBaselineReportFile: Provider<RegularFile> = cliBaseline.orElse(baselineReportFile)

    /** Optional maximum raw `.wasm` byte growth allowed by `k2wasmDiff` before failing the task. */
    public val maxRawRegressionBytes: Property<Long> = objects.property(Long::class.java)

    /** Optional maximum DEFLATE `.wasm` byte growth allowed by `k2wasmDiff` before failing the task. */
    public val maxCompressedRegressionBytes: Property<Long> = objects.property(Long::class.java)

    /** Whether to ask Kotlin/Wasm to dump IR declaration sizes for `k2wasmReport` (default `false`). */
    public val dumpIrSizes: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    // Fine-grained overrides (when unset, inherit from `effectiveProfile` + `effectiveRuntimeTarget`).

    /** Overrides `-Xwasm-use-traps-instead-of-exceptions` (defaults to the active profile). */
    public val useTrapsInsteadOfExceptions: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides `-Xwasm-enable-array-range-checks=false` (defaults to the active profile). */
    public val disableArrayRangeChecks: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides `-Xwasm-debug-info=false` and `-Xwasm-generate-dwarf=false` (defaults to the active profile). */
    public val disableDebugInfo: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides `-Xwasm-kclass-fqn=false` (defaults to the active profile). */
    public val disableKClassFqn: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides whether WebAssembly tail calls are enabled (defaults to profile AND target support). */
    public val enableTailCalls: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides whether WebAssembly stack-switching is enabled (defaults to [WasmTargetSpec.supportsStackSwitching]). */
    public val enableStackSwitching: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides whether WebAssembly SIMD is enabled (defaults to [WasmTargetSpec.supportsSimd]). */
    public val enableSimd: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides whether `--enable-memory64` is passed to Binaryen (default `false`). */
    public val enableMemory64: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides whether `--enable-threads` is passed to Binaryen (default `false`). */
    public val enableThreads: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides `-Xenable-advanced-optimizations=true` (defaults to the active profile). */
    public val enableAdvancedOptimizations: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides whether custom sections not matching [preserveCustomSections] are stripped (defaults to profile). */
    public val stripCustomSections: Property<Boolean> = objects.property(Boolean::class.java)

    /**
     * Drops unused Wasm Component Model exports (`cabi_realloc`) before Binaryen runs.
     * Defaults to `true` for non-DEBUG, non-component builds; `false` when [ComponentExtension.enabled] is `true`.
     */
    public val dropComponentModelExports: Property<Boolean> = objects.property(Boolean::class.java)

    /** Additional export names to remove (e.g. `"memory"` for pure compute modules). */
    public val dropExports: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())

    /**
     * Converts Kotlin/Wasm's `start` section into a WASI Preview 1 `_initialize` reactor export
     * after Binaryen runs (defaults to `false`).
     */
    public val convertStartToInitialize: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Overrides Binaryen `--closed-world` (defaults to the active profile). */
    public val closedWorld: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides Binaryen `--converge` fixed-point iteration across non-DEBUG profiles (defaults to the active profile). */
    public val converge: Property<Boolean> = objects.property(Boolean::class.java)

    /** Enables Binaryen `--fast-math` (defaults to `false` across all profiles for strict IEEE-754 semantics). */
    public val fastMath: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides Binaryen `--ignore-implicit-traps` (defaults to `false` for WasmGC soundness). */
    public val ignoreImplicitTraps: Property<Boolean> = objects.property(Boolean::class.java)

    /**
     * Overrides Binaryen `--traps-never-happen` (defaults to `true` only for non-DEBUG profiles
     * when [useTrapsInsteadOfExceptions] is `false`).
     */
    public val trapsNeverHappen: Property<Boolean> = objects.property(Boolean::class.java)

    /** Custom section names (or trailing-`*` prefixes such as `"component-type:*"`) to keep even when [stripCustomSections] is enabled. */
    public val preserveCustomSections: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())

    /** Optional complete replacement for the `wasm-opt` argument list (when non-empty, replaces the built-in recipe). */
    public val customBinaryenArgs: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Extra raw flags appended to `wasm-opt` (ignored when [customBinaryenArgs] is non-empty). */
    public val extraBinaryenArgs: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /**
     * Additional core-module [WasmBinaryPass] transforms appended to `k2wasmOptimize` after the
     * built-in finalization steps. When non-empty, `k2wasmOptimize` disables build-cache,
     * incremental `UP-TO-DATE`, and configuration-cache reuse because arbitrary lambdas cannot be
     * safely fingerprinted.
     */
    public val extraBinaryPasses: ListProperty<WasmBinaryPass> = objects.listProperty(WasmBinaryPass::class.java).convention(emptyList())

    /**
     * Additional [BloatHintRule]s appended to `k2wasmReport`. `k2wasmReport` is
     * `@DisableCachingByDefault`; when non-empty, it also disables build-cache, incremental
     * `UP-TO-DATE`, and configuration-cache reuse.
     */
    public val extraBloatHintRules: ListProperty<BloatHintRule> = objects.listProperty(BloatHintRule::class.java).convention(emptyList())

    /** Appends a custom core-module binary transform to `k2wasmOptimize`. */
    public fun binaryPass(pass: WasmBinaryPass) {
        extraBinaryPasses.add(pass)
    }

    /** Appends a custom bloat/diagnostic hint rule to `k2wasmReport`. */
    public fun bloatHintRule(rule: BloatHintRule) {
        extraBloatHintRules.add(rule)
    }

    /** Compiler-plugin IR checking and message-stripping options. */
    public val ir: IrOptionsExtension = objects.newInstance(IrOptionsExtension::class.java)

    /** Declarative ABI, proposal, size, and fuel contract options. */
    public val contract: ContractExtension = objects.newInstance(ContractExtension::class.java)

    /** Embedded Chasm 2.5.0 verification and smoke-test options. */
    public val verify: VerifyExtension = objects.newInstance(VerifyExtension::class.java)

    /** Deterministic ZIP archive packaging options. */
    public val bundle: BundleExtension = objects.newInstance(BundleExtension::class.java, objects, layout)

    /** WebAssembly Component Model wrapping options (`wasm-tools`). */
    public val component: ComponentExtension = objects.newInstance(ComponentExtension::class.java, objects, layout, providers)

    /** Resolves all effective compilation and Binaryen settings through [ResolvedOptimizationSettings.resolve]. */
    internal fun resolveSettings(): ResolvedOptimizationSettings {
        // Uniform CLI > DSL > default precedence: -Pk2wasm.profile / -Pk2wasm.target override custom specs too.
        val profileSpec = cliProfile.orNull?.toSpec() ?: customProfileSpec.orNull ?: profile.get().toSpec()
        val targetSpec = cliRuntimeTarget.orNull?.toSpec() ?: customTargetSpec.orNull ?: runtimeTarget.get().toSpec()
        val customArgs = customBinaryenArgs.get().takeIf { it.isNotEmpty() }
        return ResolvedOptimizationSettings.resolve(
            profileSpec = profileSpec,
            targetSpec = targetSpec,
            overrides = OptimizationOverrides(
                useTrapsInsteadOfExceptions = useTrapsInsteadOfExceptions.orNull,
                disableArrayRangeChecks = disableArrayRangeChecks.orNull,
                disableDebugInfo = disableDebugInfo.orNull,
                disableKClassFqn = disableKClassFqn.orNull,
                enableTailCalls = enableTailCalls.orNull,
                enableStackSwitching = enableStackSwitching.orNull,
                enableSimd = enableSimd.orNull,
                enableMemory64 = enableMemory64.orNull,
                enableThreads = enableThreads.orNull,
                enableAdvancedOptimizations = enableAdvancedOptimizations.orNull,
                stripPreconditionMessages = ir.stripPreconditionMessages.orNull,
                stripAssertions = ir.stripAssertions.orNull,
                stripCustomSections = stripCustomSections.orNull,
                preserveCustomSections = preserveCustomSections.get(),
                dropComponentModelExports = dropComponentModelExports.orNull,
                dropExports = dropExports.get(),
                convertStartToInitialize = convertStartToInitialize.get(),
                ensureReactorInitialize = ensureReactorInitialize.get(),
                closedWorld = closedWorld.orNull,
                converge = converge.orNull,
                fastMath = fastMath.orNull,
                ignoreImplicitTraps = ignoreImplicitTraps.orNull,
                trapsNeverHappen = trapsNeverHappen.orNull,
                customBinaryenArgs = customArgs,
                extraBinaryenArgs = extraBinaryenArgs.get(),
                componentEnabled = component.enabled.get(),
                preserveComponentTypeSections = component.preserveComponentTypeSections.get(),
            ),
        )
    }

    /** Sets [profile] by name without requiring an enum import (e.g. `"debug"`, `"balanced"`, `"fast"`, `"tiny"`, `"ultra-tiny"`). */
    public fun profile(name: String) {
        profile.set(OptimizationProfile.parse(name))
    }

    /** Sets [runtimeTarget] by name without requiring an enum import (e.g. `"chasm"`, `"wasmtime"`, `"wasm3"`, `"conservative-gc"`). */
    public fun runtimeTarget(name: String) {
        runtimeTarget.set(WasmRuntimeTarget.parse(name))
    }

    /** Sets [binaryKind] by name (`"library"` / `"reactor"` or `"executable"` / `"command"`). */
    public fun binaryKind(name: String) {
        binaryKind.set(WasmBinaryKind.parse(name))
    }

    /**
     * Convenience preset for strict WASI reactor hosts: sets conventions for [WasmBinaryKind.LIBRARY],
     * `start` -> `_initialize` conversion, and forbidding `start` and unstripped custom sections.
     * Pass [requireInitialize] = `true` to also guarantee an `_initialize() -> ()` export exists.
     *
     * Uses Gradle `.convention(...)` so explicit values set before or after this preset are preserved.
     */
    public fun strictReactor(requireInitialize: Boolean = false) {
        binaryKind.convention(WasmBinaryKind.LIBRARY)
        convertStartToInitialize.convention(true)
        ensureReactorInitialize.convention(requireInitialize)
        contract.forbidStartSection.convention(true)
        contract.forbidCustomSections.convention(true)
        contract.requireReactorInitialize.convention(requireInitialize)
    }

    /**
     * Convenience preset for WebAssembly Component Model (WIT / WASI Preview 2) hosts: configures
     * [strictReactor], keeps `cabi_realloc` ([dropComponentModelExports] = `false` convention),
     * configures [ComponentExtension.preserveComponentTypeSections], and enables `component { ... }`.
     *
     * Uses Gradle `.convention(...)` so explicit user overrides are never clobbered by call order.
     */
    public fun wasmComponent(
        requireInitialize: Boolean = true,
        preserveComponentTypeSections: Boolean = true,
    ) {
        strictReactor(requireInitialize = requireInitialize)
        dropComponentModelExports.convention(false)
        component.preserveComponentTypeSections.convention(preserveComponentTypeSections)
        component.enabled.convention(true)
    }

    public fun ir(action: Action<IrOptionsExtension>): Unit = action.execute(ir)
    public fun contract(action: Action<ContractExtension>): Unit = action.execute(contract)
    public fun verify(action: Action<VerifyExtension>): Unit = action.execute(verify)
    public fun bundle(action: Action<BundleExtension>): Unit = action.execute(bundle)
    public fun component(action: Action<ComponentExtension>): Unit = action.execute(component)
}

/** Compiler-plugin IR optimization and static safety check configuration. */
public abstract class IrOptionsExtension @Inject constructor(objects: ObjectFactory) {
    /** Enables or disables the `k2wasm` K2 IR compiler plugin (default `true`). */
    public val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Whether to run IR checks/stripping on test compilations as well (default `false`). */
    public val applyToTests: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Overrides stripping of `require`/`check`/`requireNotNull`/`checkNotNull`/`error` messages (defaults to profile). */
    public val stripPreconditionMessages: Property<Boolean> = objects.property(Boolean::class.java)

    /** Overrides removal of `kotlin.assert(...)` calls (defaults to profile). */
    public val stripAssertions: Property<Boolean> = objects.property(Boolean::class.java)

    /** Diagnostic severity for `@WasmNoAlloc` violations: `"off"`, `"warn"` (default), or `"error"`. */
    public val noAllocMode: Property<String> = objects.property(String::class.java).convention("warn")

    /** Diagnostic severity for `forbiddenApiPrefixes` violations: `"off"`, `"warn"`, or `"error"` (default). */
    public val forbiddenApiMode: Property<String> = objects.property(String::class.java).convention("error")

    /** Disallowed fully-qualified declaration prefixes (checked on calls, constructors, and callable references). */
    public val forbiddenApiPrefixes: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Additional fully-qualified declaration prefixes treated as allocating inside `@WasmNoAlloc` scopes. */
    public val allocatingApiPrefixes: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Validates and sets [noAllocMode] eagerly (`"off"`, `"warn"`, or `"error"`). */
    public fun noAllocMode(mode: String) {
        noAllocMode.set(validateDiagnosticMode("ir.noAllocMode", mode))
    }

    /** Validates and sets [forbiddenApiMode] eagerly (`"off"`, `"warn"`, or `"error"`). */
    public fun forbiddenApiMode(mode: String) {
        forbiddenApiMode.set(validateDiagnosticMode("ir.forbiddenApiMode", mode))
    }

    /** Adds disallowed fully-qualified declaration prefixes (trailing dots are trimmed). */
    public fun forbidApi(vararg fqNamePrefixes: String) {
        forbiddenApiPrefixes.addAll(fqNamePrefixes.map { it.trim().trimEnd('.') }.filter { it.isNotEmpty() })
    }

    /** Marks additional helper prefixes as allocating inside `@WasmNoAlloc` scopes. */
    public fun noAllocForbidApi(vararg fqNamePrefixes: String) {
        allocatingApiPrefixes.addAll(fqNamePrefixes.map { it.trim().trimEnd('.') }.filter { it.isNotEmpty() })
    }
}

/** Declarative ABI, proposal, size, and fuel contract verified by `k2wasmVerify`. */
public abstract class ContractExtension @Inject constructor(objects: ObjectFactory) {
    /** When non-empty, every import's module name must appear here or in [allowedImports] keys. */
    public val allowedImportModules: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())

    /** Per-module allowlist of exact import names (`moduleName -> setOf(entityName)`). */
    public val allowedImports: MapProperty<String, Set<String>> = objects.mapProperty(
        String::class.java,
        @Suppress("UNCHECKED_CAST") (Set::class.java as Class<Set<String>>),
    ).convention(emptyMap())

    /** Exact formatted signature checks enforced on any matching import present in the `.wasm` (`"module.name" -> "(i32) -> i32"`). */
    public val expectedImportSignatures: MapProperty<String, String> = objects.mapProperty(String::class.java, String::class.java).convention(emptyMap())

    /** Explicitly forbidden import module names. */
    public val forbiddenImportModules: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())

    /** Explicitly forbidden qualified imports (`"module.name"`). */
    public val forbiddenImports: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())

    /** Required exports mapped to entity kind name (`"FUNCTION"`, `"MEMORY"`, etc., or `"*"` for any kind). */
    public val requiredExports: MapProperty<String, String> = objects.mapProperty(String::class.java, String::class.java).convention(emptyMap())

    /** Exact formatted signature checks on required exports (`exportName -> "(i32) -> i32"`). */
    public val requiredExportSignatures: MapProperty<String, String> = objects.mapProperty(String::class.java, String::class.java).convention(emptyMap())

    /** Requires an exported linear memory matching `verify.memoryExportName` (default `"memory"`). */
    public val requireMemoryExport: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Requires an exported WASI reactor init function matching `verify.initializeExportName` (default `"_initialize"`). */
    public val requireReactorInitialize: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Fails verification if a WebAssembly `start` section is present. */
    public val forbidStartSection: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Fails verification if any custom section not matching [allowedCustomSections] is present. */
    public val forbidCustomSections: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /**
     * When `false` (default), `DEBUG` profile verification automatically relaxes size budgets,
     * `forbidCustomSections`, `maxInitFuel`, and un-DCE'd safe WASI imports while keeping required
     * exports, `forbidStartSection`, and forbidden features enforced.
     */
    public val strictInDebug: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** When `true`, fails verification if any non-WASI import lacks `@WasmCapability` (requires `ir.enabled = true`). */
    public val requireDocumentedCapabilities: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Allowed custom-section names or trailing-`*` prefixes when [forbidCustomSections] is `true`. */
    public val allowedCustomSections: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())

    /** Additional forbidden WebAssembly feature names (validated against [WasmFeatureNames]). */
    public val forbiddenFeatures: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())

    /** Optional maximum raw `.wasm` byte size (`>= 0`). */
    public val maxRawBytes: Property<Long> = objects.property(Long::class.java)

    /** Optional maximum DEFLATE-compressed `.wasm` byte size (`>= 0`). */
    public val maxCompressedBytes: Property<Long> = objects.property(Long::class.java)

    /** Optional maximum initial linear memory pages (`>= 0`, 64 KiB each). */
    public val maxInitialMemoryPages: Property<Long> = objects.property(Long::class.java)

    /** Optional maximum Chasm fuel consumed during startup (`instantiate + _initialize`; `>= 0`). */
    public val maxInitFuel: Property<Long> = objects.property(Long::class.java)

    /**
     * When `false` (default), an incomplete opcode feature scan (`hasUnknownOpcodes`) fails
     * verification whenever [forbiddenFeatures] is non-empty. Set `true` to downgrade to a warning.
     */
    public val allowIncompleteFeatureScan: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /**
     * Additional [WasmContractRule]s evaluated by `k2wasmVerify`. When non-empty, `k2wasmVerify`
     * disables build-cache, incremental `UP-TO-DATE`, and configuration-cache reuse.
     */
    public val customRules: ListProperty<WasmContractRule> = objects.listProperty(WasmContractRule::class.java).convention(emptyList())

    /** Appends a custom [WasmContractRule] to `k2wasmVerify`. */
    public fun rule(rule: WasmContractRule) {
        customRules.add(rule)
    }

    /** Allows the 18 standard sandbox-safe `wasi_snapshot_preview1` imports and checks their exact signatures. */
    public fun allowSafeWasiPreview1() {
        allowImports("wasi_snapshot_preview1", WasmContract.SAFE_WASI_PREVIEW1_SIGNATURES)
    }

    /** Allows any import from [moduleNames]. */
    public fun allowImportModule(vararg moduleNames: String) {
        allowedImportModules.addAll(moduleNames.toList())
    }

    /** Allows a single import from [moduleName], optionally pinning its exact formatted [signature]. */
    public fun allowImport(moduleName: String, entityName: String, signature: String? = null) {
        allowImports(moduleName, entityName)
        if (signature != null) {
            expectImportSignature(moduleName, entityName, signature)
        }
    }

    /** Restricts imports from [moduleName] to the exact listed [entityNames]. */
    public fun allowImports(moduleName: String, vararg entityNames: String) {
        val existing = allowedImports.getting(moduleName).orNull ?: emptySet()
        allowedImports.put(moduleName, existing + entityNames.toSet())
    }

    /** Restricts imports from [moduleName] to [signaturesByName] keys and pins each import's exact formatted signature. */
    public fun allowImports(moduleName: String, signaturesByName: Map<String, String>) {
        allowImports(moduleName, *signaturesByName.keys.toTypedArray())
        for ([entityName, signature] in signaturesByName) {
            expectImportSignature(moduleName, entityName, signature)
        }
    }

    /** Pins the expected formatted signature for [moduleName].[entityName] whenever that import is present. */
    public fun expectImportSignature(moduleName: String, entityName: String, signature: String) {
        expectImportSignature("$moduleName.$entityName", signature)
    }

    /** Pins the expected formatted signature for [qualifiedName] (`"module.name"`) whenever that import is present. */
    public fun expectImportSignature(qualifiedName: String, signature: String) {
        expectedImportSignatures.put(qualifiedName, signature)
    }

    /** Validates and forbids one or more canonical WebAssembly proposal names (or aliases like `"simd128"`). */
    public fun forbidFeature(vararg names: String) {
        forbiddenFeatures.addAll(names.map(WasmFeatureNames::validate))
    }

    /** Requires an export named [name] with optional [kind] and formatted [signature] (e.g. `"(i32) -> i32"`). */
    public fun requireExport(name: String, kind: WasmEntityKind? = WasmEntityKind.FUNCTION, signature: String? = null) {
        requiredExports.put(name, kind?.name ?: "*")
        if (signature != null) {
            requiredExportSignatures.put(name, signature)
        }
    }

    /** Zero-import overload accepting [kind] as a string (`"func"`, `"memory"`, `"table"`, `"global"`, `"tag"`, or `"*"`). */
    public fun requireExport(name: String, kind: String, signature: String? = null) {
        requireExport(name, WasmEntityKind.parseOrWildcard(kind), signature)
    }
}

public data class SmokeCallConfig(
    val exportName: String,
    val intArgs: List<Int> = emptyList(),
    val expectedI32: Int? = null,
    val expectTrap: Boolean = false,
    val maxFuel: Long? = null,
    val wasmArgs: List<WasmValue>? = null,
    val expectedValue: WasmValue? = null,
    val expectedHostCalls: List<ExpectedHostCall> = emptyList(),
) : Serializable {
    init {
        require(exportName.isNotBlank()) { "smokeCall exportName must not be blank." }
        require(maxFuel == null || maxFuel >= 0L) { "smokeCall '$exportName' maxFuel must be >= 0 (got $maxFuel)." }
        require(wasmArgs == null || intArgs.isEmpty()) { "smokeCall '$exportName' cannot specify both args and wasmArgs." }
        require(expectedValue == null || expectedI32 == null) { "smokeCall '$exportName' cannot specify both expectedI32 and expected." }
    }
}

/** DSL builder for asserting outbound host-import calls emitted during a single smoke call. */
public class SmokeCallExpectationsBuilder {
    internal val expectations: MutableList<ExpectedHostCall> = mutableListOf()

    public fun i32(value: Int): WasmValue = WasmValue.I32(value)
    public fun i64(value: Long): WasmValue = WasmValue.I64(value)
    public fun f32(value: Float): WasmValue = WasmValue.F32(value)
    public fun f64(value: Double): WasmValue = WasmValue.F64(value)

    /** Wildcard placeholder matching any argument value at that position in [expectCall] / [expectNoCall]. */
    public fun anyArg(): WasmValue? = null

    public fun expectCall(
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

    public fun expectCallHex(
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

    public fun expectNoCall(qualifiedImportName: String, args: List<WasmValue?>? = null) {
        expectations.add(
            ExpectedHostCall(
                qualifiedImportName = qualifiedImportName,
                expectedArgs = args,
                expectedCount = 0,
            ),
        )
    }
}

private fun hexNibble(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> -1
}

internal fun parseHexBytes(qualifiedImportName: String, hex: String): ByteArray {
    val stripped = hex.trim()
        .removePrefix("0x")
        .removePrefix("0X")
        .replace(Regex("\\b0[xX]"), "")
    val cleaned = stripped.filterNot { it.isWhitespace() || it == '_' || it == ',' || it == ':' }
    for (i in cleaned.indices) {
        require(hexNibble(cleaned[i]) >= 0) {
            "Invalid hex character '${cleaned[i]}' in payload for '$qualifiedImportName' (expected [0-9a-fA-F])."
        }
    }
    require(cleaned.length % 2 == 0) {
        "Hex payload for '$qualifiedImportName' must have an even number of digits (got ${cleaned.length})."
    }
    return ByteArray(cleaned.length / 2) { idx ->
        val hi = hexNibble(cleaned[idx * 2])
        val lo = hexNibble(cleaned[idx * 2 + 1])
        ((hi shl 4) or lo).toByte()
    }
}

/** Embedded Chasm 2.5.0 verification and smoke-test configuration. */
public abstract class VerifyExtension @Inject constructor(objects: ObjectFactory) {
    /** Enables `k2wasmVerify` (default `true`). */
    public val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Runs Chasm 2.5.0 decode/validate/instantiate/smoke calls (default `true`). */
    public val runChasm: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Instantiates the validated module in Chasm (default `true`). */
    public val instantiateModule: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Invokes the reactor [initializeExportName] export if present after instantiation (default `true`). */
    public val invokeInitialize: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Auto-stubs unbound non-WASI numeric/void host imports with zero returns (default `true`). */
    public val autoStubHostImports: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Automatically applies `@WasmFuelBudget` annotations to matching smoke calls without an explicit `maxFuel` (default `true`). */
    public val enforceFuelBudgets: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Automatically provisions an imported linear `memory` when requested by the module (default `false`). */
    public val autoProvisionImportedMemory: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Default per-call Chasm fuel budget when neither `maxFuel` nor `@WasmFuelBudget` applies (`> 0`). */
    public val fuelBudgetPerCall: Property<Long> = objects.property(Long::class.java).convention(10_000_000L)

    /** Name of the exported linear memory used by mocks and captures (default `"memory"`). */
    public val memoryExportName: Property<String> = objects.property(String::class.java).convention("memory")

    /** Name of the reactor initialization export invoked after instantiation (default `"_initialize"`). */
    public val initializeExportName: Property<String> = objects.property(String::class.java).convention("_initialize")

    /**
     * When `true`, mocks, captures, or host-call expectations referencing imports absent from the
     * final `.wasm` fail verification instead of emitting warnings (default `false` for DCE tolerance).
     */
    public val failOnUnusedMocks: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    public val mockI32Returns: MapProperty<String, Int> = objects.mapProperty(String::class.java, Int::class.javaObjectType).convention(emptyMap())
    public val mockI64Returns: MapProperty<String, Long> = objects.mapProperty(String::class.java, Long::class.javaObjectType).convention(emptyMap())
    public val mockF32Returns: MapProperty<String, Float> = objects.mapProperty(String::class.java, Float::class.javaObjectType).convention(emptyMap())
    public val mockF64Returns: MapProperty<String, Double> = objects.mapProperty(String::class.java, Double::class.javaObjectType).convention(emptyMap())
    public val mockVoidImports: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())
    public val mockMemoryWrites: ListProperty<MockMemoryWrite> = objects.listProperty(MockMemoryWrite::class.java).convention(emptyList())
    /**
     * Custom host-agnostic Chasm import callbacks (when non-empty, `k2wasmVerify` disables
     * build-cache, incremental `UP-TO-DATE`, and configuration-cache reuse).
     */
    public val customHostImports: MapProperty<String, CustomHostImport> =
        objects.mapProperty(String::class.java, CustomHostImport::class.java).convention(emptyMap())
    public val memoryCaptures: ListProperty<HostCallMemoryCapture> = objects.listProperty(HostCallMemoryCapture::class.java).convention(emptyList())
    public val expectedHostCalls: ListProperty<ExpectedHostCall> = objects.listProperty(ExpectedHostCall::class.java).convention(emptyList())
    public val smokeCalls: ListProperty<SmokeCallConfig> = objects.listProperty(SmokeCallConfig::class.java).convention(emptyList())

    /** Registers a stateful or argument-dependent [CustomHostImport] for [qualifiedImportName]. */
    public fun hostImport(qualifiedImportName: String, handler: CustomHostImport) {
        customHostImports.put(qualifiedImportName, handler)
    }

    public fun i32(value: Int): WasmValue = WasmValue.I32(value)
    public fun i64(value: Long): WasmValue = WasmValue.I64(value)
    public fun f32(value: Float): WasmValue = WasmValue.F32(value)
    public fun f64(value: Double): WasmValue = WasmValue.F64(value)

    /** Wildcard placeholder matching any argument value at that position in [expectCall] / [expectNoCall]. */
    public fun anyArg(): WasmValue? = null

    public fun mockI32(qualifiedImportName: String, returnValue: Int) {
        mockI32Returns.put(qualifiedImportName, returnValue)
    }

    public fun mockI64(qualifiedImportName: String, returnValue: Long) {
        mockI64Returns.put(qualifiedImportName, returnValue)
    }

    public fun mockF32(qualifiedImportName: String, returnValue: Float) {
        mockF32Returns.put(qualifiedImportName, returnValue)
    }

    public fun mockF64(qualifiedImportName: String, returnValue: Double) {
        mockF64Returns.put(qualifiedImportName, returnValue)
    }

    /** Explicitly binds a void-returning host import (useful when `autoStubHostImports = false`). */
    public fun mockVoid(vararg qualifiedImportNames: String) {
        mockVoidImports.addAll(qualifiedImportNames.toList())
    }

    /**
     * Stubs a host import to write [bytes] into guest linear memory at parameter [ptrParamIndex]
     * (clamped by [capParamIndex] when non-null). Call multiple times for the same import name to
     * enqueue sequential payloads (the last entry repeats for subsequent calls).
     */
    public fun mockBytes(
        qualifiedImportName: String,
        bytes: ByteArray,
        ptrParamIndex: Int = 0,
        capParamIndex: Int? = 1,
        returnI32: Int? = null,
    ) {
        mockMemoryWrites.add(MockMemoryWrite(qualifiedImportName, bytes.copyOf(), ptrParamIndex, capParamIndex, returnI32))
    }

    /** Hex-string convenience overload for [mockBytes] (whitespace, underscores, colons, commas, and `0x` ignored). */
    public fun mockBytesHex(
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
    public fun expectCall(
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
    public fun expectCallHex(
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
    public fun expectNoCall(qualifiedImportName: String, args: List<WasmValue?>? = null) {
        expectedHostCalls.add(ExpectedHostCall(qualifiedImportName, expectedArgs = args, expectedCount = 0))
    }

    public fun smokeCall(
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

    /** Groovy/Java-friendly overload accepting a Gradle [Action]. */
    public fun smokeCall(
        exportName: String,
        args: List<Int>,
        expectedI32: Int?,
        expectTrap: Boolean,
        maxFuel: Long?,
        configure: Action<SmokeCallExpectationsBuilder>,
    ) {
        val builder = SmokeCallExpectationsBuilder()
        configure.execute(builder)
        smokeCalls.add(SmokeCallConfig(exportName, args, expectedI32, expectTrap, maxFuel, expectedHostCalls = builder.expectations.toList()))
    }

    /** Typed smoke call accepting [i32], [i64], [f32], and [f64] arguments and expected returns. */
    public fun smokeCallTyped(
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

    /** Groovy/Java-friendly overload accepting a Gradle [Action]. */
    public fun smokeCallTyped(
        exportName: String,
        args: List<WasmValue>,
        expected: WasmValue?,
        expectTrap: Boolean,
        maxFuel: Long?,
        configure: Action<SmokeCallExpectationsBuilder>,
    ) {
        val builder = SmokeCallExpectationsBuilder()
        configure.execute(builder)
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

public data class BundleSourceEntry(
    val sourcePath: String,
    val archivePrefix: String,
) : Serializable

/** Deterministic ZIP bundling configuration (`k2wasmPack`). */
public abstract class BundleExtension @Inject constructor(
    objects: ObjectFactory,
    private val layout: ProjectLayout,
) {
    public val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    public val outputFile: RegularFileProperty = objects.fileProperty()
    public val entryName: Property<String> = objects.property(String::class.java)
    public val compressionLevel: Property<Int> = objects.property(Int::class.java).convention(9)
    public val emitSha256: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** When `true`, includes the generated deterministic `<module>-abi.json` descriptor inside the bundle. */
    public val includeAbiDescriptor: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Archive entry path for the bundled ABI descriptor when [includeAbiDescriptor] is `true` (default `"abi.json"`). */
    public val abiDescriptorEntryName: Property<String> = objects.property(String::class.java).convention("abi.json")
    public val forbiddenArchivePrefixes: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())
    internal val sources: ListProperty<BundleSourceEntry> = objects.listProperty(BundleSourceEntry::class.java).convention(emptyList())
    internal val trackedFiles: ConfigurableFileCollection = objects.fileCollection()

    /**
     * Includes a file or directory (recursively) into the deterministic archive.
     *
     * When [source] is a file, [into] sets its exact directory prefix (empty = archive root).
     * When [source] is a directory, its contents are placed under [into] (or the directory's name when [into] is empty).
     */
    public fun include(source: File, into: String = "") {
        val resolved = if (source.isAbsolute) source else File(layout.projectDirectory.asFile, source.path)
        val prefix = into.trim('/')
        sources.add(BundleSourceEntry(resolved.absolutePath, prefix))
        trackedFiles.from(resolved)
    }

    /** Convenience overload resolving a path relative to the project directory. */
    public fun include(relativePath: String, into: String = "") {
        include(layout.projectDirectory.file(relativePath).asFile, into)
    }

    /** Lazy overload preserving Gradle task dependencies for a generated [RegularFile]. */
    @JvmName("includeRegularFile")
    public fun include(fileProvider: Provider<RegularFile>, into: String = "") {
        val prefix = into.trim('/')
        sources.add(fileProvider.map { BundleSourceEntry(it.asFile.absolutePath, prefix) })
        trackedFiles.from(fileProvider)
    }

    /** Lazy overload preserving Gradle task dependencies for a generated [Directory]. */
    @JvmName("includeDirectory")
    public fun include(dirProvider: Provider<Directory>, into: String = "") {
        val prefix = into.trim('/')
        sources.add(dirProvider.map { BundleSourceEntry(it.asFile.absolutePath, prefix) })
        trackedFiles.from(dirProvider)
    }

    /** Lazy overload preserving Gradle task dependencies for a [FileCollection]. */
    public fun include(files: FileCollection, into: String = "") {
        val prefix = into.trim('/')
        sources.addAll(files.elements.map { locations -> locations.map { BundleSourceEntry(it.asFile.absolutePath, prefix) } })
        trackedFiles.from(files)
    }

    /** Rejects any bundled file whose normalized archive path matches [prefixes] on segment boundaries (e.g. `"assets/minecraft/"`). */
    public fun forbidPathPrefix(vararg prefixes: String) {
        forbiddenArchivePrefixes.addAll(prefixes.toList())
    }
}

public data class ComponentAdapterEntry(
    val moduleName: String?,
    val adapterPath: String,
) : Serializable

/** Configures optional post-optimization WebAssembly Component Model wrapping via `wasm-tools`. */
public abstract class ComponentExtension @Inject constructor(
    objects: ObjectFactory,
    private val layout: ProjectLayout,
    providers: ProviderFactory,
) {
    private val cliWasmTools: Provider<String> =
        providers.gradleProperty("k2wasm.wasmTools").trimmedNonEmpty()

    /** Enables the `k2wasmComponentize` task (default `false`). */
    public val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Preserves and allows `component-type:*` custom sections when [enabled] is `true` (default `true`). */
    public val preserveComponentTypeSections: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Path or `PATH` command name for `wasm-tools` (overridden by `-Pk2wasm.wasmTools=...`). */
    public val wasmToolsExecutable: Property<String> = objects.property(String::class.java)
        .convention(cliWasmTools.orElse("wasm-tools"))

    /** Active [wasmToolsExecutable] after applying `-Pk2wasm.wasmTools` (CLI > DSL > default). */
    public val effectiveWasmToolsExecutable: Provider<String> = cliWasmTools.orElse(wasmToolsExecutable)

    /** Directory containing WIT definitions (mutually exclusive with [witFile]). */
    public val witDirectory: DirectoryProperty = objects.directoryProperty()

    /** Single `.wit` file to embed (mutually exclusive with [witDirectory]). */
    public val witFile: RegularFileProperty = objects.fileProperty()

    /** Optional WIT world name passed to `wasm-tools component embed --world`. */
    public val world: Property<String> = objects.property(String::class.java)

    /** Optional Canonical ABI string encoding (`"utf8"`, `"utf16"`, or `"compact-utf16"`). */
    public val encoding: Property<String> = objects.property(String::class.java)

    /** Optional unstable WIT feature names passed to `wasm-tools component embed --features`. */
    public val witFeatures: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Extra raw arguments passed to `wasm-tools component embed`. */
    public val extraEmbedArgs: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Extra raw arguments passed to `wasm-tools component new`. */
    public val extraNewArgs: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    internal val adapters: ListProperty<ComponentAdapterEntry> =
        objects.listProperty(ComponentAdapterEntry::class.java).convention(emptyList())
    internal val trackedAdapterFiles: ConfigurableFileCollection = objects.fileCollection()

    /** Runs `wasm-tools validate` on the emitted component (default `true`). */
    public val validate: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Explicit feature names for `wasm-tools validate --features` (empty = derived from resolved target/profile). */
    public val validateFeatures: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Output file for the componentized `.wasm` (defaults to `<outputDirectory>/<moduleName>.component.wasm`). */
    public val outputFile: RegularFileProperty = objects.fileProperty()

    /** Writes `<outputFile>.sha256` alongside the component (default `true`). */
    public val emitSha256: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** When `true` (default) and [enabled] is `true`, `k2wasmPack` bundles the component `.wasm` instead of the core module. */
    public val packComponent: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** When `true` (default) and [enabled] is `true`, hooks `k2wasmComponentize` into Gradle's `check` lifecycle task. */
    public val wireIntoCheck: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Enables Kotlin/Wasm Canonical ABI WIT bindings generation via `k2wasmGenerateWitBindings` (default `false`). */
    public val generateBindings: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Target Kotlin package for generated WIT bindings (required when [generateBindings] is `true`). */
    public val bindingsPackage: Property<String> = objects.property(String::class.java)

    /** Output source directory for generated WIT bindings (defaults to `build/generated/k2wasm/wit/kotlin`). */
    public val bindingsOutputDirectory: DirectoryProperty = objects.directoryProperty()
        .convention(layout.buildDirectory.dir("generated/k2wasm/wit/kotlin"))

    /**
     * Maps WIT export names (interface name, qualified interface name, or world function name) to
     * Kotlin expressions implementing them (for example, `"views" to "com.example.MyViews"`).
     */
    public val exportImpls: MapProperty<String, String> = objects.mapProperty(String::class.java, String::class.java)
        .convention(emptyMap())

    /** Enables WIT Kotlin bindings generation for [packageName] and optional [exportImpls]. */
    public fun generateBindings(packageName: String, exportImpls: Map<String, String> = emptyMap()) {
        WitBindingsConfig(packageName = packageName, exportImpls = exportImpls)
        generateBindings.set(true)
        bindingsPackage.set(packageName)
        if (exportImpls.isNotEmpty()) {
            this.exportImpls.putAll(exportImpls)
        }
    }

    /** Registers a Kotlin expression implementing the WIT export named [exportName]. */
    public fun exportImpl(exportName: String, kotlinExpression: String) {
        require(exportName.isNotBlank()) { "WIT export name must not be blank." }
        require(kotlinExpression.isNotBlank()) { "WIT export implementation expression for '$exportName' must not be blank." }
        exportImpls.put(exportName, kotlinExpression)
    }

    /** Validates and sets [encoding] eagerly (`"utf8"`, `"utf16"`, or `"compact-utf16"`). */
    public fun encoding(value: String) {
        encoding.set(ComponentPipeline.normalizeEncoding(value))
    }

    /**
     * Sets either [witFile] (when [path] ends with `.wit`) or [witDirectory] without touching the
     * filesystem at configuration time (use [witDir] or [witFile] for extension-less files or
     * `.wit`-suffixed directories).
     */
    public fun wit(path: File) {
        if (path.extension.equals("wit", ignoreCase = true)) {
            witFile(path)
        } else {
            witDir(path)
        }
    }

    /** Convenience overload resolving a WIT file or directory relative to the project directory. */
    public fun wit(relativePath: String) {
        wit(layout.projectDirectory.file(relativePath).asFile)
    }

    /** Configures [witDirectory] explicitly from [dir]. */
    public fun witDir(dir: File) {
        witFile.unset()
        witDirectory.set(dir)
    }

    /** Configures [witDirectory] explicitly relative to the project directory. */
    public fun witDir(relativePath: String) {
        witDir(layout.projectDirectory.dir(relativePath).asFile)
    }

    /** Lazy overload wiring a generated WIT [Directory] with automatic Gradle task dependencies. */
    public fun witDir(dirProvider: Provider<Directory>) {
        witFile.unset()
        witDirectory.set(dirProvider)
    }

    /** Configures [witFile] explicitly from [file]. */
    public fun witFile(file: File) {
        witDirectory.unset()
        witFile.set(file)
    }

    /** Configures [witFile] explicitly relative to the project directory. */
    public fun witFile(relativePath: String) {
        witFile(layout.projectDirectory.file(relativePath).asFile)
    }

    /** Lazy overload wiring a generated `.wit` [RegularFile] with automatic Gradle task dependencies. */
    public fun witFile(fileProvider: Provider<RegularFile>) {
        witDirectory.unset()
        witFile.set(fileProvider)
    }

    /** Adds a core-module adapter passed as `--adapt <moduleName>=<file>` to `wasm-tools component new`. */
    public fun adapt(moduleName: String, file: File) {
        val resolved = if (file.isAbsolute) file else File(layout.projectDirectory.asFile, file.path)
        adapters.add(ComponentAdapterEntry(moduleName.trim().takeIf { it.isNotEmpty() }, resolved.absolutePath))
        trackedAdapterFiles.from(resolved)
    }

    /** Convenience overload resolving [relativePath] relative to the project directory. */
    public fun adapt(moduleName: String, relativePath: String) {
        adapt(moduleName, layout.projectDirectory.file(relativePath).asFile)
    }

    /** Lazy overload wiring a generated adapter `.wasm` with automatic Gradle task dependencies. */
    public fun adapt(moduleName: String, fileProvider: Provider<RegularFile>) {
        val trimmed = moduleName.trim().takeIf { it.isNotEmpty() }
        adapters.add(fileProvider.map { ComponentAdapterEntry(trimmed, it.asFile.absolutePath) })
        trackedAdapterFiles.from(fileProvider)
    }

    /** Adds an adapter passed as `--adapt <file>` to `wasm-tools component new`. */
    public fun adapt(file: File) {
        val resolved = if (file.isAbsolute) file else File(layout.projectDirectory.asFile, file.path)
        adapters.add(ComponentAdapterEntry(null, resolved.absolutePath))
        trackedAdapterFiles.from(resolved)
    }

    /** Convenience overload resolving [relativePath] relative to the project directory. */
    public fun adapt(relativePath: String) {
        adapt(layout.projectDirectory.file(relativePath).asFile)
    }

    /** Lazy overload wiring a generated unnamed adapter `.wasm` with automatic Gradle task dependencies. */
    public fun adapt(fileProvider: Provider<RegularFile>) {
        adapters.add(fileProvider.map { ComponentAdapterEntry(null, it.asFile.absolutePath) })
        trackedAdapterFiles.from(fileProvider)
    }
}

// Provider.filter is Gradle's @Incubating replacement for returning null from Provider.map.
@Suppress("UnstableApiUsage")
private fun Provider<String>.trimmedNonEmpty(): Provider<String> = map { it.trim() }.filter { it.isNotEmpty() }
