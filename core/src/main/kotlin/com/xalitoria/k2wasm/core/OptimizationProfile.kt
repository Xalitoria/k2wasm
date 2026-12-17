package com.xalitoria.k2wasm.core

/**
 * Rust-inspired build profiles controlling Kotlin/Wasm compiler flags, IR trimming, Binaryen
 * (`wasm-opt`) optimization pipelines, and deterministic custom-section stripping.
 */
enum class OptimizationProfile(
    val cliName: String,
    val description: String,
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
    ),
    ;

    companion object {
        fun parse(raw: String): OptimizationProfile = when (raw.trim().lowercase().replace('_', '-')) {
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
 * Target WebAssembly execution engine capability profile.
 *
 * Prevents `wasm-opt` from enabling or emitting proposals unsupported by the host runtime (for
 * example, Kotlin 2.5.0's default Binaryen config passes `--enable-stack-switching`, which pure
 * interpreters like Chasm 2.5.0 do not support).
 */
enum class WasmRuntimeTarget(
    val cliName: String,
    val supportsTailCall: Boolean,
    val supportsExceptionHandling: Boolean,
    val supportsStackSwitching: Boolean,
    val supportsSimd: Boolean,
    val supportsMemory64: Boolean,
    val supportsThreads: Boolean,
    val supportsMultiValue: Boolean,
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

    /** Conservative WasmGC runtime without tail calls (older engines or strict embedded hosts). */
    CONSERVATIVE_GC(
        cliName = "conservative-gc",
        supportsTailCall = false,
        supportsExceptionHandling = true,
        supportsStackSwitching = false,
        supportsSimd = false,
        supportsMemory64 = false,
        supportsThreads = false,
        supportsMultiValue = true,
    ),
    ;

    fun forbiddenFeatureNames(): Set<String> = buildSet {
        if (!supportsStackSwitching) add("stack-switching")
        if (!supportsSimd) {
            add("simd")
            add("relaxed-simd")
        }
        if (!supportsMemory64) add("memory64")
        if (!supportsThreads) add("threads")
        if (!supportsTailCall) add("tail-call")
    }

    companion object {
        fun parse(raw: String): WasmRuntimeTarget = when (raw.trim().lowercase().replace('_', '-')) {
            "chasm", "chasm-2.5", "chasm-3.0" -> CHASM
            "wasmtime", "wasmtime-47", "wasmtime-50" -> WASMTIME
            "wasm3", "portable", "portable-wasm-3", "wasm-3.0" -> PORTABLE_WASM_3
            "conservative", "conservative-gc", "gc" -> CONSERVATIVE_GC
            else -> throw IllegalArgumentException(
                "Unknown runtime target '$raw' (expected: ${entries.joinToString(" | ") { it.cliName }})",
            )
        }
    }
}

/**
 * Resolved compilation and Binaryen settings computed from an [OptimizationProfile], a
 * [WasmRuntimeTarget], and optional per-project overrides.
 */
data class ResolvedOptimizationSettings(
    val profile: OptimizationProfile,
    val runtimeTarget: WasmRuntimeTarget,
    val useTrapsInsteadOfExceptions: Boolean = profile.useTrapsInsteadOfExceptions,
    val disableArrayRangeChecks: Boolean = profile.disableArrayRangeChecks,
    val disableDebugInfo: Boolean = profile.disableDebugInfo,
    val disableKClassFqn: Boolean = profile.disableKClassFqn,
    val enableTailCalls: Boolean = profile.enableTailCalls && runtimeTarget.supportsTailCall,
    val enableStackSwitching: Boolean = runtimeTarget.supportsStackSwitching,
    val enableSimd: Boolean = runtimeTarget.supportsSimd,
    val enableAdvancedOptimizations: Boolean = profile.enableAdvancedOptimizations,
    val stripPreconditionMessages: Boolean = profile.stripPreconditionMessages,
    val stripAssertions: Boolean = profile.stripAssertions,
    val stripCustomSections: Boolean = profile.stripCustomSections,
    val preserveCustomSections: Set<String> = emptySet(),
    val dropComponentModelExports: Boolean = profile != OptimizationProfile.DEBUG,
    val dropExports: Set<String> = emptySet(),
    val convertStartToInitialize: Boolean = false,
    val closedWorld: Boolean = profile.closedWorld,
    val converge: Boolean = profile.converge,
    /**
     * Enables Binaryen's `--fast-math` (allows ignoring `NaN`/`Infinity`/`-0.0` sign and
     * reordering floating-point operations). Defaults to `false` across all profiles to preserve
     * strict IEEE-754 Kotlin semantics and deterministic physics/math; enable explicitly only when
     * non-IEEE-754 floating-point relaxation is acceptable.
     */
    val fastMath: Boolean = false,
    /**
     * Allows Binaryen to drop dead expressions that could only trap implicitly (such as unused
     * `array.new_data` allocations) while **preserving** every explicit `unreachable` instruction
     * emitted by `require`/`check`/`error` or `-Xwasm-use-traps-instead-of-exceptions`.
     */
    val ignoreImplicitTraps: Boolean = false,
    /**
     * Enables Binaryen's `--traps-never-happen`. **Disabled automatically** when
     * [useTrapsInsteadOfExceptions] is `true`, because under traps-instead-of-exceptions Binaryen
     * would otherwise treat explicit `unreachable` branches (`require`/`check`) as dead code.
     */
    val trapsNeverHappen: Boolean = profile != OptimizationProfile.DEBUG && !useTrapsInsteadOfExceptions,
    val extraBinaryenArgs: List<String> = emptyList(),
) {
    fun effectiveDropExports(): Set<String> = if (dropComponentModelExports) {
        dropExports + "cabi_realloc"
    } else {
        dropExports
    }

    /** Effective forbidden feature names reflecting both [runtimeTarget] and explicit per-proposal overrides. */
    fun forbiddenFeatureNames(): Set<String> = buildSet {
        addAll(runtimeTarget.forbiddenFeatureNames())
        if (enableStackSwitching) remove("stack-switching") else add("stack-switching")
        if (enableSimd) {
            remove("simd")
            remove("relaxed-simd")
        } else {
            add("simd")
            add("relaxed-simd")
        }
        if (enableTailCalls) remove("tail-call") else if (!runtimeTarget.supportsTailCall) add("tail-call")
    }
}

/**
 * Builds the exact `kotlinc` link flags and Binaryen (`wasm-opt`) argument lists for a
 * [ResolvedOptimizationSettings] instance.
 */
object BinaryenPipeline {
    private val KOTLIN_NO_INLINE_FUNCTIONS: List<String> = listOf(
        "kotlin.wasm.internal.throwValue",
        "kotlin.wasm.internal.getKotlinException",
        "kotlin.wasm.internal.jsToKotlinStringAdapter",
    )

    /** Compiler flags appended to Kotlin/Wasm compile and link tasks in production/optimized mode. */
    fun kotlinLinkCompilerArgs(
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

    /** Feature flags aligned strictly with the selected runtime target. */
    fun targetFeatureArgs(settings: ResolvedOptimizationSettings): List<String> = buildList {
        add("--enable-gc")
        add("--enable-reference-types")
        add("--enable-bulk-memory")
        add("--enable-bulk-memory-opt")
        add("--enable-nontrapping-float-to-int")
        add("--enable-sign-ext")
        add("--enable-mutable-globals")
        if (settings.runtimeTarget.supportsExceptionHandling) {
            add("--enable-exception-handling")
        }
        if (settings.runtimeTarget.supportsMultiValue) {
            add("--enable-multivalue")
        }
        if (settings.enableTailCalls) {
            add("--enable-tail-call")
        }
        if (settings.enableStackSwitching) {
            add("--enable-stack-switching")
        }
        if (settings.enableSimd) {
            add("--enable-simd")
        }
    }

    /**
     * Minimal Binaryen cleanup arguments run *only* when [WasmStripper.pruneDeadInitStringTable]
     * removed a leftover dead `start` loader, eliminating the now-unreachable empty stub function
     * and unused WasmGC `rec` type (allowing string-free modules to become pure WebAssembly MVP).
     */
    fun postPruneCleanupArgs(settings: ResolvedOptimizationSettings): List<String> = buildList {
        addAll(targetFeatureArgs(settings))
        add("--remove-unused-module-elements")
        add("--remove-unused-types")
        add("-Oz")
        if (settings.stripCustomSections) {
            if (!WasmStripper.matchesCustomSectionPattern("name", settings.preserveCustomSections)) add("--strip-debug")
            if (!WasmStripper.matchesCustomSectionPattern("producers", settings.preserveCustomSections)) add("--strip-producers")
            if (!WasmStripper.matchesCustomSectionPattern("target_features", settings.preserveCustomSections)) add("--strip-target-features")
        }
    }

    /** Arguments passed to Binaryen's `wasm-opt` binary. */
    fun wasmOptArgs(settings: ResolvedOptimizationSettings): List<String> = buildList {
        addAll(targetFeatureArgs(settings))

        if (settings.profile == OptimizationProfile.DEBUG) {
            add("-O1")
            addAll(settings.extraBinaryenArgs)
            return@buildList
        }

        for (fnName in KOTLIN_NO_INLINE_FUNCTIONS) {
            if (settings.useTrapsInsteadOfExceptions && fnName == "kotlin.wasm.internal.throwValue") continue
            add("--no-inline=$fnName")
        }
        val exportsToDrop = settings.effectiveDropExports().sorted()
        if (exportsToDrop.isNotEmpty()) {
            add("--remove-exports")
            add("--pass-arg=remove-exports@${exportsToDrop.joinToString(",")}")
        }
        if (settings.ignoreImplicitTraps) add("--ignore-implicit-traps")
        if (settings.trapsNeverHappen) add("--traps-never-happen")
        if (settings.fastMath) add("--fast-math")
        if (settings.closedWorld) add("--closed-world")

        when (settings.profile) {
            OptimizationProfile.DEBUG -> Unit
            OptimizationProfile.BALANCED -> {
                add("--generate-global-effects")
                if (settings.closedWorld) {
                    add("--type-ssa")
                    add("-Os")
                    add("--gufa")
                    add("--type-merging")
                }
                add("--remove-unused-module-elements")
                add("--discard-global-effects")
                add("-Os")
                add("-Oz")
            }
            OptimizationProfile.FAST -> {
                add("--inline-functions-with-loops")
                add("--generate-global-effects")
                if (settings.closedWorld) {
                    add("--type-ssa")
                    add("-O3")
                    add("-O3")
                    add("--gufa")
                    add("-O3")
                    add("--type-merging")
                }
                add("--remove-unused-module-elements")
                add("--discard-global-effects")
                add("-O3")
                add("-Oz")
            }
            OptimizationProfile.TINY -> {
                add("--generate-global-effects")
                if (settings.closedWorld) {
                    add("--type-ssa")
                    add("-Oz")
                    add("--gufa-optimizing")
                    add("-Oz")
                    add("--type-merging")
                    add("--type-finalizing")
                    add("--unsubtyping")
                    add("--signature-pruning")
                    add("--signature-refining")
                    add("--cfp")
                }
                add("--dae-optimizing")
                add("--optimize-casts")
                add("--remove-unused-types")
                add("--dce")
                add("--vacuum")
                add("--remove-unused-module-elements")
                add("--remove-unused-names")
                add("--merge-blocks")
                add("--merge-locals")
                add("--duplicate-function-elimination")
                add("--duplicate-import-elimination")
                if (settings.closedWorld) {
                    add("--gufa-optimizing")
                    add("-Oz")
                    add("--remove-unused-module-elements")
                    add("--remove-unused-types")
                }
                add("--discard-global-effects")
                add("-Oz")
            }
            OptimizationProfile.ULTRA_TINY -> {
                add("--low-memory-unused")
                add("--generate-global-effects")
                if (settings.closedWorld) {
                    add("--type-ssa")
                    add("-Oz")
                    add("--gufa-optimizing")
                    add("-Oz")
                    add("--type-merging")
                    add("--type-finalizing")
                    add("--unsubtyping")
                    add("--signature-pruning")
                    add("--signature-refining")
                    add("--cfp")
                }
                add("--dae-optimizing")
                add("--optimize-casts")
                add("--remove-unused-types")
                add("--dce")
                add("--vacuum")
                add("--remove-unused-module-elements")
                add("--remove-unused-names")
                add("--merge-blocks")
                add("--merge-locals")
                add("--duplicate-function-elimination")
                add("--duplicate-import-elimination")
                add("--discard-global-effects")
                add("--converge")
                add("-Oz")
            }
        }

        if (settings.stripCustomSections) {
            if (!WasmStripper.matchesCustomSectionPattern("name", settings.preserveCustomSections)) add("--strip-debug")
            if (!WasmStripper.matchesCustomSectionPattern("producers", settings.preserveCustomSections)) add("--strip-producers")
            if (!WasmStripper.matchesCustomSectionPattern("target_features", settings.preserveCustomSections)) add("--strip-target-features")
        }

        addAll(settings.extraBinaryenArgs)
    }
}
