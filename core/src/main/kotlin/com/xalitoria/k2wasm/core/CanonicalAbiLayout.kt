package com.xalitoria.k2wasm.core

/** Core WebAssembly scalar type used by the Component Model Canonical ABI. */
internal enum class FlatType(val kotlinType: String, val zeroLiteral: String) {
    I32("Int", "0"),
    I64("Long", "0L"),
    F32("Float", "0f"),
    F64("Double", "0.0"),
}

internal data class TypeKey(val scopeName: String, val typeName: String)

internal sealed interface ResolvedType {
    data class Primitive(val kind: WitPrimitive) : ResolvedType
    data class ListType(val element: ResolvedType) : ResolvedType
    data class OptionType(val inner: ResolvedType) : ResolvedType
    data class ResultType(val ok: ResolvedType?, val err: ResolvedType?) : ResolvedType
    data class TupleType(val elements: List<ResolvedType>) : ResolvedType
    data class Defined(val key: TypeKey, val def: ResolvedTypeDef) : ResolvedType
}

internal sealed interface ResolvedTypeDef {
    val key: TypeKey
    val doc: String?

    data class Alias(
        override val key: TypeKey,
        val target: ResolvedType,
        override val doc: String?,
    ) : ResolvedTypeDef

    data class Record(
        override val key: TypeKey,
        val fields: List<ResolvedField>,
        override val doc: String?,
    ) : ResolvedTypeDef

    data class EnumDef(
        override val key: TypeKey,
        val cases: List<WitEnumCase>,
        override val doc: String?,
    ) : ResolvedTypeDef

    data class FlagsDef(
        override val key: TypeKey,
        val flags: List<WitFlag>,
        override val doc: String?,
    ) : ResolvedTypeDef

    data class Variant(
        override val key: TypeKey,
        val cases: List<ResolvedVariantCase>,
        override val doc: String?,
    ) : ResolvedTypeDef
}

internal data class ResolvedField(val name: String, val type: ResolvedType, val doc: String?)
internal data class ResolvedVariantCase(val name: String, val payload: ResolvedType?, val doc: String?)
internal data class ResolvedParam(val name: String, val type: ResolvedType)

internal data class ResolvedFunction(
    val name: String,
    val params: List<ResolvedParam>,
    val result: ResolvedType?,
    val doc: String?,
)

internal data class ResolvedInterface(
    val name: String,
    val qualifiedName: String,
    val functions: List<ResolvedFunction>,
    val doc: String?,
)

internal data class ResolvedWorld(
    val name: String,
    val packageName: WitPackageName?,
    val types: List<ResolvedTypeDef>,
    val importedInterfaces: List<ResolvedInterface>,
    val exportedInterfaces: List<ResolvedInterface>,
    val importedFunctions: List<ResolvedFunction>,
    val exportedFunctions: List<ResolvedFunction>,
)

internal data class TypeLayout(val size: Int, val align: Int)
internal data class FieldLayout(val name: String, val type: ResolvedType, val offset: Int)
internal data class RecordLayout(val size: Int, val align: Int, val fields: List<FieldLayout>)
internal data class VariantLayout(
    val size: Int,
    val align: Int,
    val discriminantSize: Int,
    val payloadOffset: Int,
)

internal data class CoreFunctionAbi(
    val params: List<ResolvedParam>,
    val result: ResolvedType?,
    val flatParams: List<FlatType>,
    val flatResults: List<FlatType>,
    val indirectParams: Boolean,
    val indirectResult: Boolean,
    val paramRecordLayout: RecordLayout?,
    val resultLayout: TypeLayout?,
    val coreParams: List<FlatType>,
    val coreResult: FlatType?,
    val needsPostReturn: Boolean,
)

/** Resolves WIT references, checks for cycles, and computes exact Canonical ABI memory/flat layouts. */
internal object CanonicalAbiLayout {
    const val MAX_FLAT_PARAMS: Int = 16
    const val MAX_FLAT_RESULTS: Int = 1

    fun resolveWorld(doc: WitDocument, worldName: String?): ResolvedWorld =
        WorldResolver(doc, worldName).resolve()

    private class WorldResolver(
        private val doc: WitDocument,
        private val worldName: String?,
    ) {
        private val rootWorld: WitWorld = doc.findWorld(worldName)
        private val merged: WitWorld = flattenWorldIncludes(doc, rootWorld, LinkedHashSet())
        private val interfacesByKey: Map<String, WitInterface> = buildMap {
            for (iface in doc.interfaces) {
                put(iface.name, iface)
                put(iface.qualifiedName, iface)
            }
        }
        private val resolvedDefs = LinkedHashMap<TypeKey, ResolvedTypeDef>()
        private val visiting = LinkedHashSet<TypeKey>()

        fun resolve(): ResolvedWorld {
            val worldScope = "\$world:${merged.name}"
            val worldLocals = merged.types.associateBy { it.name }
            for (def in merged.types) {
                resolveDef(TypeKey(worldScope, def.name), def, worldLocals, merged.uses)
            }

            val importedInterfaces = mutableListOf<ResolvedInterface>()
            val importedFunctions = mutableListOf<ResolvedFunction>()
            for (item in merged.imports) {
                when (item) {
                    is WitWorldItem.InterfaceRef -> importedInterfaces.add(resolveInterface(findRawInterface(item.name)))
                    is WitWorldItem.InlineInterface -> importedInterfaces.add(resolveInterface(item.witInterface))
                    is WitWorldItem.FunctionItem -> importedFunctions.add(
                        ResolvedFunction(
                            name = item.function.name,
                            params = item.function.params.map { p ->
                                ResolvedParam(p.name, resolveType(p.type, worldScope, worldLocals, merged.uses))
                            },
                            result = item.function.result?.let { resolveType(it, worldScope, worldLocals, merged.uses) },
                            doc = item.function.doc,
                        ),
                    )
                }
            }

            val exportedInterfaces = mutableListOf<ResolvedInterface>()
            val exportedFunctions = mutableListOf<ResolvedFunction>()
            for (item in merged.exports) {
                when (item) {
                    is WitWorldItem.InterfaceRef -> exportedInterfaces.add(resolveInterface(findRawInterface(item.name)))
                    is WitWorldItem.InlineInterface -> exportedInterfaces.add(resolveInterface(item.witInterface))
                    is WitWorldItem.FunctionItem -> exportedFunctions.add(
                        ResolvedFunction(
                            name = item.function.name,
                            params = item.function.params.map { p ->
                                ResolvedParam(p.name, resolveType(p.type, worldScope, worldLocals, merged.uses))
                            },
                            result = item.function.result?.let { resolveType(it, worldScope, worldLocals, merged.uses) },
                            doc = item.function.doc,
                        ),
                    )
                }
            }

            return ResolvedWorld(
                name = merged.name,
                packageName = merged.packageName ?: doc.packageName,
                types = resolvedDefs.values.toList(),
                importedInterfaces = importedInterfaces,
                exportedInterfaces = exportedInterfaces,
                importedFunctions = importedFunctions,
                exportedFunctions = exportedFunctions,
            )
        }

        private fun findRawInterface(ref: String): WitInterface =
            interfacesByKey[ref]
                ?: throw IllegalArgumentException("WIT interface '$ref' referenced in world '${rootWorld.name}' was not found.")

        private fun resolveNamedInScope(
            typeName: String,
            scopeName: String,
            localTypes: Map<String, WitTypeDef>,
            uses: List<WitUse>,
        ): ResolvedType {
            localTypes[typeName]?.let { rawDef ->
                val key = TypeKey(scopeName, rawDef.name)
                return ResolvedType.Defined(key, resolveDef(key, rawDef, localTypes, uses))
            }
            for (use in uses) {
                val matched = use.items.firstOrNull { it.localName == typeName } ?: continue
                val targetIface = findRawInterface(use.sourceInterface)
                val targetLocals = targetIface.types.associateBy { it.name }
                return resolveNamedInScope(matched.name, targetIface.name, targetLocals, targetIface.uses)
            }
            throw IllegalArgumentException("Unknown WIT type '$typeName' referenced in '$scopeName'.")
        }

        private fun resolveType(
            raw: WitType,
            scopeName: String,
            localTypes: Map<String, WitTypeDef>,
            uses: List<WitUse>,
        ): ResolvedType = when (raw) {
            is WitType.Primitive -> ResolvedType.Primitive(raw.kind)
            is WitType.ListType -> ResolvedType.ListType(resolveType(raw.element, scopeName, localTypes, uses))
            is WitType.OptionType -> ResolvedType.OptionType(resolveType(raw.inner, scopeName, localTypes, uses))
            is WitType.ResultType -> ResolvedType.ResultType(
                ok = raw.ok?.let { resolveType(it, scopeName, localTypes, uses) },
                err = raw.err?.let { resolveType(it, scopeName, localTypes, uses) },
            )
            is WitType.TupleType -> ResolvedType.TupleType(
                raw.elements.map { resolveType(it, scopeName, localTypes, uses) },
            )
            is WitType.Named -> resolveNamedInScope(raw.name, scopeName, localTypes, uses)
        }

        private fun resolveDef(
            key: TypeKey,
            raw: WitTypeDef,
            localTypes: Map<String, WitTypeDef>,
            uses: List<WitUse>,
        ): ResolvedTypeDef {
            resolvedDefs[key]?.let { return it }
            if (!visiting.add(key)) {
                throw IllegalArgumentException(
                    "Cyclic WIT type definition detected involving '${key.scopeName}.${key.typeName}'.",
                )
            }
            val resolved = try {
                when (raw) {
                    is WitTypeDef.Alias -> ResolvedTypeDef.Alias(
                        key = key,
                        target = resolveType(raw.target, key.scopeName, localTypes, uses),
                        doc = raw.doc,
                    )
                    is WitTypeDef.Record -> ResolvedTypeDef.Record(
                        key = key,
                        fields = raw.fields.map { f ->
                            ResolvedField(f.name, resolveType(f.type, key.scopeName, localTypes, uses), f.doc)
                        },
                        doc = raw.doc,
                    )
                    is WitTypeDef.EnumDef -> ResolvedTypeDef.EnumDef(key = key, cases = raw.cases, doc = raw.doc)
                    is WitTypeDef.FlagsDef -> ResolvedTypeDef.FlagsDef(key = key, flags = raw.flags, doc = raw.doc)
                    is WitTypeDef.Variant -> ResolvedTypeDef.Variant(
                        key = key,
                        cases = raw.cases.map { c ->
                            ResolvedVariantCase(
                                name = c.name,
                                payload = c.payload?.let { resolveType(it, key.scopeName, localTypes, uses) },
                                doc = c.doc,
                            )
                        },
                        doc = raw.doc,
                    )
                }
            } finally {
                visiting.remove(key)
            }
            resolvedDefs[key] = resolved
            return resolved
        }

        private fun resolveInterface(raw: WitInterface): ResolvedInterface {
            val locals = raw.types.associateBy { it.name }
            for (def in raw.types) {
                resolveDef(TypeKey(raw.name, def.name), def, locals, raw.uses)
            }
            val funcs = raw.functions.map { fn ->
                ResolvedFunction(
                    name = fn.name,
                    params = fn.params.map { p -> ResolvedParam(p.name, resolveType(p.type, raw.name, locals, raw.uses)) },
                    result = fn.result?.let { resolveType(it, raw.name, locals, raw.uses) },
                    doc = fn.doc,
                )
            }
            return ResolvedInterface(
                name = raw.name,
                qualifiedName = raw.qualifiedName,
                functions = funcs,
                doc = raw.doc,
            )
        }
    }

    private fun flattenWorldIncludes(
        doc: WitDocument,
        world: WitWorld,
        visiting: MutableSet<String>,
    ): WitWorld {
        if (world.includes.isEmpty()) return world
        if (!visiting.add(world.name)) {
            throw IllegalArgumentException("Cyclic WIT world 'include' detected involving '${world.name}'.")
        }
        val uses = mutableListOf<WitUse>()
        val types = mutableListOf<WitTypeDef>()
        val imports = mutableListOf<WitWorldItem>()
        val exports = mutableListOf<WitWorldItem>()
        try {
            for (inc in world.includes) {
                val target = doc.findWorld(inc)
                val flat = flattenWorldIncludes(doc, target, visiting)
                uses.addAll(flat.uses)
                types.addAll(flat.types)
                imports.addAll(flat.imports)
                exports.addAll(flat.exports)
            }
        } finally {
            visiting.remove(world.name)
        }
        uses.addAll(world.uses)
        types.addAll(world.types)
        imports.addAll(world.imports)
        exports.addAll(world.exports)
        return world.copy(uses = uses, types = types, imports = imports, exports = exports, includes = emptyList())
    }

    fun unwrapAlias(type: ResolvedType): ResolvedType {
        var cur = type
        while (cur is ResolvedType.Defined && cur.def is ResolvedTypeDef.Alias) {
            cur = cur.def.target
        }
        return cur
    }

    fun alignTo(offset: Int, align: Int): Int {
        require(align > 0 && (align and (align - 1)) == 0) { "Alignment must be a power of two (got $align)." }
        return (offset + align - 1) and (align - 1).inv()
    }

    fun discriminantSize(caseCount: Int): Int = when {
        caseCount <= 256 -> 1
        caseCount <= 65_536 -> 2
        else -> 4
    }

    fun flagsWordCount(flagCount: Int): Int = if (flagCount == 0) 0 else (flagCount + 31) / 32

    fun flagsLayout(flagCount: Int): TypeLayout = when {
        flagCount == 0 -> TypeLayout(0, 1)
        flagCount <= 8 -> TypeLayout(1, 1)
        flagCount <= 16 -> TypeLayout(2, 2)
        flagCount <= 32 -> TypeLayout(4, 4)
        else -> TypeLayout(flagsWordCount(flagCount) * 4, 4)
    }

    fun layoutOf(type: ResolvedType): TypeLayout = when (val t = unwrapAlias(type)) {
        is ResolvedType.Primitive -> when (t.kind) {
            WitPrimitive.BOOL, WitPrimitive.U8, WitPrimitive.S8 -> TypeLayout(1, 1)
            WitPrimitive.U16, WitPrimitive.S16 -> TypeLayout(2, 2)
            WitPrimitive.U32, WitPrimitive.S32, WitPrimitive.F32, WitPrimitive.CHAR -> TypeLayout(4, 4)
            WitPrimitive.U64, WitPrimitive.S64, WitPrimitive.F64 -> TypeLayout(8, 8)
            WitPrimitive.STRING -> TypeLayout(8, 4)
        }
        is ResolvedType.ListType -> TypeLayout(8, 4)
        is ResolvedType.OptionType -> {
            val vl = variantLayoutOf(listOf(null, t.inner))
            TypeLayout(vl.size, vl.align)
        }
        is ResolvedType.ResultType -> {
            val vl = variantLayoutOf(listOf(t.ok, t.err))
            TypeLayout(vl.size, vl.align)
        }
        is ResolvedType.TupleType -> {
            val rl = recordLayoutOf(t.elements.mapIndexed { i, e -> "v$i" to e })
            TypeLayout(rl.size, rl.align)
        }
        is ResolvedType.Defined -> when (val d = t.def) {
            is ResolvedTypeDef.Alias -> layoutOf(d.target)
            is ResolvedTypeDef.Record -> {
                val rl = recordLayoutOf(d.fields.map { it.name to it.type })
                TypeLayout(rl.size, rl.align)
            }
            is ResolvedTypeDef.EnumDef -> {
                val s = discriminantSize(d.cases.size)
                TypeLayout(s, s)
            }
            is ResolvedTypeDef.FlagsDef -> flagsLayout(d.flags.size)
            is ResolvedTypeDef.Variant -> {
                val vl = variantLayoutOf(d.cases.map { it.payload })
                TypeLayout(vl.size, vl.align)
            }
        }
    }

    fun recordLayoutOf(fields: List<Pair<String, ResolvedType>>): RecordLayout {
        var maxAlign = 1
        var cursor = 0
        val out = ArrayList<FieldLayout>(fields.size)
        for ([name, fieldType] in fields) {
            val l = layoutOf(fieldType)
            if (l.align > maxAlign) maxAlign = l.align
            val offset = alignTo(cursor, l.align)
            out.add(FieldLayout(name, fieldType, offset))
            cursor = offset + l.size
        }
        return RecordLayout(size = alignTo(cursor, maxAlign), align = maxAlign, fields = out)
    }

    fun variantLayoutOf(casePayloads: List<ResolvedType?>): VariantLayout {
        val discSize = discriminantSize(casePayloads.size)
        var maxPayloadAlign = 1
        var maxPayloadSize = 0
        for (payload in casePayloads) {
            if (payload != null) {
                val l = layoutOf(payload)
                if (l.align > maxPayloadAlign) maxPayloadAlign = l.align
                if (l.size > maxPayloadSize) maxPayloadSize = l.size
            }
        }
        val payloadOffset = alignTo(discSize, maxPayloadAlign)
        val align = maxOf(discSize, maxPayloadAlign)
        val size = alignTo(payloadOffset + maxPayloadSize, align)
        return VariantLayout(size = size, align = align, discriminantSize = discSize, payloadOffset = payloadOffset)
    }

    fun joinFlat(a: FlatType, b: FlatType): FlatType = when {
        a == b -> a
        (a == FlatType.I32 && b == FlatType.F32) || (a == FlatType.F32 && b == FlatType.I32) -> FlatType.I32
        else -> FlatType.I64
    }

    fun flattenVariantPayloads(casePayloads: List<ResolvedType?>): List<FlatType> {
        val payloadFlat = mutableListOf<FlatType>()
        for (payload in casePayloads) {
            if (payload == null) continue
            val flat = flatten(payload)
            for (i in flat.indices) {
                if (i < payloadFlat.size) {
                    payloadFlat[i] = joinFlat(payloadFlat[i], flat[i])
                } else {
                    payloadFlat.add(flat[i])
                }
            }
        }
        return payloadFlat
    }

    fun flatten(type: ResolvedType): List<FlatType> = when (val t = unwrapAlias(type)) {
        is ResolvedType.Primitive -> when (t.kind) {
            WitPrimitive.BOOL,
            WitPrimitive.U8,
            WitPrimitive.S8,
            WitPrimitive.U16,
            WitPrimitive.S16,
            WitPrimitive.U32,
            WitPrimitive.S32,
            WitPrimitive.CHAR,
            -> listOf(FlatType.I32)
            WitPrimitive.U64, WitPrimitive.S64 -> listOf(FlatType.I64)
            WitPrimitive.F32 -> listOf(FlatType.F32)
            WitPrimitive.F64 -> listOf(FlatType.F64)
            WitPrimitive.STRING -> listOf(FlatType.I32, FlatType.I32)
        }
        is ResolvedType.ListType -> listOf(FlatType.I32, FlatType.I32)
        is ResolvedType.OptionType -> listOf(FlatType.I32) + flatten(t.inner)
        is ResolvedType.ResultType -> listOf(FlatType.I32) + flattenVariantPayloads(listOf(t.ok, t.err))
        is ResolvedType.TupleType -> t.elements.flatMap(::flatten)
        is ResolvedType.Defined -> when (val d = t.def) {
            is ResolvedTypeDef.Alias -> flatten(d.target)
            is ResolvedTypeDef.Record -> d.fields.flatMap { flatten(it.type) }
            is ResolvedTypeDef.EnumDef -> listOf(FlatType.I32)
            is ResolvedTypeDef.FlagsDef -> List(flagsWordCount(d.flags.size)) { FlatType.I32 }
            is ResolvedTypeDef.Variant -> listOf(FlatType.I32) + flattenVariantPayloads(d.cases.map { it.payload })
        }
    }

    fun coreAbiFor(fn: ResolvedFunction, isImport: Boolean): CoreFunctionAbi {
        val flatParams = fn.params.flatMap { flatten(it.type) }
        val indirectParams = flatParams.size > MAX_FLAT_PARAMS
        val paramRecordLayout = if (indirectParams) {
            recordLayoutOf(fn.params.map { it.name to it.type })
        } else {
            null
        }
        val flatResults = fn.result?.let(::flatten).orEmpty()
        val indirectResult = flatResults.size > MAX_FLAT_RESULTS
        val resultLayout = fn.result?.let(::layoutOf)
        val coreParams = buildList {
            if (indirectParams) add(FlatType.I32) else addAll(flatParams)
            if (isImport && indirectResult) add(FlatType.I32)
        }
        val coreResult = when {
            fn.result == null -> null
            indirectResult -> if (isImport) null else FlatType.I32
            else -> flatResults.singleOrNull()
        }
        return CoreFunctionAbi(
            params = fn.params,
            result = fn.result,
            flatParams = flatParams,
            flatResults = flatResults,
            indirectParams = indirectParams,
            indirectResult = indirectResult,
            paramRecordLayout = paramRecordLayout,
            resultLayout = resultLayout,
            coreParams = coreParams,
            coreResult = coreResult,
            needsPostReturn = !isImport && indirectResult,
        )
    }
}
