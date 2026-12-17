@file:OptIn(UnsafeDuringIrConstructionAPI::class)

package com.xalitoria.k2wasm.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageLocation
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.declarations.buildVariable
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.path
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrStringConcatenation
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstructorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrThrowImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrWhenImpl
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.isString
import org.jetbrains.kotlin.ir.types.isStringClassType
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.parentAsClass
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import java.util.Collections
import java.util.IdentityHashMap

/**
 * K2-compatible IR optimization and reliability pass for Kotlin/Wasm modules.
 *
 * Responsibilities:
 * 1. **Precondition message stripping** (`stripPreconditionMessages`): rewrites
 *    `require(cond) { ... }`, `check(cond) { ... }`, `requireNotNull(v) { ... }`,
 *    `checkNotNull(v) { ... }`, `error(msg)`, and standard single-string exception constructors to
 *    no-arg throws, dropping lazy-message lambdas and string formatting (which otherwise pull in
 *    `StringBuilder`, `Int.toString`, and exception text). Message arguments are intentionally not
 *    evaluated when stripped; do not rely on side effects inside them when `stripPreconditionMessages`
 *    is enabled (`tiny` / `ultra-tiny`).
 * 2. **Assertion stripping** (`stripAssertions`): removes `kotlin.assert(...)` calls cleanly.
 * 3. **`@WasmNoAlloc` checking** (`noAllocMode`): performs intra-procedural checks for direct heap
 *    allocations (non-value class constructors, string concatenations, allocating stdlib/scratch
 *    helpers, and non-inlined function expressions) inside annotated functions/classes. It does not
 *    currently perform transitive/interprocedural call-graph analysis or implicit boxing checks.
 * 4. **Forbidden API checking** (`forbiddenApiMode` + `forbiddenApiPrefixes`): rejects calls to
 *    disallowed declarations (for example, `kotlin.text.Regex` or `kotlin.io.println`).
 */
internal class K2WasmIrTransformer(
    private val config: K2WasmCompilerConfig,
    private val pluginContext: IrPluginContext,
    private val diagnosticSink: K2WasmDiagnosticSink,
) : IrElementTransformerVoid() {

    private var currentFile: IrFile? = null
    private var currentParent: IrDeclarationParent? = null
    private var noAllocDepth: Int = 0
    private var currentScopeName: String = "<top-level>"
    private var tempCounter: Int = 0

    private val inlineLambdaExpressions: MutableSet<IrFunctionExpression> =
        Collections.newSetFromMap(IdentityHashMap())
    private val seenExportNames: MutableMap<String, String> = mutableMapOf()
    private val noArgExceptionCtors: MutableMap<String, IrConstructorSymbol?> = mutableMapOf()

    internal val collectedExports: MutableList<ExportMetadataRecord> = mutableListOf()
    internal val collectedImports: MutableList<ImportMetadataRecord> = mutableListOf()

    private fun findNoArgExceptionCtor(simpleName: String): IrConstructorSymbol? =
        noArgExceptionCtors.getOrPut(simpleName) {
            pluginContext.finderForBuiltins()
                .findConstructors(ClassId(KOTLIN_PACKAGE, Name.identifier(simpleName)))
                .firstOrNull { symbol ->
                    symbol.owner.parameters.none { it.kind == IrParameterKind.Regular }
                }
        }

    override fun visitFile(declaration: IrFile): IrFile {
        val previousFile = currentFile
        currentFile = declaration
        try {
            return super.visitFile(declaration)
        } finally {
            currentFile = previousFile
        }
    }

    override fun visitClass(declaration: IrClass): IrStatement {
        val annotated = declaration.hasAnnotation(WASM_NO_ALLOC_FQ_NAME)
        val previousScope = currentScopeName
        val previousParent = currentParent
        if (annotated) noAllocDepth++
        currentScopeName = declaration.fqNameWhenAvailable?.asString() ?: declaration.name.asString()
        currentParent = declaration
        try {
            return super.visitClass(declaration)
        } finally {
            if (annotated) noAllocDepth--
            currentScopeName = previousScope
            currentParent = previousParent
        }
    }

    override fun visitFunction(declaration: IrFunction): IrStatement {
        collectAndValidateMetadata(declaration)
        val annotated = declaration.hasAnnotation(WASM_NO_ALLOC_FQ_NAME)
        val previousScope = currentScopeName
        val previousParent = currentParent
        if (annotated) noAllocDepth++
        currentScopeName = declaration.fqNameWhenAvailable?.asString() ?: declaration.name.asString()
        currentParent = declaration
        try {
            return super.visitFunction(declaration)
        } finally {
            if (annotated) noAllocDepth--
            currentScopeName = previousScope
            currentParent = previousParent
        }
    }

    override fun visitCall(expression: IrCall): IrExpression {
        val callee = expression.symbol.owner
        val calleeFqName = callee.fqNameWhenAvailable?.asString()

        if (config.stripAssertions && calleeFqName == "kotlin.assert") {
            return IrBlockImpl(
                startOffset = expression.startOffset,
                endOffset = expression.endOffset,
                type = pluginContext.irBuiltIns.unitType,
            )
        }

        if (config.stripPreconditionMessages && calleeFqName != null) {
            rewritePreconditionCall(expression, calleeFqName)?.let { rewritten ->
                return rewritten
            }
        }

        if (config.forbiddenApiMode != DiagnosticMode.OFF && calleeFqName != null) {
            val matchedPrefix = config.forbiddenApiPrefixes.firstOrNull { prefix ->
                calleeFqName == prefix || calleeFqName.startsWith("$prefix.")
            }
            if (matchedPrefix != null) {
                report(
                    mode = config.forbiddenApiMode,
                    startOffset = expression.startOffset,
                    message = "[k2wasm] Forbidden API call '$calleeFqName' (matched rule '$matchedPrefix') inside '$currentScopeName'.",
                )
            }
        }

        if (noAllocDepth > 0 && config.noAllocMode != DiagnosticMode.OFF && calleeFqName != null) {
            if (calleeFqName in ALLOCATING_STDLIB_CALLS || isStringPlusCall(calleeFqName, callee)) {
                report(
                    mode = config.noAllocMode,
                    startOffset = expression.startOffset,
                    message = "[k2wasm] Allocation via '$calleeFqName' inside @WasmNoAlloc scope '$currentScopeName'.",
                )
            }
        }

        // Visit arguments, but skip flagging inlined lambda literals passed to inline functions.
        if (noAllocDepth > 0 && config.noAllocMode != DiagnosticMode.OFF && callee.isInline) {
            val added = mutableListOf<IrFunctionExpression>()
            for (param in callee.parameters) {
                if (!param.isNoinline) {
                    val arg = expression.arguments.getOrNull(param.indexInParameters) as? IrFunctionExpression
                    if (arg != null && inlineLambdaExpressions.add(arg)) {
                        added.add(arg)
                    }
                }
            }
            try {
                expression.transformChildren(this, null)
                return expression
            } finally {
                inlineLambdaExpressions.removeAll(added.toSet())
            }
        }
        return super.visitCall(expression)
    }

    override fun visitFunctionExpression(expression: IrFunctionExpression): IrExpression {
        if (noAllocDepth > 0 && config.noAllocMode != DiagnosticMode.OFF && expression !in inlineLambdaExpressions) {
            report(
                mode = config.noAllocMode,
                startOffset = expression.startOffset,
                message = "[k2wasm] Non-inlined lambda expression may allocate a closure inside @WasmNoAlloc scope '$currentScopeName'. " +
                    "Hint: extract a top-level function or pass the lambda to an inline helper.",
            )
        }
        return super.visitFunctionExpression(expression)
    }

    override fun visitConstructorCall(expression: IrConstructorCall): IrExpression {
        val constructedClass = expression.symbol.owner.parentAsClass
        val fqName = constructedClass.fqNameWhenAvailable?.asString()
        if (config.stripPreconditionMessages && fqName != null && fqName in STRIPPABLE_EXCEPTION_CLASSES) {
            val regularParams = expression.symbol.owner.parameters.filter { it.kind == IrParameterKind.Regular }
            if (regularParams.size == 1 && regularParams[0].type.isStringClassType()) {
                val simpleName = fqName.substringAfterLast('.')
                findNoArgExceptionCtor(simpleName)?.let { noArgCtor ->
                    return IrConstructorCallImpl(
                        startOffset = expression.startOffset,
                        endOffset = expression.endOffset,
                        type = expression.type,
                        symbol = noArgCtor,
                        typeArgumentsCount = 0,
                        constructorTypeArgumentsCount = 0,
                    )
                }
            }
        }
        if (noAllocDepth > 0 && config.noAllocMode != DiagnosticMode.OFF) {
            if (!constructedClass.isValue) {
                val className = fqName ?: constructedClass.name.asString()
                report(
                    mode = config.noAllocMode,
                    startOffset = expression.startOffset,
                    message = "[k2wasm] Heap allocation 'new $className(...)' inside @WasmNoAlloc scope '$currentScopeName'.",
                )
            }
        }
        return super.visitConstructorCall(expression)
    }

    override fun visitStringConcatenation(expression: IrStringConcatenation): IrExpression {
        if (noAllocDepth > 0 && config.noAllocMode != DiagnosticMode.OFF) {
            report(
                mode = config.noAllocMode,
                startOffset = expression.startOffset,
                message = "[k2wasm] String concatenation allocates on the WasmGC heap inside @WasmNoAlloc scope '$currentScopeName'. " +
                    "Hint: use integer/ScratchBuffer formatting, or avoid string templates in debug-visible require/check calls.",
            )
        }
        return super.visitStringConcatenation(expression)
    }

    private fun buildThrowNoArg(startOffset: Int, endOffset: Int, exceptionSimpleName: String): IrExpression? {
        val ctor = findNoArgExceptionCtor(exceptionSimpleName) ?: return null
        val ctorCall = IrConstructorCallImpl(
            startOffset = startOffset,
            endOffset = endOffset,
            type = ctor.owner.parentAsClass.defaultType,
            symbol = ctor,
            typeArgumentsCount = 0,
            constructorTypeArgumentsCount = 0,
        )
        return IrThrowImpl(
            startOffset = startOffset,
            endOffset = endOffset,
            type = pluginContext.irBuiltIns.nothingType,
            value = ctorCall,
        )
    }

    /**
     * Rewrites `require`/`check`/`requireNotNull`/`checkNotNull`/`error` directly to `throw X()`
     * with the no-argument constructor so Kotlin's stdlib default strings (such as
     * `"Failed requirement."`) and lazy message lambdas are never referenced. Under
     * `-Xwasm-use-traps-instead-of-exceptions`, `throw X()` lowers directly to `unreachable`.
     */
    private fun rewritePreconditionCall(expression: IrCall, calleeFqName: String): IrExpression? {
        val regularParams = expression.symbol.owner.parameters.filter { it.kind == IrParameterKind.Regular }
        val start = expression.startOffset
        val end = expression.endOffset

        if (calleeFqName == "kotlin.error" && regularParams.size == 1) {
            return buildThrowNoArg(start, end, "IllegalStateException")
        }

        if ((calleeFqName == "kotlin.require" || calleeFqName == "kotlin.check") && regularParams.size in 1..2) {
            val rawCond = expression.arguments[regularParams[0].indexInParameters] ?: return null
            val transformedCond = rawCond.transform(this, null)
            val exceptionName = if (calleeFqName == "kotlin.require") "IllegalArgumentException" else "IllegalStateException"
            val throwExpr = buildThrowNoArg(start, end, exceptionName) ?: return null
            val negatedCond = IrCallImpl(
                startOffset = start,
                endOffset = end,
                type = pluginContext.irBuiltIns.booleanType,
                symbol = pluginContext.irBuiltIns.booleanNotSymbol,
                typeArgumentsCount = 0,
                origin = IrStatementOrigin.EXCL,
            ).apply {
                arguments[0] = transformedCond
            }
            return IrWhenImpl(
                startOffset = start,
                endOffset = end,
                type = pluginContext.irBuiltIns.unitType,
                origin = IrStatementOrigin.IF,
                branches = listOf(IrBranchImpl(start, end, negatedCond, throwExpr)),
            )
        }

        if ((calleeFqName == "kotlin.requireNotNull" || calleeFqName == "kotlin.checkNotNull") && regularParams.size in 1..2) {
            val parent = currentParent ?: currentFile ?: return null
            val rawValue = expression.arguments[regularParams[0].indexInParameters] ?: return null
            val transformedValue = rawValue.transform(this, null)
            val exceptionName = if (calleeFqName == "kotlin.requireNotNull") "IllegalArgumentException" else "IllegalStateException"
            val throwExpr = buildThrowNoArg(start, end, exceptionName) ?: return null
            val tempVar = buildVariable(
                parent = parent,
                startOffset = start,
                endOffset = end,
                origin = IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
                name = Name.identifier("k2w_nn_${tempCounter++}"),
                type = transformedValue.type,
                isVar = false,
                isConst = false,
                isLateinit = false,
            ).apply {
                initializer = transformedValue
            }
            val eqNull = IrCallImpl(
                startOffset = start,
                endOffset = end,
                type = pluginContext.irBuiltIns.booleanType,
                symbol = pluginContext.irBuiltIns.eqeqSymbol,
                typeArgumentsCount = 0,
                origin = IrStatementOrigin.EQEQ,
            ).apply {
                arguments[0] = IrGetValueImpl(start, end, tempVar.symbol)
                arguments[1] = IrConstImpl.constNull(start, end, pluginContext.irBuiltIns.nothingNType)
            }
            val checkBranch = IrWhenImpl(
                startOffset = start,
                endOffset = end,
                type = pluginContext.irBuiltIns.unitType,
                origin = IrStatementOrigin.IF,
                branches = listOf(IrBranchImpl(start, end, eqNull, throwExpr)),
            )
            val nonNullRead = IrTypeOperatorCallImpl(
                startOffset = start,
                endOffset = end,
                type = expression.type,
                operator = IrTypeOperator.IMPLICIT_CAST,
                typeOperand = expression.type,
                argument = IrGetValueImpl(start, end, tempVar.symbol),
            )
            return IrBlockImpl(
                startOffset = start,
                endOffset = end,
                type = expression.type,
                origin = null,
                statements = listOf(
                    tempVar,
                    checkBranch,
                    nonNullRead,
                ),
            )
        }

        return null
    }

    private fun collectAndValidateMetadata(declaration: IrFunction) {
        val fqName = declaration.fqNameWhenAvailable?.asString() ?: declaration.name.asString()

        val exportAnn = declaration.annotations.firstOrNull { it.type.classFqName == WASM_EXPORT_FQ_NAME }
        val importAnn = declaration.annotations.firstOrNull { it.type.classFqName == WASM_IMPORT_FQ_NAME }
        val fuelAnn = declaration.annotations.firstOrNull { it.type.classFqName == WASM_FUEL_BUDGET_FQ_NAME }
        val capabilityAnns = declaration.annotations.filter { it.type.classFqName == WASM_CAPABILITY_FQ_NAME }

        val fuelBudget = fuelAnn?.let { ann ->
            val raw = (ann.arguments.firstOrNull() as? IrConst)?.value as? Number
            val budget = raw?.toLong()
            if (budget != null && budget <= 0L) {
                report(
                    mode = DiagnosticMode.ERROR,
                    startOffset = ann.startOffset.takeIf { it >= 0 } ?: declaration.startOffset,
                    message = "[k2wasm] @WasmFuelBudget on '$fqName' must be > 0 (got $budget).",
                )
            }
            budget
        }

        val capabilities = mutableListOf<String>()
        for (ann in capabilityAnns) {
            val rawName = ((ann.arguments.firstOrNull() as? IrConst)?.value as? String)?.trim().orEmpty()
            if (rawName.isEmpty()) {
                report(
                    mode = DiagnosticMode.ERROR,
                    startOffset = ann.startOffset.takeIf { it >= 0 } ?: declaration.startOffset,
                    message = "[k2wasm] @WasmCapability on '$fqName' must not be blank.",
                )
            } else {
                capabilities.add(rawName)
            }
        }

        if (exportAnn != null) {
            val explicitName = ((exportAnn.arguments.firstOrNull() as? IrConst)?.value as? String)?.takeIf { it.isNotEmpty() }
            val exportName = explicitName ?: declaration.name.asString()
            val previousOwner = seenExportNames.putIfAbsent(exportName, fqName)
            if (previousOwner != null && previousOwner != fqName) {
                report(
                    mode = DiagnosticMode.ERROR,
                    startOffset = declaration.startOffset,
                    message = "[k2wasm] Duplicate @WasmExport('$exportName') on '$fqName' (already declared on '$previousOwner').",
                )
            }
            collectedExports.add(
                ExportMetadataRecord(
                    exportName = exportName,
                    kotlinFqName = fqName,
                    signature = formatWasmSignature(declaration),
                    noAlloc = declaration.hasAnnotation(WASM_NO_ALLOC_FQ_NAME),
                    fuelBudget = fuelBudget?.takeIf { it > 0L },
                ),
            )
        }

        if (importAnn != null) {
            val moduleName = ((importAnn.arguments.getOrNull(0) as? IrConst)?.value as? String).orEmpty()
            val explicitImport = ((importAnn.arguments.getOrNull(1) as? IrConst)?.value as? String)?.takeIf { it.isNotEmpty() }
            val importName = explicitImport ?: declaration.name.asString()
            collectedImports.add(
                ImportMetadataRecord(
                    moduleName = moduleName,
                    importName = importName,
                    kotlinFqName = fqName,
                    signature = formatWasmSignature(declaration),
                    capabilities = capabilities.distinct().sorted(),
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

    private fun isStringPlusCall(fqName: String, callee: IrFunction): Boolean {
        if (fqName != "kotlin.String.plus") return false
        return callee.returnType.isString()
    }

    private fun report(mode: DiagnosticMode, startOffset: Int, message: String) {
        val severity = when (mode) {
            DiagnosticMode.OFF -> return
            DiagnosticMode.WARN -> CompilerMessageSeverity.WARNING
            DiagnosticMode.ERROR -> CompilerMessageSeverity.ERROR
        }
        val location = currentFile?.let { file ->
            if (startOffset >= 0) {
                val range = file.fileEntry.getSourceRangeInfo(startOffset, startOffset)
                CompilerMessageLocation.create(file.path, range.startLineNumber + 1, range.startColumnNumber + 1, null)
            } else {
                CompilerMessageLocation.create(file.path, -1, -1, null)
            }
        }
        diagnosticSink.report(severity, message, location)
    }

    companion object {
        private val KOTLIN_PACKAGE: FqName = FqName("kotlin")
        private val WASM_NO_ALLOC_FQ_NAME: FqName = FqName("com.xalitoria.k2wasm.runtime.WasmNoAlloc")
        private val WASM_CAPABILITY_FQ_NAME: FqName = FqName("com.xalitoria.k2wasm.runtime.WasmCapability")
        private val WASM_FUEL_BUDGET_FQ_NAME: FqName = FqName("com.xalitoria.k2wasm.runtime.WasmFuelBudget")
        private val WASM_EXPORT_FQ_NAME: FqName = FqName("kotlin.wasm.WasmExport")
        private val WASM_IMPORT_FQ_NAME: FqName = FqName("kotlin.wasm.WasmImport")

        private val STRIPPABLE_EXCEPTION_CLASSES: Set<String> = setOf(
            "kotlin.IllegalArgumentException",
            "kotlin.IllegalStateException",
            "kotlin.IndexOutOfBoundsException",
            "kotlin.UnsupportedOperationException",
            "kotlin.NoSuchElementException",
            "kotlin.RuntimeException",
        )

        private val ALLOCATING_STDLIB_CALLS: Set<String> = setOf(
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
        )
    }
}
