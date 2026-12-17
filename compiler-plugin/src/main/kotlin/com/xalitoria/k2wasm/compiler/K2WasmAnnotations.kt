package com.xalitoria.k2wasm.compiler

import org.jetbrains.kotlin.name.FqName

/** Canonical annotation FQNs shared across compiler-plugin passes (verified against `:k2wasm-runtime` in tests). */
internal object K2WasmAnnotations {
    val KOTLIN_PACKAGE: FqName = FqName("kotlin")
    val WASM_NO_ALLOC: FqName = FqName("com.xalitoria.k2wasm.runtime.WasmNoAlloc")
    val WASM_ALLOCATES: FqName = FqName("com.xalitoria.k2wasm.runtime.WasmAllocates")
    val WASM_CAPABILITY: FqName = FqName("com.xalitoria.k2wasm.runtime.WasmCapability")
    val WASM_FUEL_BUDGET: FqName = FqName("com.xalitoria.k2wasm.runtime.WasmFuelBudget")
    val WASM_EXPORT: FqName = FqName("kotlin.wasm.WasmExport")
    val WASM_IMPORT: FqName = FqName("kotlin.wasm.WasmImport")
}
