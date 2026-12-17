@file:OptIn(UnsafeDuringIrConstructionAPI::class)

package com.xalitoria.k2wasm.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageLocation
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrConstructor
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.path
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrDelegatingConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionReference
import org.jetbrains.kotlin.ir.expressions.IrPropertyReference
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrStringConcatenation
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.parentAsClass
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import java.util.Collections
import java.util.IdentityHashMap

/**
 * K2-compatible IR coordinator composing [PreconditionRewriter], [ForbiddenApiChecker],
 * [NoAllocChecker], and [AbiMetadataCollector].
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

    private val inlineCallableExpressions: MutableSet<IrExpression> =
        Collections.newSetFromMap(IdentityHashMap())

    private val forbiddenApiChecker = ForbiddenApiChecker(config.forbiddenApiPrefixes)
    private val noAllocChecker = NoAllocChecker(config.allocatingApiPrefixes)
    private val preconditionRewriter = PreconditionRewriter(pluginContext)
    private val metadataCollector = AbiMetadataCollector(::report)

    internal val visitedSourceFiles: MutableSet<String> = LinkedHashSet()
    internal val collectedExports: List<ExportMetadataRecord> get() = metadataCollector.exports
    internal val collectedImports: List<ImportMetadataRecord> get() = metadataCollector.imports

    override fun visitFile(declaration: IrFile): IrFile {
        val previousFile = currentFile
        currentFile = declaration
        visitedSourceFiles.add(declaration.path)
        try {
            return super.visitFile(declaration)
        } finally {
            currentFile = previousFile
        }
    }

    override fun visitClass(declaration: IrClass): IrStatement {
        val annotated = declaration.hasAnnotation(K2WasmAnnotations.WASM_NO_ALLOC)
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
        metadataCollector.collectAndValidate(
            declaration = declaration,
            sourceFile = currentFile?.path.orEmpty(),
            insideNoAllocScope = noAllocDepth > 0,
        )
        val annotated = declaration.hasAnnotation(K2WasmAnnotations.WASM_NO_ALLOC)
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

    private fun scanDroppedForForbiddenApis(expr: IrExpression?) {
        if (expr == null) return
        val savedDepth = noAllocDepth
        noAllocDepth = 0
        try {
            expr.transform(this, null)
        } finally {
            noAllocDepth = savedDepth
        }
    }

    override fun visitCall(expression: IrCall): IrExpression {
        val callee = expression.symbol.owner
        val calleeFqName = callee.fqNameWhenAvailable?.asString()

        // Always check forbidApi (including property FQNs for getters/setters) before stripping/rewriting
        // so forbidApi diagnostics stay consistent across debug and release profiles.
        checkForbiddenApi(calleeFqName, expression.startOffset)
        callee.correspondingPropertySymbol?.owner?.fqNameWhenAvailable?.asString()?.let { propFq ->
            checkForbiddenApi(propFq, expression.startOffset)
        }

        if (config.stripAssertions && calleeFqName == "kotlin.assert") {
            for (arg in expression.arguments) scanDroppedForForbiddenApis(arg)
            return org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl(
                startOffset = expression.startOffset,
                endOffset = expression.endOffset,
                type = pluginContext.irBuiltIns.unitType,
            )
        }

        if (config.stripPreconditionMessages && calleeFqName != null) {
            val regularParams = callee.parameters.filter { it.kind == IrParameterKind.Regular }
            val keptArgIndex = when {
                calleeFqName == "kotlin.error" && regularParams.size == 1 -> -1
                calleeFqName in PreconditionRewriter.LAZY_PRECONDITION_CALLS && regularParams.size in 1..2 ->
                    regularParams[0].indexInParameters
                else -> Int.MIN_VALUE
            }
            preconditionRewriter.rewriteCall(expression, calleeFqName, currentParent) { expr ->
                expr.transform(this, null)
            }?.let { rewritten ->
                if (keptArgIndex != Int.MIN_VALUE) {
                    for (i in expression.arguments.indices) {
                        if (i != keptArgIndex) scanDroppedForForbiddenApis(expression.arguments[i])
                    }
                }
                return rewritten
            }
        }

        if (noAllocDepth > 0 && config.noAllocMode != DiagnosticMode.OFF && noAllocChecker.isAllocatingCall(calleeFqName, callee)) {
            report(
                mode = config.noAllocMode,
                startOffset = expression.startOffset,
                message = "[k2wasm] Allocation via '${calleeFqName ?: callee.name.asString()}' inside @WasmNoAlloc scope '$currentScopeName'.",
            )
        }

        // Exempt the lazy message lambda (2nd regular argument) of require/check/requireNotNull/checkNotNull
        // from @WasmNoAlloc in non-stripping profiles so @WasmNoAlloc behaves consistently across all profiles.
        val isLazyPrecondition = calleeFqName in PreconditionRewriter.LAZY_PRECONDITION_CALLS
        val lazyMessageParamIndex = if (isLazyPrecondition && noAllocDepth > 0) {
            callee.parameters.filter { it.kind == IrParameterKind.Regular }.getOrNull(1)?.indexInParameters
        } else {
            null
        }

        val addedInlineCallables = mutableListOf<IrExpression>()
        if (noAllocDepth > 0 && config.noAllocMode != DiagnosticMode.OFF && callee.isInline) {
            for (param in callee.parameters) {
                if (!param.isNoinline) {
                    val arg = expression.arguments.getOrNull(param.indexInParameters)
                    val unwrapped = if (arg is IrBlock && arg.origin == IrStatementOrigin.ADAPTED_FUNCTION_REFERENCE) {
                        arg.statements.lastOrNull() as? IrExpression
                    } else {
                        arg
                    }
                    if ((unwrapped is IrFunctionExpression || unwrapped is IrFunctionReference || unwrapped is IrPropertyReference) &&
                        inlineCallableExpressions.add(unwrapped)
                    ) {
                        addedInlineCallables.add(unwrapped)
                    }
                }
            }
        }

        try {
            if (lazyMessageParamIndex != null) {
                for (i in expression.arguments.indices) {
                    val arg = expression.arguments[i] ?: continue
                    expression.arguments[i] = if (i == lazyMessageParamIndex) {
                        val savedDepth = noAllocDepth
                        noAllocDepth = 0
                        try {
                            arg.transform(this, null)
                        } finally {
                            noAllocDepth = savedDepth
                        }
                    } else {
                        arg.transform(this, null)
                    }
                }
                return expression
            }
            return super.visitCall(expression)
        } finally {
            if (addedInlineCallables.isNotEmpty()) {
                for (item in addedInlineCallables) inlineCallableExpressions.remove(item)
            }
        }
    }

    override fun visitFunctionExpression(expression: IrFunctionExpression): IrExpression {
        if (noAllocDepth > 0 && config.noAllocMode != DiagnosticMode.OFF && expression !in inlineCallableExpressions) {
            report(
                mode = config.noAllocMode,
                startOffset = expression.startOffset,
                message = "[k2wasm] Non-inlined lambda expression may allocate a closure inside @WasmNoAlloc scope '$currentScopeName'. " +
                    "Hint: extract a top-level function or pass the lambda to an inline helper.",
            )
        }
        return super.visitFunctionExpression(expression)
    }

    override fun visitFunctionReference(expression: IrFunctionReference): IrExpression {
        val target = expression.symbol.owner
        val targetFqName = target.fqNameWhenAvailable?.asString()
        checkForbiddenApi(targetFqName, expression.startOffset)
        if (target is IrConstructor) {
            checkForbiddenApi(target.parentAsClass.fqNameWhenAvailable?.asString(), expression.startOffset)
        }
        if (noAllocDepth > 0 && config.noAllocMode != DiagnosticMode.OFF) {
            if (expression !in inlineCallableExpressions) {
                report(
                    mode = config.noAllocMode,
                    startOffset = expression.startOffset,
                    message = "[k2wasm] Non-inlined callable reference '::${target.name.asString()}' may allocate a closure inside @WasmNoAlloc scope '$currentScopeName'.",
                )
            }
            // Even when passed to an inline parameter, invoking the referenced target allocates if it is
            // a non-value constructor or an allocating function (checked pre-inlining).
            when (target) {
                is IrConstructor -> {
                    val constructedClass = target.parentAsClass
                    val classFq = constructedClass.fqNameWhenAvailable?.asString()
                    if (!constructedClass.isValue || noAllocChecker.isMarkedAllocating(target, classFq)) {
                        report(
                            mode = config.noAllocMode,
                            startOffset = expression.startOffset,
                            message = "[k2wasm] Heap allocation via constructor reference '::${classFq ?: constructedClass.name.asString()}' inside @WasmNoAlloc scope '$currentScopeName'.",
                        )
                    }
                }
                is IrSimpleFunction -> {
                    if (noAllocChecker.isAllocatingCall(targetFqName, target)) {
                        report(
                            mode = config.noAllocMode,
                            startOffset = expression.startOffset,
                            message = "[k2wasm] Allocation via callable reference '::${targetFqName ?: target.name.asString()}' inside @WasmNoAlloc scope '$currentScopeName'.",
                        )
                    }
                }
            }
        }
        return super.visitFunctionReference(expression)
    }

    override fun visitPropertyReference(expression: IrPropertyReference): IrExpression {
        val prop = expression.symbol.owner
        checkForbiddenApi(prop.fqNameWhenAvailable?.asString(), expression.startOffset)
        val getter = expression.getter?.owner
        val setter = expression.setter?.owner
        val getterFq = getter?.fqNameWhenAvailable?.asString()
        val setterFq = setter?.fqNameWhenAvailable?.asString()
        getterFq?.let { checkForbiddenApi(it, expression.startOffset) }
        setterFq?.let { checkForbiddenApi(it, expression.startOffset) }
        if (noAllocDepth > 0 && config.noAllocMode != DiagnosticMode.OFF) {
            if (expression !in inlineCallableExpressions) {
                report(
                    mode = config.noAllocMode,
                    startOffset = expression.startOffset,
                    message = "[k2wasm] Non-inlined property reference '::${prop.name.asString()}' may allocate inside @WasmNoAlloc scope '$currentScopeName'.",
                )
            }
            if (getter != null && noAllocChecker.isAllocatingCall(getterFq, getter)) {
                report(
                    mode = config.noAllocMode,
                    startOffset = expression.startOffset,
                    message = "[k2wasm] Allocation via property getter reference '::${prop.name.asString()}' inside @WasmNoAlloc scope '$currentScopeName'.",
                )
            }
            if (setter != null && noAllocChecker.isAllocatingCall(setterFq, setter)) {
                report(
                    mode = config.noAllocMode,
                    startOffset = expression.startOffset,
                    message = "[k2wasm] Allocation via property setter reference '::${prop.name.asString()}' inside @WasmNoAlloc scope '$currentScopeName'.",
                )
            }
        }
        return super.visitPropertyReference(expression)
    }

    override fun visitConstructorCall(expression: IrConstructorCall): IrExpression {
        val ctor = expression.symbol.owner
        val constructedClass = ctor.parentAsClass
        val fqName = constructedClass.fqNameWhenAvailable?.asString()

        // Always enforce forbidApi and @WasmNoAlloc BEFORE rewriting exception constructors.
        checkForbiddenApi(fqName, expression.startOffset)
        if (noAllocDepth > 0 && config.noAllocMode != DiagnosticMode.OFF) {
            if (!constructedClass.isValue || noAllocChecker.isMarkedAllocating(ctor, fqName)) {
                val className = fqName ?: constructedClass.name.asString()
                report(
                    mode = config.noAllocMode,
                    startOffset = expression.startOffset,
                    message = "[k2wasm] Heap allocation 'new $className(...)' inside @WasmNoAlloc scope '$currentScopeName'.",
                )
            }
        }

        if (config.stripPreconditionMessages && fqName != null) {
            preconditionRewriter.rewriteExceptionConstructor(expression, fqName)?.let { rewritten ->
                for (arg in expression.arguments) scanDroppedForForbiddenApis(arg)
                return rewritten
            }
        }
        return super.visitConstructorCall(expression)
    }

    override fun visitDelegatingConstructorCall(expression: IrDelegatingConstructorCall): IrExpression {
        val constructedClass = expression.symbol.owner.parentAsClass
        checkForbiddenApi(constructedClass.fqNameWhenAvailable?.asString(), expression.startOffset)
        return super.visitDelegatingConstructorCall(expression)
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

    private fun checkForbiddenApi(fqName: String?, startOffset: Int) {
        if (config.forbiddenApiMode == DiagnosticMode.OFF) return
        val matchedPrefix = forbiddenApiChecker.findMatch(fqName) ?: return
        report(
            mode = config.forbiddenApiMode,
            startOffset = startOffset,
            message = "[k2wasm] Forbidden API call '$fqName' (matched rule '$matchedPrefix') inside '$currentScopeName'.",
        )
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
}
