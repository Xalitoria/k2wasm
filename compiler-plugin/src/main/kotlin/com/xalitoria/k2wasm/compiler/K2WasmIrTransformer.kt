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
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrStringConcatenation
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstructorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrThrowImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrWhenImpl
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.isString
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.parentAsClass
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * K2-compatible IR optimization and reliability pass for Kotlin/Wasm modules.
 *
 * Responsibilities:
 * 1. **Precondition message stripping** (`stripPreconditionMessages`): rewrites
 *    `require(cond) { ... }`, `check(cond) { ... }`, `requireNotNull(v) { ... }`,
 *    `checkNotNull(v) { ... }`, and `error(msg)` to drop lazy-message lambdas and string
 *    formatting (which otherwise pull in `StringBuilder`, `Int.toString`, and exception text).
 * 2. **Assertion stripping** (`stripAssertions`): removes `kotlin.assert(...)` calls cleanly.
 * 3. **`@WasmNoAlloc` checking** (`noAllocMode`): statically detects heap allocations (non-value
 *    class constructors, string concatenations, allocating array/collection helpers, and
 *    non-inlined function expressions) inside annotated functions/classes.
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

    private val noArgExceptionCtors: MutableMap<String, IrConstructorSymbol?> = mutableMapOf()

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

        // Visit arguments, but skip flagging inline lambda literals passed to inline functions.
        if (noAllocDepth > 0 && config.noAllocMode != DiagnosticMode.OFF && callee.isInline) {
            expression.transformChildren(this, null)
            return expression
        }
        return super.visitCall(expression)
    }

    override fun visitConstructorCall(expression: IrConstructorCall): IrExpression {
        val constructedClass = expression.symbol.owner.parentAsClass
        val fqName = constructedClass.fqNameWhenAvailable?.asString()
        if (config.stripPreconditionMessages && fqName != null && fqName in STRIPPABLE_EXCEPTION_CLASSES) {
            val regularParams = expression.symbol.owner.parameters.filter { it.kind == IrParameterKind.Regular }
            if (regularParams.size == 1 && regularParams[0].type.isString()) {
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
                message = "[k2wasm] String concatenation allocates on the WasmGC heap inside @WasmNoAlloc scope '$currentScopeName'.",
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
            return IrBlockImpl(
                startOffset = start,
                endOffset = end,
                type = expression.type,
                origin = null,
                statements = listOf(
                    tempVar,
                    checkBranch,
                    IrGetValueImpl(start, end, expression.type, tempVar.symbol, null),
                ),
            )
        }

        return null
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
        )
    }
}
