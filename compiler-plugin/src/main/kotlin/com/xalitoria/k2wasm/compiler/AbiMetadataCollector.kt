package com.xalitoria.k2wasm.compiler

import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.symbols.IrFunctionSymbol
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation

/**
 * Collects `@WasmExport`, `@WasmImport`, `@WasmCapability`, `@WasmFuelBudget`, and enclosing
 * `@WasmNoAlloc` metadata while validating duplicate exports (including overloaded functions) and
 * warning on misplaced annotations.
 */
internal class AbiMetadataCollector(
    private val report: (mode: DiagnosticMode, startOffset: Int, message: String) -> Unit,
) {
    private val seenExportNames: MutableMap<String, Pair<IrFunctionSymbol, String>> = mutableMapOf()
    val exports: MutableList<ExportMetadataRecord> = mutableListOf()
    val imports: MutableList<ImportMetadataRecord> = mutableListOf()

    fun collectAndValidate(declaration: IrFunction, sourceFile: String, insideNoAllocScope: Boolean) {
        val fqName = declaration.fqNameWhenAvailable?.asString() ?: declaration.name.asString()
        val exportAnn = declaration.annotations.firstOrNull { it.type.classFqName == K2WasmAnnotations.WASM_EXPORT }
        val importAnn = declaration.annotations.firstOrNull { it.type.classFqName == K2WasmAnnotations.WASM_IMPORT }
        val fuelAnn = declaration.annotations.firstOrNull { it.type.classFqName == K2WasmAnnotations.WASM_FUEL_BUDGET }
        val capabilityAnns = declaration.annotations.filter { it.type.classFqName == K2WasmAnnotations.WASM_CAPABILITY }

        val fuelBudget = fuelAnn?.let { ann ->
            val raw = (ann.arguments.firstOrNull() as? IrConst)?.value as? Number
            val budget = raw?.toLong()
            val offset = ann.startOffset.takeIf { it >= 0 } ?: declaration.startOffset
            if (budget != null && budget <= 0L) {
                report(DiagnosticMode.ERROR, offset, "[k2wasm] @WasmFuelBudget on '$fqName' must be > 0 (got $budget).")
            }
            if (exportAnn == null) {
                report(
                    DiagnosticMode.WARN,
                    offset,
                    "[k2wasm] @WasmFuelBudget on '$fqName' has no effect because the function is not annotated with @WasmExport.",
                )
            }
            budget
        }

        val capabilities = mutableListOf<String>()
        for (ann in capabilityAnns) {
            val rawName = ((ann.arguments.firstOrNull() as? IrConst)?.value as? String)?.trim().orEmpty()
            val offset = ann.startOffset.takeIf { it >= 0 } ?: declaration.startOffset
            if (rawName.isEmpty()) {
                report(DiagnosticMode.ERROR, offset, "[k2wasm] @WasmCapability on '$fqName' must not be blank.")
            } else {
                capabilities.add(rawName)
            }
            if (importAnn == null) {
                report(
                    DiagnosticMode.WARN,
                    offset,
                    "[k2wasm] @WasmCapability on '$fqName' has no effect because the function is not annotated with @WasmImport.",
                )
            }
        }

        val signature = formatWasmSignature(declaration)
        if (exportAnn != null) {
            val explicitName = ((exportAnn.arguments.firstOrNull() as? IrConst)?.value as? String)?.takeIf { it.isNotEmpty() }
            val exportName = explicitName ?: declaration.name.asString()
            val ownerLabel = "$fqName$signature"
            val previous = seenExportNames.putIfAbsent(exportName, declaration.symbol to ownerLabel)
            if (previous != null && previous.first !== declaration.symbol) {
                report(
                    DiagnosticMode.ERROR,
                    declaration.startOffset,
                    "[k2wasm] Duplicate @WasmExport('$exportName') on '$ownerLabel' (already declared on '${previous.second}').",
                )
            }
            exports.add(
                ExportMetadataRecord(
                    exportName = exportName,
                    kotlinFqName = fqName,
                    signature = signature,
                    noAlloc = insideNoAllocScope || declaration.hasAnnotation(K2WasmAnnotations.WASM_NO_ALLOC),
                    fuelBudget = fuelBudget?.takeIf { it > 0L },
                    sourceFile = sourceFile,
                ),
            )
        }

        if (importAnn != null) {
            val moduleName = ((importAnn.arguments.getOrNull(0) as? IrConst)?.value as? String).orEmpty()
            val explicitImport = ((importAnn.arguments.getOrNull(1) as? IrConst)?.value as? String)?.takeIf { it.isNotEmpty() }
            val importName = explicitImport ?: declaration.name.asString()
            imports.add(
                ImportMetadataRecord(
                    moduleName = moduleName,
                    importName = importName,
                    kotlinFqName = fqName,
                    signature = signature,
                    capabilities = capabilities.distinct().sorted(),
                    sourceFile = sourceFile,
                ),
            )
        }
    }

    private fun formatWasmSignature(declaration: IrFunction): String {
        val params = declaration.parameters
            .filter { it.kind == IrParameterKind.Regular }
            .joinToString(", ") { formatWasmType(it.type) }
        val ret = formatWasmType(declaration.returnType)
        val retFormatted = if (ret == "unit") "()" else ret
        return "($params) -> $retFormatted"
    }

    private fun formatWasmType(type: IrType): String = when (type.classFqName?.asString()) {
        "kotlin.Unit", "kotlin.Nothing" -> "unit"
        "kotlin.Boolean", "kotlin.Byte", "kotlin.Short", "kotlin.Char", "kotlin.Int",
        "kotlin.UByte", "kotlin.UShort", "kotlin.UInt",
        -> "i32"
        "kotlin.Long", "kotlin.ULong" -> "i64"
        "kotlin.Float" -> "f32"
        "kotlin.Double" -> "f64"
        else -> "ref"
    }
}
