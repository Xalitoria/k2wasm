@file:OptIn(UnsafeDuringIrConstructionAPI::class)

package com.xalitoria.k2wasm.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.builders.declarations.buildVariable
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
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
import org.jetbrains.kotlin.ir.types.isStringClassType
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.parentAsClass
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/**
 * Rewrites `require`/`check`/`requireNotNull`/`checkNotNull`/`error` and standard single-string
 * exception constructors to direct no-arg throws, so Kotlin's stdlib default message strings and
 * lazy message lambdas are never referenced.
 */
internal class PreconditionRewriter(
    private val pluginContext: IrPluginContext,
) {
    private var tempCounter: Int = 0
    private val noArgExceptionCtors: MutableMap<String, IrConstructorSymbol?> = mutableMapOf()

    private fun findNoArgExceptionCtor(simpleName: String): IrConstructorSymbol? =
        noArgExceptionCtors.getOrPut(simpleName) {
            pluginContext.finderForBuiltins()
                .findConstructors(ClassId(K2WasmAnnotations.KOTLIN_PACKAGE, Name.identifier(simpleName)))
                .firstOrNull { symbol ->
                    symbol.owner.parameters.none { it.kind == IrParameterKind.Regular }
                }
        }

    fun rewriteExceptionConstructor(expression: IrConstructorCall, fqName: String): IrExpression? {
        if (fqName !in STRIPPABLE_EXCEPTION_CLASSES) return null
        val regularParams = expression.symbol.owner.parameters.filter { it.kind == IrParameterKind.Regular }
        if (regularParams.size != 1 || !regularParams[0].type.isStringClassType()) return null
        val simpleName = fqName.substringAfterLast('.')
        val noArgCtor = findNoArgExceptionCtor(simpleName) ?: return null
        return IrConstructorCallImpl(
            startOffset = expression.startOffset,
            endOffset = expression.endOffset,
            type = expression.type,
            symbol = noArgCtor,
            typeArgumentsCount = 0,
            constructorTypeArgumentsCount = 0,
        )
    }

    fun rewriteCall(
        expression: IrCall,
        calleeFqName: String,
        currentParent: IrDeclarationParent?,
        transformExpr: (IrExpression) -> IrExpression,
    ): IrExpression? {
        val regularParams = expression.symbol.owner.parameters.filter { it.kind == IrParameterKind.Regular }
        val start = expression.startOffset
        val end = expression.endOffset

        if (calleeFqName == "kotlin.error" && regularParams.size == 1) {
            return buildThrowNoArg(start, end, "IllegalStateException")
        }

        if ((calleeFqName == "kotlin.require" || calleeFqName == "kotlin.check") && regularParams.size in 1..2) {
            val rawCond = expression.arguments[regularParams[0].indexInParameters] ?: return null
            val transformedCond = transformExpr(rawCond)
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
            // Only attach local IrVariables to valid function parents (never directly to IrFile or IrClass).
            val parent = currentParent as? IrFunction ?: return null
            val rawValue = expression.arguments[regularParams[0].indexInParameters] ?: return null
            val transformedValue = transformExpr(rawValue)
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
                statements = listOf(tempVar, checkBranch, nonNullRead),
            )
        }

        return null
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

    companion object {
        internal val LAZY_PRECONDITION_CALLS: Set<String> = setOf(
            "kotlin.require",
            "kotlin.check",
            "kotlin.requireNotNull",
            "kotlin.checkNotNull",
        )

        internal val STRIPPABLE_EXCEPTION_CLASSES: Set<String> = setOf(
            "kotlin.IllegalArgumentException",
            "kotlin.IllegalStateException",
            "kotlin.IndexOutOfBoundsException",
            "kotlin.UnsupportedOperationException",
            "kotlin.NoSuchElementException",
            "kotlin.RuntimeException",
        )
    }
}
