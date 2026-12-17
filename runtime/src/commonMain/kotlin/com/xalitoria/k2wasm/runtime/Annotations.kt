package com.xalitoria.k2wasm.runtime

/**
 * Marks a function, property accessor, or class as allocation-free on hot WebAssembly execution
 * paths.
 *
 * When the `k2wasm` Kotlin compiler plugin is enabled with allocation checking active
 * (`ir.noAllocMode`, which defaults to `"warn"` and can be set to `"error"` or `"off"`),
 * intra-procedural heap allocations inside the annotated scope (non-value-class constructor calls,
 * string concatenation, array constructors, non-inlined lambdas/callable references, calls
 * annotated with [WasmAllocates], configured `ir.noAllocForbidApi(...)` prefixes, and known
 * allocating helpers such as [withScratchBuffer], [allocateScratchBuffer], [withCursor], and
 * `readUtf8`) are reported at the configured severity.
 *
 * Note: This check is intra-procedural (it does not walk arbitrary transitive callees unless marked
 * with [WasmAllocates] or `ir.noAllocForbidApi`). Lazy message lambdas passed to `require`,
 * `check`, `requireNotNull`, and `checkNotNull` are exempt so cold failure paths behave
 * consistently across `debug`, `balanced`, `fast`, `tiny`, and `ultra-tiny` profiles.
 */
@Target(
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY_GETTER,
    AnnotationTarget.PROPERTY_SETTER,
    AnnotationTarget.CLASS,
)
@Retention(AnnotationRetention.BINARY)
public annotation class WasmNoAlloc(
    val reason: String = "",
)

/**
 * Marks a helper function, accessor, or constructor as performing heap or linear-memory allocation
 * so calls to it inside a [WasmNoAlloc] scope are flagged by the `k2wasm` compiler plugin.
 */
@Target(
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY_GETTER,
    AnnotationTarget.PROPERTY_SETTER,
    AnnotationTarget.CONSTRUCTOR,
)
@Retention(AnnotationRetention.BINARY)
public annotation class WasmAllocates(
    val reason: String = "",
)

/**
 * Documents a WebAssembly host-imported function boundary with a logical capability name consumed
 * by downstream tooling (such as ABI descriptors, `k2wasmReport`, and
 * `contract.requireDocumentedCapabilities`).
 *
 * Must be placed on a `@WasmImport`-annotated function (placing it elsewhere triggers a compiler
 * warning and is ignored during capability auditing).
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
@Repeatable
public annotation class WasmCapability(
    val name: String,
)

/**
 * Declares a maximum Chasm instruction fuel budget for a single exported WebAssembly entry point.
 *
 * Must be placed on a `@WasmExport`-annotated function with [maxInstructions] `> 0`. When
 * `verify.enforceFuelBudgets` is `true` (default), `k2wasmVerify` enforces this limit during
 * matching `smokeCall` / `smokeCallTyped` invocations (and during startup for `_initialize`),
 * relaxed automatically in `debug` unless `contract.strictInDebug = true`. Exports without a
 * matching smoke call are recorded in the ABI descriptor (`fuelBudget`) but not dynamically executed.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class WasmFuelBudget(
    val maxInstructions: Long,
)
