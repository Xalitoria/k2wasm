@file:OptIn(UnsafeDuringIrConstructionAPI::class)

package com.xalitoria.k2wasm.compiler

import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithName
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.isString
import org.jetbrains.kotlin.ir.util.hasAnnotation

/** Classifies calls and declarations that allocate on the heap or linear memory inside `@WasmNoAlloc`. */
internal class NoAllocChecker(rawAllocatingPrefixes: List<String>) {
    private val customPrefixes: List<String> = rawAllocatingPrefixes
        .map(K2WasmConfigurationKeys::normalizePrefix)
        .filter { it.isNotEmpty() }
        .distinct()

    fun isAllocatingCall(fqName: String?, callee: IrFunction): Boolean {
        if (callee.hasAnnotation(K2WasmAnnotations.WASM_ALLOCATES)) return true
        if (fqName == null) return false
        if (fqName in ALLOCATING_STDLIB_CALLS) return true
        if (fqName == "kotlin.String.plus" && callee.returnType.isString()) return true
        return matchesCustomPrefix(fqName)
    }

    fun isMarkedAllocating(declaration: IrDeclarationWithName, fqName: String?): Boolean {
        if (declaration.hasAnnotation(K2WasmAnnotations.WASM_ALLOCATES)) return true
        return fqName != null && matchesCustomPrefix(fqName)
    }

    private fun matchesCustomPrefix(fqName: String): Boolean =
        customPrefixes.any { prefix -> fqName == prefix || fqName.startsWith("$prefix.") }

    companion object {
        internal val ALLOCATING_STDLIB_CALLS: Set<String> = setOf(
            "kotlin.arrayOf",
            "kotlin.booleanArrayOf",
            "kotlin.byteArrayOf",
            "kotlin.shortArrayOf",
            "kotlin.intArrayOf",
            "kotlin.longArrayOf",
            "kotlin.floatArrayOf",
            "kotlin.doubleArrayOf",
            "kotlin.charArrayOf",
            "kotlin.collections.listOf",
            "kotlin.collections.mutableListOf",
            "kotlin.collections.setOf",
            "kotlin.collections.mutableSetOf",
            "kotlin.collections.mapOf",
            "kotlin.collections.mutableMapOf",
            "kotlin.collections.arrayListOf",
            "kotlin.collections.hashMapOf",
            "kotlin.collections.linkedMapOf",
            "kotlin.text.buildString",
            "kotlin.text.encodeToByteArray",
            "kotlin.text.decodeToString",
            "kotlin.io.println",
            "kotlin.io.print",
            "com.xalitoria.k2wasm.runtime.withScratchBuffer",
            "com.xalitoria.k2wasm.runtime.allocateScratchBuffer",
            "com.xalitoria.k2wasm.runtime.withCursor",
            "com.xalitoria.k2wasm.runtime.ScratchBuffer.readUtf8",
            "com.xalitoria.k2wasm.runtime.ScratchCursor.readUtf8",
        )
    }
}
