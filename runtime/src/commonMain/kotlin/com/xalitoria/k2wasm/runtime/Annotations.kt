package com.xalitoria.k2wasm.runtime

/**
 * Marks a function, property accessor, or class as allocation-free on hot WebAssembly execution
 * paths.
 *
 * When the `k2wasm` Kotlin compiler plugin is enabled with allocation checking active, heap
 * allocations inside the annotated scope (non-value-class constructor calls, string concatenation,
 * array constructors, and capturing lambdas) are reported as compiler errors (or warnings when
 * configured in warn mode).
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
 * Documents a WebAssembly host-imported function boundary and optionally declares a logical
 * capability name consumed by downstream tooling (for example, manifest generators or ABI
 * verifiers).
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
@Repeatable
public annotation class WasmCapability(
    val name: String,
)

/**
 * Declares an optional static fuel hint for a single exported WebAssembly entry point.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class WasmFuelBudget(
    val maxInstructions: Long,
)
