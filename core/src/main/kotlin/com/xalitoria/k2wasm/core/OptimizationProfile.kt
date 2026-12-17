package com.xalitoria.k2wasm.core

import java.io.Serializable

/**
 * Data-driven Binaryen (`wasm-opt`) pass recipe used by [OptimizationProfileSpec].
 *
 * Separating the pass sequence from [OptimizationProfile] allows downstream users to compose custom
 * optimization profiles (and clearly distinguishes `BALANCED` from `FAST` without hidden branching).
 */
public data class BinaryenPassRecipe(
    val preludeArgs: List<String> = emptyList(),
    val closedWorldArgs: List<String> = emptyList(),
    val mainArgs: List<String> = emptyList(),
    val closedWorldPostArgs: List<String> = emptyList(),
    val postGlobalEffectsArgs: List<String> = emptyList(),
    val epilogueArgs: List<String> = emptyList(),
    val debugMode: Boolean = false,
) : Serializable

/** Open, serializable optimization profile descriptor backed by [OptimizationProfile] presets. */
public data class OptimizationProfileSpec(
    val cliName: String,
    val description: String,
    val isDebug: Boolean,
    val useTrapsInsteadOfExceptions: Boolean,
    val disableArrayRangeChecks: Boolean,
    val disableDebugInfo: Boolean,
    val disableKClassFqn: Boolean,
    val enableTailCalls: Boolean,
    val enableAdvancedOptimizations: Boolean,
    val stripPreconditionMessages: Boolean,
    val stripAssertions: Boolean,
    val stripCustomSections: Boolean,
    val closedWorld: Boolean,
    val converge: Boolean,
    val binaryenRecipe: BinaryenPassRecipe,
) : Serializable

/**
 * Open, serializable WebAssembly runtime-target capability descriptor backed by [WasmRuntimeTarget]
 * presets. Downstream host embedders (e.g. WAMR, WasmEdge, Chicory, Extism, or pure-MVP runtimes)
 * can construct custom instances without modifying the enum.
 */
public data class WasmTargetSpec(
    val cliName: String,
    val supportsTailCall: Boolean,
    val supportsExceptionHandling: Boolean,
    val supportsStackSwitching: Boolean,
    val supportsSimd: Boolean,
    val supportsMemory64: Boolean,
    val supportsThreads: Boolean,
    val supportsMultiValue: Boolean,
    val supportsGc: Boolean = true,
    val supportsReferenceTypes: Boolean = true,
    val supportsBulkMemory: Boolean = true,
    val supportsNontrappingFloatToInt: Boolean = true,
    val supportsSignExt: Boolean = true,
    val supportsMutableGlobals: Boolean = true,
    /**
     * Enables typed function references (`function-references`). Always forbidden when
     * [supportsReferenceTypes] is `false`. Note that Binaryen 133+ folded typed function references
     * into `--enable-gc` and deprecated `--enable-typed-function-references`, so this flag is
     * enforced via [forbiddenFeatureNames] without emitting a deprecated `wasm-opt` flag.
     * Setting `supportsGc = true` with `supportsReferenceTypes = false` or
     * `supportsFunctionReferences = false` is contradictory because `--enable-gc` implies reference
     * types and typed function references, and is rejected with an [IllegalArgumentException] (also
     * set `supportsGc = false`).
     */
    val supportsFunctionReferences: Boolean = true,
    /** Enables multiple linear memories (`multi-memory`; Binaryen `--enable-multimemory`). */
    val supportsMultiMemory: Boolean = true,
    /** Enables extended constant expressions (`extended-const`; Binaryen `--enable-extended-const`). */
    val supportsExtendedConst: Boolean = true,
) : Serializable {
    init {
        require(!(supportsGc && !supportsReferenceTypes)) {
            "Target spec '$cliName' cannot set supportsGc = true with supportsReferenceTypes = false: " +
                "WasmGC implies reference types. Set supportsGc = false as well if reference types are unsupported."
        }
        require(!(supportsGc && !supportsFunctionReferences)) {
            "Target spec '$cliName' cannot set supportsGc = true with supportsFunctionReferences = false: " +
                "WasmGC implies typed function references. Set supportsGc = false as well if typed function references are unsupported."
        }
    }
    public fun forbiddenFeatureNames(): Set<String> = buildSet {
        if (!supportsGc) add("gc")
        if (!supportsExceptionHandling) add("exception-handling")
        if (!supportsBulkMemory) add("bulk-memory")
        if (!supportsMultiValue) add("multivalue")
        if (!supportsStackSwitching) add("stack-switching")
        if (!supportsSimd) {
            add("simd")
            add("relaxed-simd")
        }
        if (!supportsMemory64) add("memory64")
        if (!supportsThreads) add("threads")
        if (!supportsTailCall) add("tail-call")
        if (!supportsReferenceTypes) add("reference-types")
        if (!supportsReferenceTypes || !supportsFunctionReferences) add("function-references")
        if (!supportsMultiMemory) add("multi-memory")
        if (!supportsExtendedConst) add("extended-const")
        if (!supportsNontrappingFloatToInt) add("nontrapping-fptoint")
        if (!supportsSignExt) add("sign-ext")
        if (!supportsMutableGlobals) add("mutable-globals")
    }
}

private val TINY_CLOSED_WORLD_ARGS: List<String> = listOf(
    "--type-ssa",
    "-Oz",
    "--gufa-optimizing",
    "-Oz",
    "--type-merging",
    "--type-finalizing",
    "--unsubtyping",
    "--signature-pruning",
    "--signature-refining",
    "--cfp",
)

private val TINY_MAIN_ARGS: List<String> = listOf(
    "--dae-optimizing",
    "--optimize-casts",
    "--remove-unused-types",
    "--dce",
    "--vacuum",
    "--remove-unused-module-elements",
    "--remove-unused-names",
    "--merge-blocks",
    "--merge-locals",
    "--duplicate-function-elimination",
    "--duplicate-import-elimination",
)

/**
 * Rust-inspired build profiles controlling Kotlin/Wasm compiler flags, IR trimming, Binaryen
 * (`wasm-opt`) optimization pipelines, and deterministic custom-section stripping.
 */
public enum class OptimizationProfile(
    public val cliName: String,
    public val description: String,
    public val useTrapsInsteadOfExceptions: Boolean,
    public val disableArrayRangeChecks: Boolean,
    public val disableDebugInfo: Boolean,
    public val disableKClassFqn: Boolean,
    public val enableTailCalls: Boolean,
    public val enableAdvancedOptimizations: Boolean,
    public val stripPreconditionMessages: Boolean,
    public val stripAssertions: Boolean,
    public val stripCustomSections: Boolean,
    public val closedWorld: Boolean,
    public val converge: Boolean,
    public val binaryenRecipe: BinaryenPassRecipe,
) {
    /** Fast development-friendly profile keeping debug info and Kotlin exceptions intact. */
    DEBUG(
        cliName = "debug",
        description = "Fast incremental-friendly output keeping debug names and Kotlin exceptions.",
        useTrapsInsteadOfExceptions = false,
        disableArrayRangeChecks = false,
        disableDebugInfo = false,
        disableKClassFqn = false,
        enableTailCalls = false,
        enableAdvancedOptimizations = false,
        stripPreconditionMessages = false,
        stripAssertions = false,
        stripCustomSections = false,
        closedWorld = false,
        converge = false,
        binaryenRecipe = BinaryenPassRecipe(
            epilogueArgs = listOf("-O1"),
            debugMode = true,
        ),
    ),

    /** Balanced production profile (similar to Rust `opt-level = "s"` with unwinding kept). */
    BALANCED(
        cliName = "balanced",
        description = "Balanced size and speed; keeps Kotlin exception handling and safe bounds checks.",
        useTrapsInsteadOfExceptions = false,
        disableArrayRangeChecks = false,
        disableDebugInfo = true,
        disableKClassFqn = true,
        enableTailCalls = true,
        enableAdvancedOptimizations = true,
        stripPreconditionMessages = false,
        stripAssertions = true,
        stripCustomSections = true,
        closedWorld = true,
        converge = false,
        binaryenRecipe = BinaryenPassRecipe(
            preludeArgs = listOf("--generate-global-effects"),
            closedWorldArgs = listOf("--type-ssa", "-Os", "--gufa", "--type-merging"),
            mainArgs = listOf("--remove-unused-module-elements"),
            postGlobalEffectsArgs = listOf("--discard-global-effects"),
            epilogueArgs = listOf("-Os", "-Oz"),
        ),
    ),

    /** Speed-oriented profile (similar to Rust `opt-level = 3`, with traps or exceptions selectable). */
    FAST(
        cliName = "fast",
        description = "Throughput-first optimization with aggressive inlining and tail calls.",
        useTrapsInsteadOfExceptions = false,
        disableArrayRangeChecks = false,
        disableDebugInfo = true,
        disableKClassFqn = true,
        enableTailCalls = true,
        enableAdvancedOptimizations = true,
        stripPreconditionMessages = false,
        stripAssertions = true,
        stripCustomSections = true,
        closedWorld = true,
        converge = false,
        binaryenRecipe = BinaryenPassRecipe(
            preludeArgs = listOf("--inline-functions-with-loops", "--generate-global-effects"),
            closedWorldArgs = listOf("--type-ssa", "-O3", "-O3", "--gufa", "-O3", "--type-merging"),
            mainArgs = listOf("--remove-unused-module-elements"),
            postGlobalEffectsArgs = listOf("--discard-global-effects"),
            epilogueArgs = listOf("-O3", "-Oz"),
        ),
    ),

    /**
     * Size-first profile (similar to Rust `opt-level = "z"`, `lto = true`, `panic = "abort"`).
     *
     * Converts Kotlin throws into Wasm `unreachable` traps (still 100% sandbox-safe), disables
     * debug metadata and `KClass.qualifiedName`, strips lazy `require`/`check` message lambdas,
     * and runs a closed-world Binaryen `-Oz` + `--gufa` + `--type-merging` pipeline.
     */
    TINY(
        cliName = "tiny",
        description = "Rust-like opt-level=\"z\" + panic=\"abort\": traps instead of exceptions, stripped metadata, closed-world -Oz.",
        useTrapsInsteadOfExceptions = true,
        disableArrayRangeChecks = false,
        disableDebugInfo = true,
        disableKClassFqn = true,
        enableTailCalls = true,
        enableAdvancedOptimizations = true,
        stripPreconditionMessages = true,
        stripAssertions = true,
        stripCustomSections = true,
        closedWorld = true,
        converge = false,
        binaryenRecipe = BinaryenPassRecipe(
            preludeArgs = listOf("--generate-global-effects"),
            closedWorldArgs = TINY_CLOSED_WORLD_ARGS,
            mainArgs = TINY_MAIN_ARGS,
            closedWorldPostArgs = listOf(
                "--gufa-optimizing",
                "-Oz",
                "--remove-unused-module-elements",
                "--remove-unused-types",
            ),
            postGlobalEffectsArgs = listOf("--discard-global-effects"),
            epilogueArgs = listOf("-Oz"),
        ),
    ),

    /**
     * Maximum-compression profile on top of [TINY].
     *
     * Also disables Kotlin's redundant `IndexOutOfBoundsException` range-check wrappers (WasmGC
     * `array.get`/`array.set` and linear memory remain 100% memory-safe and trap on out-of-bounds)
     * and enables Binaryen `--converge` to iterate until the fixed point.
     */
    ULTRA_TINY(
        cliName = "ultra-tiny",
        description = "Smallest possible output: TINY + hardware Wasm bounds trapping + Binaryen --converge fixed point.",
        useTrapsInsteadOfExceptions = true,
        disableArrayRangeChecks = true,
        disableDebugInfo = true,
        disableKClassFqn = true,
        enableTailCalls = true,
        enableAdvancedOptimizations = true,
        stripPreconditionMessages = true,
        stripAssertions = true,
        stripCustomSections = true,
        closedWorld = true,
        converge = true,
        binaryenRecipe = BinaryenPassRecipe(
            preludeArgs = listOf("--low-memory-unused", "--generate-global-effects"),
            closedWorldArgs = TINY_CLOSED_WORLD_ARGS,
            mainArgs = TINY_MAIN_ARGS,
            postGlobalEffectsArgs = listOf("--discard-global-effects"),
            epilogueArgs = listOf("-Oz"),
        ),
    ),
    ;

    public fun toSpec(): OptimizationProfileSpec = OptimizationProfileSpec(
        cliName = cliName,
        description = description,
        isDebug = this == DEBUG,
        useTrapsInsteadOfExceptions = useTrapsInsteadOfExceptions,
        disableArrayRangeChecks = disableArrayRangeChecks,
        disableDebugInfo = disableDebugInfo,
        disableKClassFqn = disableKClassFqn,
        enableTailCalls = enableTailCalls,
        enableAdvancedOptimizations = enableAdvancedOptimizations,
        stripPreconditionMessages = stripPreconditionMessages,
        stripAssertions = stripAssertions,
        stripCustomSections = stripCustomSections,
        closedWorld = closedWorld,
        converge = converge,
        binaryenRecipe = binaryenRecipe,
    )

    public companion object {
        public fun parse(raw: String): OptimizationProfile = when (raw.trim().lowercase().replace('_', '-')) {
            "debug", "dev" -> DEBUG
            "balanced", "default", "s", "os" -> BALANCED
            "fast", "speed", "o3" -> FAST
            "tiny", "size", "small", "z", "oz" -> TINY
            "ultra-tiny", "ultratiny", "min", "minimal" -> ULTRA_TINY
            else -> throw IllegalArgumentException(
                "Unknown optimization profile '$raw' (expected: ${entries.joinToString(" | ") { it.cliName }})",
            )
        }
    }
}

/**
 * Target WebAssembly execution engine capability profile preset.
 *
 * Prevents `wasm-opt` from enabling or emitting proposals unsupported by the host runtime (for
 * example, Kotlin 2.5.0's default Binaryen config passes `--enable-stack-switching`, which pure
 * interpreters like Chasm 2.5.0 do not support).
 */
public enum class WasmRuntimeTarget(
    public val cliName: String,
    public val supportsTailCall: Boolean,
    public val supportsExceptionHandling: Boolean,
    public val supportsStackSwitching: Boolean,
    public val supportsSimd: Boolean,
    public val supportsMemory64: Boolean,
    public val supportsThreads: Boolean,
    public val supportsMultiValue: Boolean,
    public val supportsMultiMemory: Boolean = true,
    public val supportsExtendedConst: Boolean = true,
) {
    /** Chasm 2.5.0 (Wasm 3.0 + GC + EH + tail-call + multi-memory; no SIMD, memory64, or stack-switching). */
    CHASM(
        cliName = "chasm",
        supportsTailCall = true,
        supportsExceptionHandling = true,
        supportsStackSwitching = false,
        supportsSimd = false,
        supportsMemory64 = false,
        supportsThreads = false,
        supportsMultiValue = true,
    ),

    /**
     * Wasmtime 47+ (Wasm 3.0 + Tier-1 GC + EH + tail-call + SIMD + memory64 + threads).
     *
     * Leaves [supportsStackSwitching] disabled by default because Wasmtime keeps stack-switching
     * opt-in (off by default in embedded hosts and the CLI); opt in via `enableStackSwitching = true`
     * when targeting a host that enables it. Note that Kotlin/Wasm binaries using objects, strings,
     * collections, or linear-memory allocation require enabling Wasmtime's `gc` feature (plus a
     * collector such as `gc-copying`) and `wasm_exceptions` unless compiled with traps (`tiny`).
     */
    WASMTIME(
        cliName = "wasmtime",
        supportsTailCall = true,
        supportsExceptionHandling = true,
        supportsStackSwitching = false,
        supportsSimd = true,
        supportsMemory64 = true,
        supportsThreads = true,
        supportsMultiValue = true,
    ),

    /** Portable WebAssembly 3.0 baseline (GC + EH + tail-call; avoids stack-switching/threads/SIMD). */
    PORTABLE_WASM_3(
        cliName = "wasm3",
        supportsTailCall = true,
        supportsExceptionHandling = true,
        supportsStackSwitching = false,
        supportsSimd = false,
        supportsMemory64 = false,
        supportsThreads = false,
        supportsMultiValue = true,
    ),

    /** Conservative WasmGC runtime without tail calls, multi-memory, or extended-const (older engines or strict embedded hosts). */
    CONSERVATIVE_GC(
        cliName = "conservative-gc",
        supportsTailCall = false,
        supportsExceptionHandling = true,
        supportsStackSwitching = false,
        supportsSimd = false,
        supportsMemory64 = false,
        supportsThreads = false,
        supportsMultiValue = true,
        supportsMultiMemory = false,
        supportsExtendedConst = false,
    ),
    ;

    public fun toSpec(): WasmTargetSpec = WasmTargetSpec(
        cliName = cliName,
        supportsTailCall = supportsTailCall,
        supportsExceptionHandling = supportsExceptionHandling,
        supportsStackSwitching = supportsStackSwitching,
        supportsSimd = supportsSimd,
        supportsMemory64 = supportsMemory64,
        supportsThreads = supportsThreads,
        supportsMultiValue = supportsMultiValue,
        supportsMultiMemory = supportsMultiMemory,
        supportsExtendedConst = supportsExtendedConst,
    )

    public fun forbiddenFeatureNames(): Set<String> = toSpec().forbiddenFeatureNames()

    public companion object {
        public fun parse(raw: String): WasmRuntimeTarget = when (raw.trim().lowercase().replace('_', '-')) {
            "chasm", "chasm-2.5" -> CHASM
            "wasmtime", "wasmtime-47", "wasmtime-50" -> WASMTIME
            "wasm3", "portable", "portable-wasm-3", "wasm-3.0" -> PORTABLE_WASM_3
            "conservative", "conservative-gc", "gc" -> CONSERVATIVE_GC
            else -> throw IllegalArgumentException(
                "Unknown runtime target '$raw' (expected: ${entries.joinToString(" | ") { it.cliName }})",
            )
        }
    }
}

/** Explicit nullable overrides passed to [ResolvedOptimizationSettings.resolve]. */
public data class OptimizationOverrides(
    val useTrapsInsteadOfExceptions: Boolean? = null,
    val disableArrayRangeChecks: Boolean? = null,
    val disableDebugInfo: Boolean? = null,
    val disableKClassFqn: Boolean? = null,
    val enableTailCalls: Boolean? = null,
    val enableStackSwitching: Boolean? = null,
    val enableSimd: Boolean? = null,
    val enableMemory64: Boolean? = null,
    val enableThreads: Boolean? = null,
    val enableAdvancedOptimizations: Boolean? = null,
    val stripPreconditionMessages: Boolean? = null,
    val stripAssertions: Boolean? = null,
    val stripCustomSections: Boolean? = null,
    val preserveCustomSections: Set<String> = emptySet(),
    val dropComponentModelExports: Boolean? = null,
    val dropExports: Set<String> = emptySet(),
    val convertStartToInitialize: Boolean = false,
    val ensureReactorInitialize: Boolean = false,
    val closedWorld: Boolean? = null,
    val converge: Boolean? = null,
    val fastMath: Boolean? = null,
    val ignoreImplicitTraps: Boolean? = null,
    val trapsNeverHappen: Boolean? = null,
    val customBinaryenArgs: List<String>? = null,
    val extraBinaryenArgs: List<String> = emptyList(),
    val componentEnabled: Boolean = false,
    val preserveComponentTypeSections: Boolean = true,
) : Serializable

/**
 * Resolved compilation and Binaryen settings computed from an [OptimizationProfileSpec], a
 * [WasmTargetSpec], and optional [OptimizationOverrides].
 *
 * Prefer constructing via [ResolvedOptimizationSettings.resolve] so derived invariants (such as
 * disabling `--traps-never-happen` whenever `useTrapsInsteadOfExceptions` is `true`, and respecting
 * `componentEnabled` for `cabi_realloc` and `component-type:*`) are resolved in one place.
 */
@ConsistentCopyVisibility
public data class ResolvedOptimizationSettings internal constructor(
    val useTrapsInsteadOfExceptions: Boolean,
    val disableArrayRangeChecks: Boolean,
    val disableDebugInfo: Boolean,
    val disableKClassFqn: Boolean,
    val enableTailCalls: Boolean,
    val enableStackSwitching: Boolean,
    val enableSimd: Boolean,
    val enableAdvancedOptimizations: Boolean,
    val stripPreconditionMessages: Boolean,
    val stripAssertions: Boolean,
    val stripCustomSections: Boolean,
    val preserveCustomSections: Set<String> = emptySet(),
    val dropComponentModelExports: Boolean,
    val dropExports: Set<String> = emptySet(),
    val convertStartToInitialize: Boolean = false,
    val closedWorld: Boolean,
    val converge: Boolean,
    /**
     * Enables Binaryen's `--fast-math` (allows ignoring `NaN`/`Infinity`/`-0.0` sign and
     * reordering floating-point operations). Defaults to `false` across all profiles to preserve
     * strict IEEE-754 Kotlin semantics and deterministic physics/math; enable explicitly only when
     * non-IEEE-754 floating-point relaxation is acceptable.
     */
    val fastMath: Boolean = false,
    /**
     * Allows Binaryen to drop dead expressions that could only trap implicitly while preserving
     * explicit `unreachable` instructions. Defaults to `false` for WasmGC soundness.
     */
    val ignoreImplicitTraps: Boolean = false,
    /**
     * Requested Binaryen `--traps-never-happen` flag. Read [effectiveTrapsNeverHappen] when
     * emitting flags: unless [explicitTrapsNeverHappen] is `true`, `--traps-never-happen` is
     * suppressed whenever [useTrapsInsteadOfExceptions] is `true`.
     */
    val trapsNeverHappen: Boolean,
    val extraBinaryenArgs: List<String> = emptyList(),
    val profileSpec: OptimizationProfileSpec,
    val targetSpec: WasmTargetSpec,
    val ensureReactorInitialize: Boolean = false,
    val enableMemory64: Boolean = false,
    val enableThreads: Boolean = false,
    /** Optional complete replacement for the `wasm-opt` argument list (bypasses [BinaryenPassRecipe]). */
    val customBinaryenArgs: List<String>? = null,
    /** Tracks whether [trapsNeverHappen] was explicitly forced to `true` via [OptimizationOverrides]. */
    val explicitTrapsNeverHappen: Boolean = false,
) : Serializable {
    /** Matching built-in [OptimizationProfile] preset for [profileSpec], or `null` for custom specs. */
    val profile: OptimizationProfile?
        get() = OptimizationProfile.entries.firstOrNull { it.cliName == profileSpec.cliName && it.toSpec() == profileSpec }

    /** Matching built-in [WasmRuntimeTarget] preset for [targetSpec], or `null` for custom specs. */
    val runtimeTarget: WasmRuntimeTarget?
        get() = WasmRuntimeTarget.entries.firstOrNull { it.cliName == targetSpec.cliName && it.toSpec() == targetSpec }
    /**
     * Effective `--traps-never-happen` state: automatically `false` when
     * [useTrapsInsteadOfExceptions] is `true` unless [explicitTrapsNeverHappen] was explicitly
     * requested.
     */
    val effectiveTrapsNeverHappen: Boolean
        get() = trapsNeverHappen && (!useTrapsInsteadOfExceptions || explicitTrapsNeverHappen)

    val isDebug: Boolean
        get() = profileSpec.isDebug

    public fun effectiveDropExports(): Set<String> = if (dropComponentModelExports) {
        dropExports + "cabi_realloc"
    } else {
        dropExports
    }

    /** Effective forbidden feature names reflecting both [targetSpec] and explicit per-proposal overrides. */
    public fun forbiddenFeatureNames(): Set<String> = buildSet {
        addAll(targetSpec.forbiddenFeatureNames())
        if (enableStackSwitching) remove("stack-switching") else add("stack-switching")
        if (enableSimd) {
            remove("simd")
            remove("relaxed-simd")
        } else {
            add("simd")
            add("relaxed-simd")
        }
        if (enableTailCalls) remove("tail-call") else add("tail-call")
        if (enableMemory64) remove("memory64")
        if (enableThreads) remove("threads")
    }

    public companion object {
        /** Canonical single-source-of-truth resolver for enum presets plus [OptimizationOverrides]. */
        public fun resolve(
            profile: OptimizationProfile,
            runtimeTarget: WasmRuntimeTarget,
            overrides: OptimizationOverrides = OptimizationOverrides(),
        ): ResolvedOptimizationSettings = resolve(
            profileSpec = profile.toSpec(),
            targetSpec = runtimeTarget.toSpec(),
            overrides = overrides,
        )

        /** Canonical single-source-of-truth resolver for custom [OptimizationProfileSpec] / [WasmTargetSpec]. */
        public fun resolve(
            profileSpec: OptimizationProfileSpec,
            targetSpec: WasmTargetSpec,
            overrides: OptimizationOverrides = OptimizationOverrides(),
        ): ResolvedOptimizationSettings {
            val trapsInsteadOfExceptions = overrides.useTrapsInsteadOfExceptions ?: profileSpec.useTrapsInsteadOfExceptions
            val explicitTrapsNeverHappen = overrides.trapsNeverHappen == true
            val trapsNeverHappen = overrides.trapsNeverHappen ?: (!profileSpec.isDebug && !trapsInsteadOfExceptions)
            val preservedCustom = overrides.preserveCustomSections +
                if (overrides.componentEnabled && overrides.preserveComponentTypeSections) {
                    setOf("component-type:*")
                } else {
                    emptySet()
                }
            return ResolvedOptimizationSettings(
                useTrapsInsteadOfExceptions = trapsInsteadOfExceptions,
                disableArrayRangeChecks = overrides.disableArrayRangeChecks ?: profileSpec.disableArrayRangeChecks,
                disableDebugInfo = overrides.disableDebugInfo ?: profileSpec.disableDebugInfo,
                disableKClassFqn = overrides.disableKClassFqn ?: profileSpec.disableKClassFqn,
                enableTailCalls = overrides.enableTailCalls ?: (profileSpec.enableTailCalls && targetSpec.supportsTailCall),
                enableStackSwitching = overrides.enableStackSwitching ?: targetSpec.supportsStackSwitching,
                enableSimd = overrides.enableSimd ?: targetSpec.supportsSimd,
                enableAdvancedOptimizations = overrides.enableAdvancedOptimizations ?: profileSpec.enableAdvancedOptimizations,
                stripPreconditionMessages = overrides.stripPreconditionMessages ?: profileSpec.stripPreconditionMessages,
                stripAssertions = overrides.stripAssertions ?: profileSpec.stripAssertions,
                stripCustomSections = overrides.stripCustomSections ?: profileSpec.stripCustomSections,
                preserveCustomSections = preservedCustom,
                dropComponentModelExports = overrides.dropComponentModelExports ?: (!overrides.componentEnabled && !profileSpec.isDebug),
                dropExports = overrides.dropExports,
                convertStartToInitialize = overrides.convertStartToInitialize,
                closedWorld = overrides.closedWorld ?: profileSpec.closedWorld,
                converge = overrides.converge ?: profileSpec.converge,
                fastMath = overrides.fastMath ?: false,
                ignoreImplicitTraps = overrides.ignoreImplicitTraps ?: false,
                trapsNeverHappen = trapsNeverHappen,
                extraBinaryenArgs = overrides.extraBinaryenArgs,
                profileSpec = profileSpec,
                targetSpec = targetSpec,
                ensureReactorInitialize = overrides.ensureReactorInitialize,
                enableMemory64 = overrides.enableMemory64 ?: false,
                enableThreads = overrides.enableThreads ?: false,
                customBinaryenArgs = overrides.customBinaryenArgs,
                explicitTrapsNeverHappen = explicitTrapsNeverHappen,
            )
        }
    }
}

/**
 * Builds the exact `kotlinc` link flags and Binaryen (`wasm-opt`) argument lists for a
 * [ResolvedOptimizationSettings] instance.
 */
public object BinaryenPipeline {
    private val KOTLIN_NO_INLINE_FUNCTIONS: List<String> = listOf(
        "kotlin.wasm.internal.throwValue",
        "kotlin.wasm.internal.getKotlinException",
        "kotlin.wasm.internal.jsToKotlinStringAdapter",
    )

    /** Compiler flags appended to Kotlin/Wasm compile and link tasks in production/optimized mode. */
    public fun kotlinLinkCompilerArgs(
        settings: ResolvedOptimizationSettings,
        reachabilityDumpPath: String? = null,
        declarationSizesDumpPath: String? = null,
        keepDebugNamesForSymbolMap: Boolean = false,
    ): List<String> = buildList {
        if (settings.disableDebugInfo) {
            if (!keepDebugNamesForSymbolMap) {
                add("-Xwasm-debug-info=false")
            }
            add("-Xwasm-generate-dwarf=false")
        }
        if (settings.disableKClassFqn) {
            add("-Xwasm-kclass-fqn=false")
        }
        if (settings.useTrapsInsteadOfExceptions) {
            add("-Xwasm-use-traps-instead-of-exceptions")
        } else {
            add("-Xwasm-use-new-exception-proposal=true")
        }
        if (settings.disableArrayRangeChecks) {
            add("-Xwasm-enable-array-range-checks=false")
        }
        if (settings.enableTailCalls) {
            add("-Xwasm-enable-tail-calls=true")
        }
        if (!settings.enableStackSwitching) {
            add("-Xwasm-use-stack-switching-proposal=false")
        }
        if (settings.enableAdvancedOptimizations) {
            add("-Xenable-advanced-optimizations=true")
        }
        if (reachabilityDumpPath != null) {
            add("-Xir-dce-dump-reachability-info-to-file=$reachabilityDumpPath")
        }
        if (declarationSizesDumpPath != null) {
            add("-Xir-dump-declaration-ir-sizes-to-file=$declarationSizesDumpPath")
        }
    }

    /** Feature flags aligned strictly with [ResolvedOptimizationSettings.targetSpec] and overrides. */
    public fun targetFeatureArgs(settings: ResolvedOptimizationSettings): List<String> = buildList {
        val spec = settings.targetSpec
        if (spec.supportsGc) add("--enable-gc")
        if (spec.supportsReferenceTypes) add("--enable-reference-types")
        if (spec.supportsBulkMemory) {
            add("--enable-bulk-memory")
            add("--enable-bulk-memory-opt")
        }
        if (spec.supportsNontrappingFloatToInt) add("--enable-nontrapping-float-to-int")
        if (spec.supportsSignExt) add("--enable-sign-ext")
        if (spec.supportsMutableGlobals) add("--enable-mutable-globals")
        if (spec.supportsExceptionHandling) add("--enable-exception-handling")
        if (spec.supportsMultiValue) add("--enable-multivalue")
        if (spec.supportsMultiMemory) add("--enable-multimemory")
        if (spec.supportsExtendedConst) add("--enable-extended-const")
        if (settings.enableTailCalls) add("--enable-tail-call")
        if (settings.enableStackSwitching) add("--enable-stack-switching")
        if (settings.enableSimd) add("--enable-simd")
        if (settings.enableMemory64) add("--enable-memory64")
        if (settings.enableThreads) add("--enable-threads")
    }

    /**
     * Minimal Binaryen cleanup arguments run *only* when [WasmStripper.pruneDeadInitStringTable]
     * removed a leftover dead `start` loader, eliminating the now-unreachable empty stub function
     * and unused WasmGC `rec` type (allowing string-free modules to become pure WebAssembly MVP).
     */
    public fun postPruneCleanupArgs(settings: ResolvedOptimizationSettings): List<String> = buildList {
        addAll(targetFeatureArgs(settings))
        add("--remove-unused-module-elements")
        add("--remove-unused-types")
        add("-Oz")
        appendStripFlags(settings)
    }

    /** Arguments passed to Binaryen's `wasm-opt` binary. */
    public fun wasmOptArgs(settings: ResolvedOptimizationSettings): List<String> {
        settings.customBinaryenArgs?.let { return it }
        val recipe = settings.profileSpec.binaryenRecipe
        val exportsToDrop = settings.effectiveDropExports().sorted()
        return buildList {
            addAll(targetFeatureArgs(settings))

            if (recipe.debugMode) {
                if (exportsToDrop.isNotEmpty()) {
                    add("--remove-exports")
                    add("--pass-arg=remove-exports@${exportsToDrop.joinToString(",")}")
                }
                addAll(recipe.epilogueArgs)
                addAll(settings.extraBinaryenArgs)
                return@buildList
            }

            for (fnName in KOTLIN_NO_INLINE_FUNCTIONS) {
                if (settings.useTrapsInsteadOfExceptions && fnName == "kotlin.wasm.internal.throwValue") continue
                add("--no-inline=$fnName")
            }
            if (exportsToDrop.isNotEmpty()) {
                add("--remove-exports")
                add("--pass-arg=remove-exports@${exportsToDrop.joinToString(",")}")
            }
            if (settings.ignoreImplicitTraps) add("--ignore-implicit-traps")
            if (settings.effectiveTrapsNeverHappen) add("--traps-never-happen")
            if (settings.fastMath) add("--fast-math")
            if (settings.closedWorld) add("--closed-world")

            addAll(recipe.preludeArgs)
            if (settings.closedWorld) {
                addAll(recipe.closedWorldArgs)
            }
            addAll(recipe.mainArgs)
            if (settings.closedWorld) {
                addAll(recipe.closedWorldPostArgs)
            }
            addAll(recipe.postGlobalEffectsArgs)
            if (settings.converge) {
                add("--converge")
            }
            addAll(recipe.epilogueArgs)
            appendStripFlags(settings)
            addAll(settings.extraBinaryenArgs)
        }
    }

    private fun MutableList<String>.appendStripFlags(settings: ResolvedOptimizationSettings) {
        if (!settings.stripCustomSections) return
        if (!WasmStripper.matchesCustomSectionPattern("name", settings.preserveCustomSections)) add("--strip-debug")
        if (!WasmStripper.matchesCustomSectionPattern("producers", settings.preserveCustomSections)) add("--strip-producers")
        if (!WasmStripper.matchesCustomSectionPattern("target_features", settings.preserveCustomSections)) add("--strip-target-features")
    }
}
