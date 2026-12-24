package com.xalitoria.k2wasm.core

import java.io.File
import java.io.Serializable

/** Configuration for generating Kotlin/Wasm Canonical ABI bindings from a WIT world. */
public data class WitBindingsConfig(
    val packageName: String,
    val world: String? = null,
    val encoding: String = "utf8",
    val exportImpls: Map<String, String> = emptyMap(),
) : Serializable {
    init {
        validatePackageName(packageName)
        val normalized = ComponentPipeline.normalizeEncoding(encoding)
        require(normalized == "utf8" || normalized == "utf16") {
            "WIT Kotlin codegen supports 'utf8' and 'utf16' string encodings (got '$encoding')."
        }
        for ([exportName, implExpr] in exportImpls) {
            require(exportName.isNotBlank()) { "WIT export implementation key must not be blank." }
            require(implExpr.isNotBlank()) { "WIT export implementation expression for '$exportName' must not be blank." }
        }
    }

    internal val normalizedEncoding: String
        get() = ComponentPipeline.normalizeEncoding(encoding)

    internal companion object {
        private val PACKAGE_SEGMENT: Regex = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

        fun validatePackageName(pkg: String) {
            val trimmed = pkg.trim()
            require(trimmed.isNotEmpty()) { "WIT bindings packageName must not be blank." }
            val segments = trimmed.split('.')
            require(segments.all { PACKAGE_SEGMENT.matches(it) }) {
                "Invalid Kotlin packageName '$pkg' (expected dot-separated identifiers like 'com.example.bindings')."
            }
        }
    }
}

/** Generated Kotlin/Wasm Canonical ABI source files and expected core Wasm signatures. */
public data class WitBindingsResult(
    val worldName: String,
    val packageName: String,
    val files: Map<String, String>,
    val expectedImports: Map<String, String>,
    val expectedExports: Map<String, String>,
)

/**
 * Generates deterministic, warning-free Kotlin/Wasm (`wasmWasi`) Canonical ABI bindings for a WIT world.
 *
 * Generated files depend only on Kotlin's standard `kotlin.wasm` / `kotlin.wasm.unsafe` APIs
 * (zero external runtime dependency) and manage linear-memory ownership explicitly via
 * `withScopedMemoryAllocator` (for host calls) and `componentModelRealloc` + `cabi_post_*`
 * (for incoming parameters and outgoing export results).
 */
public object WitKotlinGenerator {
    private val KOTLIN_KEYWORDS: Set<String> = setOf(
        "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in",
        "interface", "is", "null", "object", "package", "return", "super", "this", "throw",
        "true", "try", "typealias", "typeof", "val", "var", "when", "while",
    )

    private val RESERVED_TYPE_NAMES: Set<String> = setOf(
        "WitResult", "WitOption", "CabiCleanup",
    )

    /** Generates all Kotlin source files in memory for [config]. */
    public fun generate(document: WitDocument, config: WitBindingsConfig): WitBindingsResult {
        val world = CanonicalAbiLayout.resolveWorld(document, config.world)
        val gen = Generator(world, config)
        return gen.generate()
    }

    /** Parses [witPath], generates bindings into [outputDirectory], and removes stale `.kt` files. */
    public fun generateToDirectory(
        witPath: File,
        config: WitBindingsConfig,
        outputDirectory: File,
    ): WitBindingsResult {
        val document = WitParser.parsePath(witPath)
        val result = generate(document, config)
        writeFilesDeterministically(result.files, outputDirectory)
        return result
    }

    private fun writeFilesDeterministically(files: Map<String, String>, outputDirectory: File) {
        val expectedFiles = LinkedHashSet<File>()
        for ([relPath, content] in files) {
            val target = File(outputDirectory, relPath)
            expectedFiles.add(target.canonicalFile)
            target.parentFile.mkdirs()
            if (!target.isFile || target.readText(Charsets.UTF_8) != content) {
                target.writeText(content, Charsets.UTF_8)
            }
        }
        if (outputDirectory.isDirectory) {
            val stale = outputDirectory.walkBottomUp()
                .filter { it.isFile && it.extension == "kt" && it.canonicalFile !in expectedFiles }
                .toList()
            for (file in stale) {
                file.delete()
            }
        }
    }

    private sealed interface AllocMode {
        data class Scoped(val allocatorVar: String) : AllocMode
        data class Tracked(val cleanupVar: String) : AllocMode
    }

    private class Generator(
        private val world: ResolvedWorld,
        private val config: WitBindingsConfig,
    ) {
        private val pkg: String = config.packageName.trim()
        private val pkgDir: String = pkg.replace('.', '/')
        private val typeNames: Map<TypeKey, String> = computeTypeNames(world.types)
        private val usedTupleArities: MutableSet<Int> = sortedSetOf()
        private var usesWitResult: Boolean = false
        private var usesWitOption: Boolean = false
        private var tmpCounter: Int = 0

        private val expectedImports = LinkedHashMap<String, String>()
        private val expectedExports = LinkedHashMap<String, String>()

        fun generate(): WitBindingsResult {
            validateExportImplKeys()
            scanHelperNeeds()

            val files = LinkedHashMap<String, String>()
            files["$pkgDir/Types.kt"] = emitTypesFile()
            files["$pkgDir/CabiRuntime.kt"] = emitCabiRuntimeFile()
            if (world.importedInterfaces.isNotEmpty() || world.importedFunctions.isNotEmpty()) {
                files["$pkgDir/Imports.kt"] = emitImportsFile()
            }
            if (world.exportedInterfaces.isNotEmpty() || world.exportedFunctions.isNotEmpty()) {
                files["$pkgDir/Exports.kt"] = emitExportsFile()
            }
            return WitBindingsResult(
                worldName = world.name,
                packageName = pkg,
                files = files,
                expectedImports = expectedImports.toMap(),
                expectedExports = expectedExports.toMap(),
            )
        }

        private fun validateExportImplKeys() {
            if (config.exportImpls.isEmpty()) return
            val validNames = buildSet {
                for (iface in world.exportedInterfaces) {
                    add(iface.name)
                    add(iface.qualifiedName)
                }
                for (fn in world.exportedFunctions) {
                    add(fn.name)
                }
            }
            for (key in config.exportImpls.keys) {
                require(key in validNames) {
                    "Unknown WIT export '$key' in exportImpls for world '${world.name}' " +
                        "(available exports: ${validNames.sorted().joinToString().ifEmpty { "none" }})."
                }
            }
        }

        private fun scanHelperNeeds() {
            fun visit(t: ResolvedType) {
                when (t) {
                    is ResolvedType.Primitive -> Unit
                    is ResolvedType.ListType -> visit(t.element)
                    is ResolvedType.OptionType -> {
                        if (isNestedOption(t)) usesWitOption = true
                        visit(t.inner)
                    }
                    is ResolvedType.ResultType -> {
                        usesWitResult = true
                        t.ok?.let(::visit)
                        t.err?.let(::visit)
                    }
                    is ResolvedType.TupleType -> {
                        if (t.elements.size == 1 || t.elements.size >= 4) {
                            usedTupleArities.add(t.elements.size)
                        }
                        t.elements.forEach(::visit)
                    }
                    is ResolvedType.Defined -> Unit
                }
            }
            for (def in world.types) {
                when (def) {
                    is ResolvedTypeDef.Alias -> visit(def.target)
                    is ResolvedTypeDef.Record -> def.fields.forEach { visit(it.type) }
                    is ResolvedTypeDef.Variant -> def.cases.forEach { it.payload?.let(::visit) }
                    is ResolvedTypeDef.EnumDef, is ResolvedTypeDef.FlagsDef -> Unit
                }
            }
            val allFuncs = world.importedInterfaces.flatMap { it.functions } +
                world.exportedInterfaces.flatMap { it.functions } +
                world.importedFunctions +
                world.exportedFunctions
            for (fn in allFuncs) {
                fn.params.forEach { visit(it.type) }
                fn.result?.let(::visit)
            }
        }

        private fun computeTypeNames(defs: List<ResolvedTypeDef>): Map<TypeKey, String> {
            val byBase = defs.groupBy { toPascalCase(it.key.typeName) }
            val result = LinkedHashMap<TypeKey, String>(defs.size)
            for (def in defs) {
                val base = toPascalCase(def.key.typeName)
                val collides = (byBase[base]?.size ?: 0) > 1 || base in RESERVED_TYPE_NAMES
                val chosen = if (collides) {
                    val scopePrefix = toPascalCase(def.key.scopeName.removePrefix("\$world:"))
                    "$scopePrefix$base"
                } else {
                    base
                }
                result[def.key] = chosen
            }
            return result
        }

        private fun nextTmp(prefix: String = "v"): String = "${prefix}${tmpCounter++}"

        private fun isNestedOption(t: ResolvedType.OptionType): Boolean =
            CanonicalAbiLayout.unwrapAlias(t.inner) is ResolvedType.OptionType

        private fun isByteList(t: ResolvedType): Boolean {
            val u = CanonicalAbiLayout.unwrapAlias(t)
            return u is ResolvedType.ListType &&
                CanonicalAbiLayout.unwrapAlias(u.element) == ResolvedType.Primitive(WitPrimitive.U8)
        }

        private fun isArrayKotlinType(t: ResolvedType): Boolean {
            val u = CanonicalAbiLayout.unwrapAlias(t)
            if (isByteList(u)) return true
            return u is ResolvedType.Defined && u.def is ResolvedTypeDef.FlagsDef && u.def.flags.size > 32
        }

        private fun kotlinType(type: ResolvedType, qualifyDefined: Boolean = false): String = when (type) {
            is ResolvedType.Primitive -> when (type.kind) {
                WitPrimitive.BOOL -> "Boolean"
                WitPrimitive.U8 -> "UByte"
                WitPrimitive.U16 -> "UShort"
                WitPrimitive.U32 -> "UInt"
                WitPrimitive.U64 -> "ULong"
                WitPrimitive.S8 -> "Byte"
                WitPrimitive.S16 -> "Short"
                WitPrimitive.S32 -> "Int"
                WitPrimitive.S64 -> "Long"
                WitPrimitive.F32 -> "Float"
                WitPrimitive.F64 -> "Double"
                WitPrimitive.CHAR -> "UInt"
                WitPrimitive.STRING -> "String"
            }
            is ResolvedType.ListType -> {
                if (CanonicalAbiLayout.unwrapAlias(type.element) == ResolvedType.Primitive(WitPrimitive.U8)) {
                    "ByteArray"
                } else {
                    "List<${kotlinType(type.element, qualifyDefined)}>"
                }
            }
            is ResolvedType.OptionType -> {
                if (isNestedOption(type)) {
                    val prefix = if (qualifyDefined) "$pkg." else ""
                    "${prefix}WitOption<${kotlinType(type.inner, qualifyDefined)}>"
                } else {
                    "${kotlinType(type.inner, qualifyDefined)}?"
                }
            }
            is ResolvedType.ResultType -> {
                val ok = type.ok?.let { kotlinType(it, qualifyDefined) } ?: "Unit"
                val err = type.err?.let { kotlinType(it, qualifyDefined) } ?: "Unit"
                val prefix = if (qualifyDefined) "$pkg." else ""
                "${prefix}WitResult<$ok, $err>"
            }
            is ResolvedType.TupleType -> when (type.elements.size) {
                2 -> "Pair<${kotlinType(type.elements[0], qualifyDefined)}, ${kotlinType(type.elements[1], qualifyDefined)}>"
                3 -> "Triple<${kotlinType(type.elements[0], qualifyDefined)}, ${kotlinType(type.elements[1], qualifyDefined)}, ${kotlinType(type.elements[2], qualifyDefined)}>"
                else -> {
                    val prefix = if (qualifyDefined) "$pkg." else ""
                    "${prefix}WitTuple${type.elements.size}<${type.elements.joinToString(", ") { kotlinType(it, qualifyDefined) }}>"
                }
            }
            is ResolvedType.Defined -> {
                val simple = typeNames.getValue(type.key)
                if (qualifyDefined) "$pkg.$simple" else simple
            }
        }

        private fun emitTypesFile(): String = buildString {
            appendLine("@file:Suppress(\"unused\", \"REDUNDANT_VISIBILITY_MODIFIER\")")
            appendLine()
            appendLine("package $pkg")
            appendLine()
            if (usesWitResult) {
                appendLine("/** Result type mapped from WIT `result<T, E>`. */")
                appendLine("public sealed interface WitResult<out T, out E> {")
                appendLine("    public data class Ok<out T>(public val value: T) : WitResult<T, Nothing>")
                appendLine("    public data class Err<out E>(public val error: E) : WitResult<Nothing, E>")
                appendLine("}")
                appendLine()
            }
            if (usesWitOption) {
                appendLine("/** Option wrapper emitted for nested WIT `option<option<T>>` types. */")
                appendLine("public sealed interface WitOption<out T> {")
                appendLine("    public data object None : WitOption<Nothing>")
                appendLine("    public data class Some<out T>(public val value: T) : WitOption<T>")
                appendLine("}")
                appendLine()
            }
            for (arity in usedTupleArities) {
                val typeParams = (0 until arity).joinToString(", ") { "T$it" }
                val props = (0 until arity).joinToString(", ") { "public val v$it: T$it" }
                appendLine("public data class WitTuple$arity<$typeParams>($props)")
                appendLine()
            }
            for (def in world.types) {
                val name = typeNames.getValue(def.key)
                emitKDoc(def.doc, "")
                when (def) {
                    is ResolvedTypeDef.Alias -> {
                        appendLine("public typealias $name = ${kotlinType(def.target)}")
                        appendLine()
                    }
                    is ResolvedTypeDef.Record -> {
                        appendLine("public data class $name(")
                        for (field in def.fields) {
                            emitKDoc(field.doc, "    ")
                            val prop = escapeKotlinIdent(toCamelCase(field.name))
                            appendLine("    public val $prop: ${kotlinType(field.type)},")
                        }
                        val hasArray = def.fields.any { isArrayKotlinType(it.type) }
                        if (!hasArray) {
                            appendLine(")")
                        } else {
                            appendLine(") {")
                            emitArrayDataClassMethods(name, def.fields.map { escapeKotlinIdent(toCamelCase(it.name)) to isArrayKotlinType(it.type) }, "    ")
                            appendLine("}")
                        }
                        appendLine()
                    }
                    is ResolvedTypeDef.EnumDef -> {
                        appendLine("public enum class $name {")
                        for (case in def.cases) {
                            emitKDoc(case.doc, "    ")
                            appendLine("    ${toPascalCase(case.name)},")
                        }
                        appendLine("}")
                        appendLine()
                    }
                    is ResolvedTypeDef.FlagsDef -> {
                        if (def.flags.size <= 32) {
                            appendLine("public value class $name(public val bits: UInt) {")
                            appendLine("    public operator fun plus(other: $name): $name = $name(bits or other.bits)")
                            appendLine("    public operator fun contains(flag: $name): Boolean = (bits and flag.bits) == flag.bits")
                            appendLine()
                            appendLine("    public companion object {")
                            appendLine("        public val NONE: $name = $name(0u)")
                            for ([idx, flag] in def.flags.withIndex()) {
                                emitKDoc(flag.doc, "        ")
                                appendLine("        public val ${toUpperSnakeCase(flag.name)}: $name = $name(1u shl $idx)")
                            }
                            appendLine("    }")
                            appendLine("}")
                        } else {
                            val words = CanonicalAbiLayout.flagsWordCount(def.flags.size)
                            appendLine("public data class $name(public val words: IntArray) {")
                            appendLine("    public fun has(bitIndex: Int): Boolean = ((words[bitIndex ushr 5] ushr (bitIndex and 31)) and 1) != 0")
                            appendLine()
                            emitArrayDataClassMethods(name, listOf("words" to true), "    ")
                            appendLine()
                            appendLine("    public companion object {")
                            appendLine("        public const val WORD_COUNT: Int = $words")
                            for ([idx, flag] in def.flags.withIndex()) {
                                emitKDoc(flag.doc, "        ")
                                appendLine("        public const val BIT_${toUpperSnakeCase(flag.name)}: Int = $idx")
                            }
                            appendLine("    }")
                            appendLine("}")
                        }
                        appendLine()
                    }
                    is ResolvedTypeDef.Variant -> {
                        appendLine("public sealed interface $name {")
                        for (case in def.cases) {
                            emitKDoc(case.doc, "    ")
                            val caseName = toPascalCase(case.name)
                            val payload = case.payload
                            if (payload == null) {
                                appendLine("    public data object $caseName : $name")
                            } else {
                                val kt = kotlinType(payload, qualifyDefined = true)
                                if (isArrayKotlinType(payload)) {
                                    appendLine("    public data class $caseName(public val value: $kt) : $name {")
                                    emitArrayDataClassMethods(caseName, listOf("value" to true), "        ")
                                    appendLine("    }")
                                } else {
                                    appendLine("    public data class $caseName(public val value: $kt) : $name")
                                }
                            }
                        }
                        appendLine("}")
                        appendLine()
                    }
                }
            }
        }

        private fun StringBuilder.emitArrayDataClassMethods(
            className: String,
            fields: List<Pair<String, Boolean>>,
            indent: String,
        ) {
            appendLine("${indent}override fun equals(other: Any?): Boolean {")
            appendLine("${indent}    if (this === other) return true")
            appendLine("${indent}    if (other !is $className) return false")
            for ([fieldName, isArray] in fields) {
                if (isArray) {
                    appendLine("${indent}    if (!$fieldName.contentEquals(other.$fieldName)) return false")
                } else {
                    appendLine("${indent}    if ($fieldName != other.$fieldName) return false")
                }
            }
            appendLine("${indent}    return true")
            appendLine("${indent}}")
            appendLine()
            appendLine("${indent}override fun hashCode(): Int {")
            appendLine("${indent}    var result = 1")
            for ([fieldName, isArray] in fields) {
                val h = if (isArray) "$fieldName.contentHashCode()" else "$fieldName.hashCode()"
                appendLine("${indent}    result = 31 * result + $h")
            }
            appendLine("${indent}    return result")
            appendLine("${indent}}")
        }

        private fun emitCabiRuntimeFile(): String {
            val isUtf16 = config.normalizedEncoding == "utf16"
            return buildString {
                appendLine("@file:OptIn(ExperimentalWasmInterop::class, UnsafeWasmMemoryApi::class, ComponentModelInternalApi::class)")
                appendLine("@file:Suppress(\"unused\", \"REDUNDANT_VISIBILITY_MODIFIER\")")
                appendLine()
                appendLine("package $pkg")
                appendLine()
                appendLine("import kotlin.wasm.ExperimentalWasmInterop")
                appendLine("import kotlin.wasm.unsafe.ComponentModelInternalApi")
                appendLine("import kotlin.wasm.unsafe.MemoryAllocator")
                appendLine("import kotlin.wasm.unsafe.Pointer")
                appendLine("import kotlin.wasm.unsafe.UnsafeWasmMemoryApi")
                appendLine("import kotlin.wasm.unsafe.componentModelRealloc")
                appendLine()
                appendLine("internal fun cabiAlloc(size: Int): Int {")
                appendLine("    if (size <= 0) return 0")
                appendLine("    return componentModelRealloc(originalPtr = 0, originalSize = 0, newSize = size)")
                appendLine("}")
                appendLine()
                appendLine("internal fun cabiFree(ptr: Int, size: Int) {")
                appendLine("    if (size > 0 && ptr != 0) {")
                appendLine("        val ignored = componentModelRealloc(originalPtr = ptr, originalSize = size, newSize = 0)")
                appendLine("    }")
                appendLine("}")
                appendLine()
                appendLine("internal class CabiCleanup {")
                appendLine("    private val slots: MutableList<Int> = ArrayList()")
                appendLine()
                appendLine("    fun alloc(size: Int): Int {")
                appendLine("        if (size <= 0) return 0")
                appendLine("        val ptr = cabiAlloc(size)")
                appendLine("        slots.add(ptr)")
                appendLine("        slots.add(size)")
                appendLine("        return ptr")
                appendLine("    }")
                appendLine()
                appendLine("    fun freeAll() {")
                appendLine("        var i = 0")
                appendLine("        while (i < slots.size) {")
                appendLine("            cabiFree(slots[i], slots[i + 1])")
                appendLine("            i += 2")
                appendLine("        }")
                appendLine("        slots.clear()")
                appendLine("    }")
                appendLine("}")
                appendLine()
                appendLine("internal fun cabiPackPtrLen(ptr: Int, len: Int): Long =")
                appendLine("    (ptr.toLong() and 0xFFFF_FFFFL) or (len.toLong() shl 32)")
                appendLine()
                appendLine("internal fun cabiUnpackPtr(packed: Long): Int = packed.toInt()")
                appendLine("internal fun cabiUnpackLen(packed: Long): Int = (packed ushr 32).toInt()")
                appendLine()
                appendLine("internal fun cabiLoadU8(base: Int, offset: Int): Int = (Pointer((base + offset).toUInt())).loadByte().toInt() and 0xFF")
                appendLine("internal fun cabiLoadS8(base: Int, offset: Int): Byte = (Pointer((base + offset).toUInt())).loadByte()")
                appendLine("internal fun cabiLoadU16(base: Int, offset: Int): Int = (Pointer((base + offset).toUInt())).loadShort().toInt() and 0xFFFF")
                appendLine("internal fun cabiLoadS16(base: Int, offset: Int): Short = (Pointer((base + offset).toUInt())).loadShort()")
                appendLine("internal fun cabiLoadI32(base: Int, offset: Int): Int = (Pointer((base + offset).toUInt())).loadInt()")
                appendLine("internal fun cabiLoadI64(base: Int, offset: Int): Long = (Pointer((base + offset).toUInt())).loadLong()")
                appendLine("internal fun cabiLoadF32(base: Int, offset: Int): Float = Float.fromBits(cabiLoadI32(base, offset))")
                appendLine("internal fun cabiLoadF64(base: Int, offset: Int): Double = Double.fromBits(cabiLoadI64(base, offset))")
                appendLine()
                appendLine("internal fun cabiStoreU8(base: Int, offset: Int, value: Int) { (Pointer((base + offset).toUInt())).storeByte(value.toByte()) }")
                appendLine("internal fun cabiStoreU16(base: Int, offset: Int, value: Int) { (Pointer((base + offset).toUInt())).storeShort(value.toShort()) }")
                appendLine("internal fun cabiStoreI32(base: Int, offset: Int, value: Int) { (Pointer((base + offset).toUInt())).storeInt(value) }")
                appendLine("internal fun cabiStoreI64(base: Int, offset: Int, value: Long) { (Pointer((base + offset).toUInt())).storeLong(value) }")
                appendLine("internal fun cabiStoreF32(base: Int, offset: Int, value: Float) { cabiStoreI32(base, offset, value.toRawBits()) }")
                appendLine("internal fun cabiStoreF64(base: Int, offset: Int, value: Double) { cabiStoreI64(base, offset, value.toRawBits()) }")
                appendLine()
                appendLine("internal fun cabiLowerBytesScoped(value: ByteArray, allocator: MemoryAllocator): Long {")
                appendLine("    val len = value.size")
                appendLine("    if (len == 0) return 0L")
                appendLine("    val ptr = allocator.allocate(len)")
                appendLine("    var i = 0")
                appendLine("    while (i < len) {")
                appendLine("        (ptr + i).storeByte(value[i])")
                appendLine("        i++")
                appendLine("    }")
                appendLine("    return cabiPackPtrLen(ptr.address.toInt(), len)")
                appendLine("}")
                appendLine()
                appendLine("internal fun cabiLowerBytesTracked(value: ByteArray, cleanup: CabiCleanup): Long {")
                appendLine("    val len = value.size")
                appendLine("    if (len == 0) return 0L")
                appendLine("    val addr = cleanup.alloc(len)")
                appendLine("    val ptr = Pointer(addr.toUInt())")
                appendLine("    var i = 0")
                appendLine("    while (i < len) {")
                appendLine("        (ptr + i).storeByte(value[i])")
                appendLine("        i++")
                appendLine("    }")
                appendLine("    return cabiPackPtrLen(addr, len)")
                appendLine("}")
                appendLine()
                appendLine("internal fun cabiLiftBytes(addr: Int, len: Int, freeOwned: Boolean): ByteArray {")
                appendLine("    if (len == 0) return ByteArray(0)")
                appendLine("    val out = ByteArray(len)")
                appendLine("    val ptr = Pointer(addr.toUInt())")
                appendLine("    var i = 0")
                appendLine("    while (i < len) {")
                appendLine("        out[i] = (ptr + i).loadByte()")
                appendLine("        i++")
                appendLine("    }")
                appendLine("    if (freeOwned) cabiFree(addr, len)")
                appendLine("    return out")
                appendLine("}")
                appendLine()
                if (!isUtf16) {
                    appendLine("internal fun cabiLowerStringScoped(value: String, allocator: MemoryAllocator): Long =")
                    appendLine("    cabiLowerBytesScoped(value.encodeToByteArray(), allocator)")
                    appendLine()
                    appendLine("internal fun cabiLowerStringTracked(value: String, cleanup: CabiCleanup): Long =")
                    appendLine("    cabiLowerBytesTracked(value.encodeToByteArray(), cleanup)")
                    appendLine()
                    appendLine("internal fun cabiLiftString(addr: Int, len: Int, freeOwned: Boolean): String {")
                    appendLine("    if (len == 0) return \"\"")
                    appendLine("    return cabiLiftBytes(addr, len, freeOwned).decodeToString()")
                    appendLine("}")
                } else {
                    appendLine("internal fun cabiLowerStringScoped(value: String, allocator: MemoryAllocator): Long {")
                    appendLine("    val len = value.length")
                    appendLine("    if (len == 0) return 0L")
                    appendLine("    val ptr = allocator.allocate(len * 2)")
                    appendLine("    var i = 0")
                    appendLine("    while (i < len) {")
                    appendLine("        (ptr + (i * 2)).storeShort(value[i].code.toShort())")
                    appendLine("        i++")
                    appendLine("    }")
                    appendLine("    return cabiPackPtrLen(ptr.address.toInt(), len)")
                    appendLine("}")
                    appendLine()
                    appendLine("internal fun cabiLowerStringTracked(value: String, cleanup: CabiCleanup): Long {")
                    appendLine("    val len = value.length")
                    appendLine("    if (len == 0) return 0L")
                    appendLine("    val addr = cleanup.alloc(len * 2)")
                    appendLine("    val ptr = Pointer(addr.toUInt())")
                    appendLine("    var i = 0")
                    appendLine("    while (i < len) {")
                    appendLine("        (ptr + (i * 2)).storeShort(value[i].code.toShort())")
                    appendLine("        i++")
                    appendLine("    }")
                    appendLine("    return cabiPackPtrLen(addr, len)")
                    appendLine("}")
                    appendLine()
                    appendLine("internal fun cabiLiftString(addr: Int, len: Int, freeOwned: Boolean): String {")
                    appendLine("    if (len == 0) return \"\"")
                    appendLine("    val chars = CharArray(len)")
                    appendLine("    val ptr = Pointer(addr.toUInt())")
                    appendLine("    var i = 0")
                    appendLine("    while (i < len) {")
                    appendLine("        chars[i] = Char((ptr + (i * 2)).loadShort().toInt() and 0xFFFF)")
                    appendLine("        i++")
                    appendLine("    }")
                    appendLine("    if (freeOwned) cabiFree(addr, len * 2)")
                    appendLine("    return chars.concatToString()")
                    appendLine("}")
                }
            }
        }

        private fun emitImportsFile(): String = buildString {
            appendLine("@file:OptIn(ExperimentalWasmInterop::class, UnsafeWasmMemoryApi::class)")
            appendLine("@file:Suppress(\"unused\", \"UNUSED_PARAMETER\", \"FunctionName\", \"LocalVariableName\", \"NAME_SHADOWING\", \"REDUNDANT_VISIBILITY_MODIFIER\", \"REDUNDANT_ELSE_IN_WHEN\")")
            appendLine()
            appendLine("package $pkg")
            appendLine()
            appendLine("import kotlin.wasm.ExperimentalWasmInterop")
            appendLine("import kotlin.wasm.WasmImport")
            appendLine("import kotlin.wasm.unsafe.UnsafeWasmMemoryApi")
            appendLine("import kotlin.wasm.unsafe.withScopedMemoryAllocator")
            appendLine()

            for (iface in world.importedInterfaces) {
                for (fn in iface.functions) {
                    emitExternalImportDecl(iface.qualifiedName, iface.name, fn)
                }
            }
            for (fn in world.importedFunctions) {
                emitExternalImportDecl("\$root", "root", fn)
            }

            for (iface in world.importedInterfaces) {
                emitKDoc(iface.doc, "")
                appendLine("public object ${toPascalCase(iface.name)} {")
                for (fn in iface.functions) {
                    emitImportWrapper(iface.name, fn, "    ")
                }
                appendLine("}")
                appendLine()
            }

            if (world.importedFunctions.isNotEmpty()) {
                val objName = "${toPascalCase(world.name)}Imports"
                appendLine("public object $objName {")
                for (fn in world.importedFunctions) {
                    emitImportWrapper("root", fn, "    ")
                }
                appendLine("}")
                appendLine()
            }
        }

        private fun StringBuilder.emitExternalImportDecl(moduleName: String, scopeSlug: String, fn: ResolvedFunction) {
            val abi = CanonicalAbiLayout.coreAbiFor(fn, isImport = true)
            val extName = externalImportFunName(scopeSlug, fn.name)
            val paramList = abi.coreParams.mapIndexed { i, ft -> "p$i: ${ft.kotlinType}" }.joinToString(", ")
            val retSuffix = abi.coreResult?.let { ": ${it.kotlinType}" } ?: ""
            expectedImports["$moduleName.${fn.name}"] = formatCoreSig(abi.coreParams, abi.coreResult)
            appendLine("@WasmImport(${kotlinStringLiteral(moduleName)}, ${kotlinStringLiteral(fn.name)})")
            appendLine("private external fun $extName($paramList)$retSuffix")
            appendLine()
        }

        private fun StringBuilder.emitImportWrapper(scopeSlug: String, fn: ResolvedFunction, indent: String) {
            val abi = CanonicalAbiLayout.coreAbiFor(fn, isImport = true)
            val extName = externalImportFunName(scopeSlug, fn.name)
            val fnName = escapeKotlinIdent(toCamelCase(fn.name))
            val paramsDecl = fn.params.joinToString(", ") { p ->
                "${escapeKotlinIdent(toCamelCase(p.name))}: ${kotlinType(p.type)}"
            }
            val retType = fn.result?.let { ": ${kotlinType(it)}" } ?: ""
            emitKDoc(fn.doc, indent)
            appendLine("${indent}public fun $fnName($paramsDecl)$retType {")
            val bodyIndent = "$indent    "
            val needsScoped = abi.indirectParams || abi.indirectResult || fn.params.any { mayAllocateOnLower(it.type) }
            val innerIndent = if (needsScoped) "$bodyIndent    " else bodyIndent
            val allocVar = nextTmp("alloc")
            if (needsScoped) {
                val scopedPrefix = if (fn.result == null) "" else "return "
                appendLine("${bodyIndent}${scopedPrefix}withScopedMemoryAllocator { $allocVar ->")
            }
            val allocMode = AllocMode.Scoped(allocVar)

            val callArgs = mutableListOf<String>()
            if (abi.indirectParams) {
                val recLayout = abi.paramRecordLayout!!
                val paramPtr = nextTmp("paramPtr")
                appendLine("${innerIndent}val $paramPtr = $allocVar.allocate(${recLayout.size}).address.toInt()")
                for (field in recLayout.fields) {
                    val paramVar = escapeKotlinIdent(toCamelCase(field.name))
                    emitLowerToMemory(paramVar, field.type, paramPtr, field.offset, allocMode, innerIndent)
                }
                callArgs.add(paramPtr)
            } else {
                for (param in fn.params) {
                    val paramVar = escapeKotlinIdent(toCamelCase(param.name))
                    callArgs.addAll(emitLowerToFlat(paramVar, param.type, allocMode, innerIndent))
                }
            }

            val retPtrVar = if (abi.indirectResult) {
                val rp = nextTmp("retPtr")
                val retSize = abi.resultLayout!!.size.coerceAtLeast(1)
                appendLine("${innerIndent}val $rp = $allocVar.allocate($retSize).address.toInt()")
                callArgs.add(rp)
                rp
            } else {
                null
            }

            val callExpr = "$extName(${callArgs.joinToString(", ")})"
            val resultType = fn.result
            val returnPrefix = if (needsScoped) "" else "return "
            when {
                resultType == null -> {
                    appendLine("${innerIndent}$callExpr")
                }
                abi.indirectResult -> {
                    appendLine("${innerIndent}$callExpr")
                    val lifted = emitLiftFromMemory(resultType, retPtrVar!!, 0, freeOwned = true, innerIndent)
                    appendLine("${innerIndent}$returnPrefix$lifted")
                }
                abi.coreResult != null -> {
                    val rawVar = nextTmp("raw")
                    appendLine("${innerIndent}val $rawVar = $callExpr")
                    val lifted = emitLiftFromFlat(resultType, listOf(rawVar), freeOwned = true, innerIndent)
                    appendLine("${innerIndent}$returnPrefix$lifted")
                }
                else -> {
                    appendLine("${innerIndent}$callExpr")
                    val lifted = emitLiftFromFlat(resultType, emptyList(), freeOwned = true, innerIndent)
                    appendLine("${innerIndent}$returnPrefix$lifted")
                }
            }

            if (needsScoped) {
                appendLine("${bodyIndent}}")
            }
            appendLine("${indent}}")
            appendLine()
        }

        private fun emitExportsFile(): String = buildString {
            appendLine("@file:OptIn(ExperimentalWasmInterop::class, UnsafeWasmMemoryApi::class)")
            appendLine("@file:Suppress(\"unused\", \"UNUSED_PARAMETER\", \"FunctionName\", \"LocalVariableName\", \"NAME_SHADOWING\", \"REDUNDANT_VISIBILITY_MODIFIER\", \"REDUNDANT_ELSE_IN_WHEN\")")
            appendLine()
            appendLine("package $pkg")
            appendLine()
            appendLine("import kotlin.wasm.ExperimentalWasmInterop")
            appendLine("import kotlin.wasm.WasmExport")
            appendLine("import kotlin.wasm.unsafe.UnsafeWasmMemoryApi")
            appendLine()

            for (iface in world.exportedInterfaces) {
                emitKDoc(iface.doc, "")
                appendLine("public interface ${toPascalCase(iface.name)} {")
                for (fn in iface.functions) {
                    val fnName = escapeKotlinIdent(toCamelCase(fn.name))
                    val paramsDecl = fn.params.joinToString(", ") { p ->
                        "${escapeKotlinIdent(toCamelCase(p.name))}: ${kotlinType(p.type)}"
                    }
                    val retType = fn.result?.let { ": ${kotlinType(it)}" } ?: ""
                    emitKDoc(fn.doc, "    ")
                    appendLine("    public fun $fnName($paramsDecl)$retType")
                }
                appendLine("}")
                appendLine()
            }

            val registryName = "${toPascalCase(world.name)}Exports"
            appendLine("/** Registration and dispatch holder for exports of WIT world `${world.name}`. */")
            appendLine("public object $registryName {")
            for (iface in world.exportedInterfaces) {
                val ifaceType = toPascalCase(iface.name)
                val prop = escapeKotlinIdent(toCamelCase(iface.name))
                val implExpr = config.exportImpls[iface.name] ?: config.exportImpls[iface.qualifiedName]
                if (implExpr != null) {
                    appendLine("    private var _$prop: $ifaceType? = null")
                    appendLine("    internal fun resolve$ifaceType(): $ifaceType {")
                    appendLine("        _$prop?.let { return it }")
                    appendLine("        val created: $ifaceType = $implExpr")
                    appendLine("        _$prop = created")
                    appendLine("        return created")
                    appendLine("    }")
                } else {
                    appendLine("    public var $prop: $ifaceType? = null")
                    appendLine("    internal fun resolve$ifaceType(): $ifaceType = $prop ?: error(\"WIT export '${iface.name}' is not registered on $registryName.\")")
                }
            }
            for (fn in world.exportedFunctions) {
                val prop = escapeKotlinIdent(toCamelCase(fn.name))
                val fnType = "(${fn.params.joinToString(", ") { kotlinType(it.type) }}) -> ${fn.result?.let(::kotlinType) ?: "Unit"}"
                val implExpr = config.exportImpls[fn.name]
                if (implExpr != null) {
                    appendLine("    private var _$prop: ($fnType)? = null")
                    appendLine("    internal fun resolveFn_${toPascalCase(fn.name)}(): $fnType {")
                    appendLine("        _$prop?.let { return it }")
                    appendLine("        val created: $fnType = $implExpr")
                    appendLine("        _$prop = created")
                    appendLine("        return created")
                    appendLine("    }")
                } else {
                    appendLine("    public var $prop: ($fnType)? = null")
                    appendLine("    internal fun resolveFn_${toPascalCase(fn.name)}(): $fnType = $prop ?: error(\"WIT export function '${fn.name}' is not registered on $registryName.\")")
                }
            }
            appendLine("}")
            appendLine()

            for (iface in world.exportedInterfaces) {
                for (fn in iface.functions) {
                    val exportName = "${iface.qualifiedName}#${fn.name}"
                    val fnSlug = "${sanitizeSlug(iface.name)}_${sanitizeSlug(fn.name)}"
                    val callTarget = "$registryName.resolve${toPascalCase(iface.name)}().${escapeKotlinIdent(toCamelCase(fn.name))}"
                    emitExportBridge(exportName, fnSlug, callTarget, fn)
                }
            }
            for (fn in world.exportedFunctions) {
                val exportName = fn.name
                val fnSlug = "root_${sanitizeSlug(fn.name)}"
                val callTarget = "$registryName.resolveFn_${toPascalCase(fn.name)}().invoke"
                emitExportBridge(exportName, fnSlug, callTarget, fn)
            }
        }

        private fun StringBuilder.emitExportBridge(
            exportName: String,
            fnSlug: String,
            callTarget: String,
            fn: ResolvedFunction,
        ) {
            val abi = CanonicalAbiLayout.coreAbiFor(fn, isImport = false)
            val paramDecl = abi.coreParams.mapIndexed { i, ft -> "p$i: ${ft.kotlinType}" }.joinToString(", ")
            val retSuffix = abi.coreResult?.let { ": ${it.kotlinType}" } ?: ""
            expectedExports[exportName] = formatCoreSig(abi.coreParams, abi.coreResult)

            val cleanupField = "cabiPostCleanup_$fnSlug"
            if (abi.needsPostReturn) {
                appendLine("private var $cleanupField: CabiCleanup? = null")
                appendLine()
            }

            appendLine("@WasmExport(${kotlinStringLiteral(exportName)})")
            appendLine("internal fun cabiExport_$fnSlug($paramDecl)$retSuffix {")
            val indent = "    "
            val liftedArgs = mutableListOf<String>()
            if (abi.indirectParams) {
                val recLayout = abi.paramRecordLayout!!
                appendLine("${indent}val argPtr = p0")
                for (field in recLayout.fields) {
                    val v = emitLiftFromMemory(field.type, "argPtr", field.offset, freeOwned = true, indent)
                    liftedArgs.add(v)
                }
                appendLine("${indent}cabiFree(argPtr, ${recLayout.size})")
            } else {
                var slotIdx = 0
                for (param in fn.params) {
                    val count = CanonicalAbiLayout.flatten(param.type).size
                    val slice = (slotIdx until slotIdx + count).map { "p$it" }
                    slotIdx += count
                    val v = emitLiftFromFlat(param.type, slice, freeOwned = true, indent)
                    liftedArgs.add(v)
                }
            }

            val invokeExpr = "$callTarget(${liftedArgs.joinToString(", ")})"
            val resultType = fn.result
            when {
                resultType == null -> {
                    appendLine("${indent}$invokeExpr")
                }
                abi.indirectResult -> {
                    val resVar = nextTmp("res")
                    val cleanupVar = nextTmp("cleanup")
                    val retPtrVar = nextTmp("retPtr")
                    val retSize = abi.resultLayout!!.size.coerceAtLeast(1)
                    appendLine("${indent}val $resVar = $invokeExpr")
                    appendLine("${indent}val $cleanupVar = CabiCleanup()")
                    appendLine("${indent}$cleanupField = $cleanupVar")
                    appendLine("${indent}try {")
                    appendLine("${indent}    val $retPtrVar = $cleanupVar.alloc($retSize)")
                    emitLowerToMemory(resVar, resultType, retPtrVar, 0, AllocMode.Tracked(cleanupVar), "$indent    ")
                    appendLine("${indent}    return $retPtrVar")
                    appendLine("${indent}} catch (t: Throwable) {")
                    appendLine("${indent}    $cleanupVar.freeAll()")
                    appendLine("${indent}    $cleanupField = null")
                    appendLine("${indent}    throw t")
                    appendLine("${indent}}")
                }
                abi.coreResult != null -> {
                    val resVar = nextTmp("res")
                    appendLine("${indent}val $resVar = $invokeExpr")
                    // Single-flat results never allocate linear memory.
                    val flat = emitLowerToFlat(resVar, resultType, AllocMode.Tracked("unused"), indent)
                    appendLine("${indent}return ${flat.single()}")
                }
                else -> {
                    appendLine("${indent}$invokeExpr")
                }
            }
            appendLine("}")
            appendLine()

            if (abi.needsPostReturn) {
                val postExportName = "cabi_post_$exportName"
                expectedExports[postExportName] = "(i32) -> ()"
                appendLine("@WasmExport(${kotlinStringLiteral(postExportName)})")
                appendLine("internal fun cabiPost_$fnSlug(retPtr: Int) {")
                appendLine("    $cleanupField?.freeAll()")
                appendLine("    $cleanupField = null")
                appendLine("}")
                appendLine()
            }
        }

        private fun mayAllocateOnLower(type: ResolvedType): Boolean = when (val u = CanonicalAbiLayout.unwrapAlias(type)) {
            is ResolvedType.Primitive -> u.kind == WitPrimitive.STRING
            is ResolvedType.ListType -> true
            is ResolvedType.OptionType -> mayAllocateOnLower(u.inner)
            is ResolvedType.ResultType -> (u.ok != null && mayAllocateOnLower(u.ok)) || (u.err != null && mayAllocateOnLower(u.err))
            is ResolvedType.TupleType -> u.elements.any(::mayAllocateOnLower)
            is ResolvedType.Defined -> when (val d = u.def) {
                is ResolvedTypeDef.Alias -> mayAllocateOnLower(d.target)
                is ResolvedTypeDef.Record -> d.fields.any { mayAllocateOnLower(it.type) }
                is ResolvedTypeDef.Variant -> d.cases.any { it.payload != null && mayAllocateOnLower(it.payload) }
                is ResolvedTypeDef.EnumDef, is ResolvedTypeDef.FlagsDef -> false
            }
        }

        private fun StringBuilder.emitLowerToMemory(
            expr: String,
            type: ResolvedType,
            basePtr: String,
            offset: Int,
            allocMode: AllocMode,
            indent: String,
        ) {
            when (val u = CanonicalAbiLayout.unwrapAlias(type)) {
                is ResolvedType.Primitive -> when (u.kind) {
                    WitPrimitive.BOOL -> appendLine("${indent}cabiStoreU8($basePtr, $offset, if ($expr) 1 else 0)")
                    WitPrimitive.U8 -> appendLine("${indent}cabiStoreU8($basePtr, $offset, $expr.toInt())")
                    WitPrimitive.S8 -> appendLine("${indent}cabiStoreU8($basePtr, $offset, $expr.toInt())")
                    WitPrimitive.U16 -> appendLine("${indent}cabiStoreU16($basePtr, $offset, $expr.toInt())")
                    WitPrimitive.S16 -> appendLine("${indent}cabiStoreU16($basePtr, $offset, $expr.toInt())")
                    WitPrimitive.U32, WitPrimitive.CHAR -> appendLine("${indent}cabiStoreI32($basePtr, $offset, $expr.toInt())")
                    WitPrimitive.S32 -> appendLine("${indent}cabiStoreI32($basePtr, $offset, $expr)")
                    WitPrimitive.U64 -> appendLine("${indent}cabiStoreI64($basePtr, $offset, $expr.toLong())")
                    WitPrimitive.S64 -> appendLine("${indent}cabiStoreI64($basePtr, $offset, $expr)")
                    WitPrimitive.F32 -> appendLine("${indent}cabiStoreF32($basePtr, $offset, $expr)")
                    WitPrimitive.F64 -> appendLine("${indent}cabiStoreF64($basePtr, $offset, $expr)")
                    WitPrimitive.STRING -> {
                        val packed = nextTmp("str")
                        val call = when (allocMode) {
                            is AllocMode.Scoped -> "cabiLowerStringScoped($expr, ${allocMode.allocatorVar})"
                            is AllocMode.Tracked -> "cabiLowerStringTracked($expr, ${allocMode.cleanupVar})"
                        }
                        appendLine("${indent}val $packed = $call")
                        appendLine("${indent}cabiStoreI32($basePtr, $offset, cabiUnpackPtr($packed))")
                        appendLine("${indent}cabiStoreI32($basePtr, ${offset + 4}, cabiUnpackLen($packed))")
                    }
                }
                is ResolvedType.ListType -> {
                    val [ptrExpr, lenExpr] = emitLowerList(expr, u.element, allocMode, indent)
                    appendLine("${indent}cabiStoreI32($basePtr, $offset, $ptrExpr)")
                    appendLine("${indent}cabiStoreI32($basePtr, ${offset + 4}, $lenExpr)")
                }
                is ResolvedType.OptionType -> {
                    val vl = CanonicalAbiLayout.variantLayoutOf(listOf(null, u.inner))
                    val v = nextTmp("opt")
                    appendLine("${indent}val $v = $expr")
                    if (!isNestedOption(u)) {
                        appendLine("${indent}if ($v == null) {")
                        appendLine("${indent}    cabiStoreU8($basePtr, $offset, 0)")
                        appendLine("${indent}} else {")
                        appendLine("${indent}    cabiStoreU8($basePtr, $offset, 1)")
                        emitLowerToMemory(v, u.inner, basePtr, offset + vl.payloadOffset, allocMode, "$indent    ")
                        appendLine("${indent}}")
                    } else {
                        appendLine("${indent}when ($v) {")
                        appendLine("${indent}    is WitOption.None -> cabiStoreU8($basePtr, $offset, 0)")
                        appendLine("${indent}    is WitOption.Some -> {")
                        appendLine("${indent}        cabiStoreU8($basePtr, $offset, 1)")
                        emitLowerToMemory("$v.value", u.inner, basePtr, offset + vl.payloadOffset, allocMode, "$indent        ")
                        appendLine("${indent}    }")
                        appendLine("${indent}}")
                    }
                }
                is ResolvedType.ResultType -> {
                    val vl = CanonicalAbiLayout.variantLayoutOf(listOf(u.ok, u.err))
                    val v = nextTmp("res")
                    appendLine("${indent}when (val $v = $expr) {")
                    appendLine("${indent}    is WitResult.Ok -> {")
                    appendLine("${indent}        cabiStoreU8($basePtr, $offset, 0)")
                    if (u.ok != null) {
                        emitLowerToMemory("$v.value", u.ok, basePtr, offset + vl.payloadOffset, allocMode, "$indent        ")
                    }
                    appendLine("${indent}    }")
                    appendLine("${indent}    is WitResult.Err -> {")
                    appendLine("${indent}        cabiStoreU8($basePtr, $offset, 1)")
                    if (u.err != null) {
                        emitLowerToMemory("$v.error", u.err, basePtr, offset + vl.payloadOffset, allocMode, "$indent        ")
                    }
                    appendLine("${indent}    }")
                    appendLine("${indent}}")
                }
                is ResolvedType.TupleType -> {
                    val rl = CanonicalAbiLayout.recordLayoutOf(u.elements.mapIndexed { i, e -> "v$i" to e })
                    val v = nextTmp("tup")
                    appendLine("${indent}val $v = $expr")
                    for ([idx, field] in rl.fields.withIndex()) {
                        val prop = tupleElementAccessor(v, u.elements.size, idx)
                        emitLowerToMemory(prop, field.type, basePtr, offset + field.offset, allocMode, indent)
                    }
                }
                is ResolvedType.Defined -> when (val d = u.def) {
                    is ResolvedTypeDef.Alias -> emitLowerToMemory(expr, d.target, basePtr, offset, allocMode, indent)
                    is ResolvedTypeDef.Record -> {
                        val rl = CanonicalAbiLayout.recordLayoutOf(d.fields.map { it.name to it.type })
                        val v = nextTmp("rec")
                        appendLine("${indent}val $v = $expr")
                        for (field in rl.fields) {
                            val prop = "$v.${escapeKotlinIdent(toCamelCase(field.name))}"
                            emitLowerToMemory(prop, field.type, basePtr, offset + field.offset, allocMode, indent)
                        }
                    }
                    is ResolvedTypeDef.EnumDef -> {
                        emitStoreDiscriminant(basePtr, offset, CanonicalAbiLayout.discriminantSize(d.cases.size), "$expr.ordinal", indent)
                    }
                    is ResolvedTypeDef.FlagsDef -> {
                        val layout = CanonicalAbiLayout.flagsLayout(d.flags.size)
                        if (d.flags.size <= 32) {
                            when (layout.size) {
                                0 -> Unit
                                1 -> appendLine("${indent}cabiStoreU8($basePtr, $offset, $expr.bits.toInt())")
                                2 -> appendLine("${indent}cabiStoreU16($basePtr, $offset, $expr.bits.toInt())")
                                else -> appendLine("${indent}cabiStoreI32($basePtr, $offset, $expr.bits.toInt())")
                            }
                        } else {
                            val words = CanonicalAbiLayout.flagsWordCount(d.flags.size)
                            val v = nextTmp("flg")
                            appendLine("${indent}val $v = $expr.words")
                            for (w in 0 until words) {
                                appendLine("${indent}cabiStoreI32($basePtr, ${offset + w * 4}, if ($w < $v.size) $v[$w] else 0)")
                            }
                        }
                    }
                    is ResolvedTypeDef.Variant -> {
                        val vl = CanonicalAbiLayout.variantLayoutOf(d.cases.map { it.payload })
                        val typeName = typeNames.getValue(d.key)
                        val v = nextTmp("var")
                        appendLine("${indent}when (val $v = $expr) {")
                        for ([idx, case] in d.cases.withIndex()) {
                            val caseName = "$typeName.${toPascalCase(case.name)}"
                            appendLine("${indent}    is $caseName -> {")
                            emitStoreDiscriminant(basePtr, offset, vl.discriminantSize, "$idx", "$indent        ")
                            if (case.payload != null) {
                                emitLowerToMemory("$v.value", case.payload, basePtr, offset + vl.payloadOffset, allocMode, "$indent        ")
                            }
                            appendLine("${indent}    }")
                        }
                        appendLine("${indent}}")
                    }
                }
            }
        }

        private fun StringBuilder.emitLowerList(
            expr: String,
            elementType: ResolvedType,
            allocMode: AllocMode,
            indent: String,
        ): Pair<String, String> {
            if (CanonicalAbiLayout.unwrapAlias(elementType) == ResolvedType.Primitive(WitPrimitive.U8)) {
                val packed = nextTmp("bytes")
                val call = when (allocMode) {
                    is AllocMode.Scoped -> "cabiLowerBytesScoped($expr, ${allocMode.allocatorVar})"
                    is AllocMode.Tracked -> "cabiLowerBytesTracked($expr, ${allocMode.cleanupVar})"
                }
                appendLine("${indent}val $packed = $call")
                val ptrVar = nextTmp("bptr")
                val lenVar = nextTmp("blen")
                appendLine("${indent}val $ptrVar = cabiUnpackPtr($packed)")
                appendLine("${indent}val $lenVar = cabiUnpackLen($packed)")
                return ptrVar to lenVar
            }
            val listVar = nextTmp("list")
            val lenVar = nextTmp("len")
            val ptrVar = nextTmp("lptr")
            val elemSize = CanonicalAbiLayout.layoutOf(elementType).size
            appendLine("${indent}val $listVar = $expr")
            appendLine("${indent}val $lenVar = $listVar.size")
            if (elemSize == 0) {
                appendLine("${indent}val $ptrVar = 0")
            } else {
                val allocExpr = when (allocMode) {
                    is AllocMode.Scoped -> "${allocMode.allocatorVar}.allocate($lenVar * $elemSize).address.toInt()"
                    is AllocMode.Tracked -> "${allocMode.cleanupVar}.alloc($lenVar * $elemSize)"
                }
                appendLine("${indent}val $ptrVar = if ($lenVar == 0) 0 else $allocExpr")
                val idxVar = nextTmp("i")
                val baseVar = nextTmp("ebase")
                appendLine("${indent}var $idxVar = 0")
                appendLine("${indent}while ($idxVar < $lenVar) {")
                appendLine("${indent}    val $baseVar = $ptrVar + ($idxVar * $elemSize)")
                emitLowerToMemory("$listVar[$idxVar]", elementType, baseVar, 0, allocMode, "$indent    ")
                appendLine("${indent}    $idxVar++")
                appendLine("${indent}}")
            }
            return ptrVar to lenVar
        }

        private fun StringBuilder.emitLiftFromMemory(
            type: ResolvedType,
            basePtr: String,
            offset: Int,
            freeOwned: Boolean,
            indent: String,
        ): String = when (val u = CanonicalAbiLayout.unwrapAlias(type)) {
            is ResolvedType.Primitive -> when (u.kind) {
                WitPrimitive.BOOL -> "(cabiLoadU8($basePtr, $offset) != 0)"
                WitPrimitive.U8 -> "cabiLoadU8($basePtr, $offset).toUByte()"
                WitPrimitive.S8 -> "cabiLoadS8($basePtr, $offset)"
                WitPrimitive.U16 -> "cabiLoadU16($basePtr, $offset).toUShort()"
                WitPrimitive.S16 -> "cabiLoadS16($basePtr, $offset)"
                WitPrimitive.U32, WitPrimitive.CHAR -> "cabiLoadI32($basePtr, $offset).toUInt()"
                WitPrimitive.S32 -> "cabiLoadI32($basePtr, $offset)"
                WitPrimitive.U64 -> "cabiLoadI64($basePtr, $offset).toULong()"
                WitPrimitive.S64 -> "cabiLoadI64($basePtr, $offset)"
                WitPrimitive.F32 -> "cabiLoadF32($basePtr, $offset)"
                WitPrimitive.F64 -> "cabiLoadF64($basePtr, $offset)"
                WitPrimitive.STRING -> {
                    val v = nextTmp("str")
                    appendLine("${indent}val $v = cabiLiftString(cabiLoadI32($basePtr, $offset), cabiLoadI32($basePtr, ${offset + 4}), $freeOwned)")
                    v
                }
            }
            is ResolvedType.ListType -> {
                val p = nextTmp("lptr")
                val l = nextTmp("llen")
                appendLine("${indent}val $p = cabiLoadI32($basePtr, $offset)")
                appendLine("${indent}val $l = cabiLoadI32($basePtr, ${offset + 4})")
                emitLiftList(u.element, p, l, freeOwned, indent)
            }
            is ResolvedType.OptionType -> {
                val vl = CanonicalAbiLayout.variantLayoutOf(listOf(null, u.inner))
                val disc = nextTmp("odisc")
                val out = nextTmp("opt")
                appendLine("${indent}val $disc = cabiLoadU8($basePtr, $offset)")
                appendLine("${indent}val $out: ${kotlinType(u)} = when ($disc) {")
                if (!isNestedOption(u)) {
                    appendLine("${indent}    0 -> null")
                    appendLine("${indent}    1 -> {")
                    val inner = emitLiftFromMemory(u.inner, basePtr, offset + vl.payloadOffset, freeOwned, "$indent        ")
                    appendLine("${indent}        $inner")
                    appendLine("${indent}    }")
                } else {
                    appendLine("${indent}    0 -> WitOption.None")
                    appendLine("${indent}    1 -> {")
                    val inner = emitLiftFromMemory(u.inner, basePtr, offset + vl.payloadOffset, freeOwned, "$indent        ")
                    appendLine("${indent}        WitOption.Some($inner)")
                    appendLine("${indent}    }")
                }
                appendLine("${indent}    else -> error(\"Invalid option discriminant \$$disc\")")
                appendLine("${indent}}")
                out
            }
            is ResolvedType.ResultType -> {
                val vl = CanonicalAbiLayout.variantLayoutOf(listOf(u.ok, u.err))
                val disc = nextTmp("rdisc")
                val out = nextTmp("res")
                appendLine("${indent}val $disc = cabiLoadU8($basePtr, $offset)")
                appendLine("${indent}val $out: ${kotlinType(u)} = when ($disc) {")
                appendLine("${indent}    0 -> {")
                val okExpr = if (u.ok != null) {
                    emitLiftFromMemory(u.ok, basePtr, offset + vl.payloadOffset, freeOwned, "$indent        ")
                } else {
                    "Unit"
                }
                appendLine("${indent}        WitResult.Ok($okExpr)")
                appendLine("${indent}    }")
                appendLine("${indent}    1 -> {")
                val errExpr = if (u.err != null) {
                    emitLiftFromMemory(u.err, basePtr, offset + vl.payloadOffset, freeOwned, "$indent        ")
                } else {
                    "Unit"
                }
                appendLine("${indent}        WitResult.Err($errExpr)")
                appendLine("${indent}    }")
                appendLine("${indent}    else -> error(\"Invalid result discriminant \$$disc\")")
                appendLine("${indent}}")
                out
            }
            is ResolvedType.TupleType -> {
                val rl = CanonicalAbiLayout.recordLayoutOf(u.elements.mapIndexed { i, e -> "v$i" to e })
                val parts = rl.fields.map { f -> emitLiftFromMemory(f.type, basePtr, offset + f.offset, freeOwned, indent) }
                val out = nextTmp("tup")
                val ctor = tupleConstructor(u.elements.size, parts)
                appendLine("${indent}val $out = $ctor")
                out
            }
            is ResolvedType.Defined -> when (val d = u.def) {
                is ResolvedTypeDef.Alias -> emitLiftFromMemory(d.target, basePtr, offset, freeOwned, indent)
                is ResolvedTypeDef.Record -> {
                    val rl = CanonicalAbiLayout.recordLayoutOf(d.fields.map { it.name to it.type })
                    val typeName = typeNames.getValue(d.key)
                    val fieldExprs = rl.fields.map { f ->
                        escapeKotlinIdent(toCamelCase(f.name)) to emitLiftFromMemory(f.type, basePtr, offset + f.offset, freeOwned, indent)
                    }
                    val out = nextTmp("rec")
                    appendLine("${indent}val $out = $typeName(${fieldExprs.joinToString(", ") { [n, e] -> "$n = $e" }})")
                    out
                }
                is ResolvedTypeDef.EnumDef -> {
                    val typeName = typeNames.getValue(d.key)
                    val disc = nextTmp("edisc")
                    val loadExpr = loadDiscriminantExpr(basePtr, offset, CanonicalAbiLayout.discriminantSize(d.cases.size))
                    appendLine("${indent}val $disc = $loadExpr")
                    "$typeName.entries.getOrElse($disc) { error(\"Invalid enum discriminant \$$disc for $typeName\") }"
                }
                is ResolvedTypeDef.FlagsDef -> {
                    val typeName = typeNames.getValue(d.key)
                    val layout = CanonicalAbiLayout.flagsLayout(d.flags.size)
                    if (d.flags.size <= 32) {
                        val raw = when (layout.size) {
                            0 -> "0"
                            1 -> "cabiLoadU8($basePtr, $offset)"
                            2 -> "cabiLoadU16($basePtr, $offset)"
                            else -> "cabiLoadI32($basePtr, $offset)"
                        }
                        "$typeName($raw.toUInt())"
                    } else {
                        val words = CanonicalAbiLayout.flagsWordCount(d.flags.size)
                        val out = nextTmp("flg")
                        appendLine("${indent}val $out = $typeName(IntArray($words) { w -> cabiLoadI32($basePtr, $offset + (w * 4)) })")
                        out
                    }
                }
                is ResolvedTypeDef.Variant -> {
                    val vl = CanonicalAbiLayout.variantLayoutOf(d.cases.map { it.payload })
                    val typeName = typeNames.getValue(d.key)
                    val disc = nextTmp("vdisc")
                    val out = nextTmp("var")
                    appendLine("${indent}val $disc = ${loadDiscriminantExpr(basePtr, offset, vl.discriminantSize)}")
                    appendLine("${indent}val $out: $typeName = when ($disc) {")
                    for ([idx, case] in d.cases.withIndex()) {
                        val caseName = "$typeName.${toPascalCase(case.name)}"
                        if (case.payload == null) {
                            appendLine("${indent}    $idx -> $caseName")
                        } else {
                            appendLine("${indent}    $idx -> {")
                            val pVal = emitLiftFromMemory(case.payload, basePtr, offset + vl.payloadOffset, freeOwned, "$indent        ")
                            appendLine("${indent}        $caseName($pVal)")
                            appendLine("${indent}    }")
                        }
                    }
                    appendLine("${indent}    else -> error(\"Invalid variant discriminant \$$disc for $typeName\")")
                    appendLine("${indent}}")
                    out
                }
            }
        }

        private fun StringBuilder.emitLiftList(
            elementType: ResolvedType,
            ptrVar: String,
            lenVar: String,
            freeOwned: Boolean,
            indent: String,
        ): String {
            if (CanonicalAbiLayout.unwrapAlias(elementType) == ResolvedType.Primitive(WitPrimitive.U8)) {
                val out = nextTmp("bytes")
                appendLine("${indent}val $out = cabiLiftBytes($ptrVar, $lenVar, $freeOwned)")
                return out
            }
            val out = nextTmp("list")
            val elemSize = CanonicalAbiLayout.layoutOf(elementType).size
            val elemKotlin = kotlinType(elementType)
            val idx = nextTmp("i")
            val baseVar = nextTmp("ebase")
            appendLine("${indent}val $out = ArrayList<$elemKotlin>($lenVar)")
            appendLine("${indent}var $idx = 0")
            appendLine("${indent}while ($idx < $lenVar) {")
            appendLine("${indent}    val $baseVar = $ptrVar + ($idx * $elemSize)")
            val item = emitLiftFromMemory(elementType, baseVar, 0, freeOwned, "$indent    ")
            appendLine("${indent}    $out.add($item)")
            appendLine("${indent}    $idx++")
            appendLine("${indent}}")
            if (freeOwned && elemSize > 0) {
                appendLine("${indent}if ($lenVar > 0) cabiFree($ptrVar, $lenVar * $elemSize)")
            }
            return out
        }

        private fun StringBuilder.emitLowerToFlat(
            expr: String,
            type: ResolvedType,
            allocMode: AllocMode,
            indent: String,
        ): List<String> = when (val u = CanonicalAbiLayout.unwrapAlias(type)) {
            is ResolvedType.Primitive -> when (u.kind) {
                WitPrimitive.BOOL -> listOf("(if ($expr) 1 else 0)")
                WitPrimitive.U8, WitPrimitive.S8, WitPrimitive.U16, WitPrimitive.S16, WitPrimitive.U32, WitPrimitive.CHAR -> listOf("$expr.toInt()")
                WitPrimitive.S32 -> listOf(expr)
                WitPrimitive.U64 -> listOf("$expr.toLong()")
                WitPrimitive.S64 -> listOf(expr)
                WitPrimitive.F32 -> listOf(expr)
                WitPrimitive.F64 -> listOf(expr)
                WitPrimitive.STRING -> {
                    val packed = nextTmp("str")
                    val call = when (allocMode) {
                        is AllocMode.Scoped -> "cabiLowerStringScoped($expr, ${allocMode.allocatorVar})"
                        is AllocMode.Tracked -> "cabiLowerStringTracked($expr, ${allocMode.cleanupVar})"
                    }
                    appendLine("${indent}val $packed = $call")
                    listOf("cabiUnpackPtr($packed)", "cabiUnpackLen($packed)")
                }
            }
            is ResolvedType.ListType -> {
                val [ptrVar, lenVar] = emitLowerList(expr, u.element, allocMode, indent)
                listOf(ptrVar, lenVar)
            }
            is ResolvedType.OptionType -> {
                val payloadFlat = CanonicalAbiLayout.flatten(u.inner)
                val discVar = nextTmp("fdisc")
                val slotVars = payloadFlat.map { ft -> nextTmp("fslot") to ft }
                appendLine("${indent}val $discVar: Int")
                for ([sv, ft] in slotVars) {
                    appendLine("${indent}var $sv: ${ft.kotlinType} = ${ft.zeroLiteral}")
                }
                val v = nextTmp("opt")
                appendLine("${indent}val $v = $expr")
                if (!isNestedOption(u)) {
                    appendLine("${indent}if ($v == null) {")
                    appendLine("${indent}    $discVar = 0")
                    appendLine("${indent}} else {")
                    appendLine("${indent}    $discVar = 1")
                    val innerFlat = emitLowerToFlat(v, u.inner, allocMode, "$indent    ")
                    for (i in innerFlat.indices) {
                        appendLine("${indent}    ${slotVars[i].first} = ${innerFlat[i]}")
                    }
                    appendLine("${indent}}")
                } else {
                    appendLine("${indent}when ($v) {")
                    appendLine("${indent}    is WitOption.None -> $discVar = 0")
                    appendLine("${indent}    is WitOption.Some -> {")
                    appendLine("${indent}        $discVar = 1")
                    val innerFlat = emitLowerToFlat("$v.value", u.inner, allocMode, "$indent        ")
                    for (i in innerFlat.indices) {
                        appendLine("${indent}        ${slotVars[i].first} = ${innerFlat[i]}")
                    }
                    appendLine("${indent}    }")
                    appendLine("${indent}}")
                }
                listOf(discVar) + slotVars.map { it.first }
            }
            is ResolvedType.ResultType -> {
                val joined = CanonicalAbiLayout.flattenVariantPayloads(listOf(u.ok, u.err))
                val discVar = nextTmp("fdisc")
                val slotVars = joined.map { ft -> nextTmp("fslot") to ft }
                appendLine("${indent}val $discVar: Int")
                for ([sv, ft] in slotVars) {
                    appendLine("${indent}var $sv: ${ft.kotlinType} = ${ft.zeroLiteral}")
                }
                val v = nextTmp("res")
                appendLine("${indent}when (val $v = $expr) {")
                appendLine("${indent}    is WitResult.Ok -> {")
                appendLine("${indent}        $discVar = 0")
                if (u.ok != null) {
                    val okTypes = CanonicalAbiLayout.flatten(u.ok)
                    val okVals = emitLowerToFlat("$v.value", u.ok, allocMode, "$indent        ")
                    for (i in okVals.indices) {
                        val coerced = coerceFlatOut(okVals[i], okTypes[i], joined[i])
                        appendLine("${indent}        ${slotVars[i].first} = $coerced")
                    }
                }
                appendLine("${indent}    }")
                appendLine("${indent}    is WitResult.Err -> {")
                appendLine("${indent}        $discVar = 1")
                if (u.err != null) {
                    val errTypes = CanonicalAbiLayout.flatten(u.err)
                    val errVals = emitLowerToFlat("$v.error", u.err, allocMode, "$indent        ")
                    for (i in errVals.indices) {
                        val coerced = coerceFlatOut(errVals[i], errTypes[i], joined[i])
                        appendLine("${indent}        ${slotVars[i].first} = $coerced")
                    }
                }
                appendLine("${indent}    }")
                appendLine("${indent}}")
                listOf(discVar) + slotVars.map { it.first }
            }
            is ResolvedType.TupleType -> {
                val v = nextTmp("tup")
                appendLine("${indent}val $v = $expr")
                u.elements.flatMapIndexed { idx, elemType ->
                    emitLowerToFlat(tupleElementAccessor(v, u.elements.size, idx), elemType, allocMode, indent)
                }
            }
            is ResolvedType.Defined -> when (val d = u.def) {
                is ResolvedTypeDef.Alias -> emitLowerToFlat(expr, d.target, allocMode, indent)
                is ResolvedTypeDef.Record -> {
                    val v = nextTmp("rec")
                    appendLine("${indent}val $v = $expr")
                    d.fields.flatMap { f ->
                        emitLowerToFlat("$v.${escapeKotlinIdent(toCamelCase(f.name))}", f.type, allocMode, indent)
                    }
                }
                is ResolvedTypeDef.EnumDef -> listOf("$expr.ordinal")
                is ResolvedTypeDef.FlagsDef -> {
                    if (d.flags.size <= 32) {
                        if (d.flags.isEmpty()) emptyList() else listOf("$expr.bits.toInt()")
                    } else {
                        val words = CanonicalAbiLayout.flagsWordCount(d.flags.size)
                        val v = nextTmp("flg")
                        appendLine("${indent}val $v = $expr.words")
                        (0 until words).map { w -> "(if ($w < $v.size) $v[$w] else 0)" }
                    }
                }
                is ResolvedTypeDef.Variant -> {
                    val joined = CanonicalAbiLayout.flattenVariantPayloads(d.cases.map { it.payload })
                    val typeName = typeNames.getValue(d.key)
                    val discVar = nextTmp("fdisc")
                    val slotVars = joined.map { ft -> nextTmp("fslot") to ft }
                    appendLine("${indent}val $discVar: Int")
                    for ([sv, ft] in slotVars) {
                        appendLine("${indent}var $sv: ${ft.kotlinType} = ${ft.zeroLiteral}")
                    }
                    val v = nextTmp("var")
                    appendLine("${indent}when (val $v = $expr) {")
                    for ([idx, case] in d.cases.withIndex()) {
                        val caseName = "$typeName.${toPascalCase(case.name)}"
                        appendLine("${indent}    is $caseName -> {")
                        appendLine("${indent}        $discVar = $idx")
                        if (case.payload != null) {
                            val caseTypes = CanonicalAbiLayout.flatten(case.payload)
                            val caseVals = emitLowerToFlat("$v.value", case.payload, allocMode, "$indent        ")
                            for (i in caseVals.indices) {
                                val coerced = coerceFlatOut(caseVals[i], caseTypes[i], joined[i])
                                appendLine("${indent}        ${slotVars[i].first} = $coerced")
                            }
                        }
                        appendLine("${indent}    }")
                    }
                    appendLine("${indent}}")
                    listOf(discVar) + slotVars.map { it.first }
                }
            }
        }

        private fun StringBuilder.emitLiftFromFlat(
            type: ResolvedType,
            flatVars: List<String>,
            freeOwned: Boolean,
            indent: String,
        ): String = when (val u = CanonicalAbiLayout.unwrapAlias(type)) {
            is ResolvedType.Primitive -> when (u.kind) {
                WitPrimitive.BOOL -> "(${flatVars[0]} != 0)"
                WitPrimitive.U8 -> "${flatVars[0]}.toUByte()"
                WitPrimitive.S8 -> "${flatVars[0]}.toByte()"
                WitPrimitive.U16 -> "${flatVars[0]}.toUShort()"
                WitPrimitive.S16 -> "${flatVars[0]}.toShort()"
                WitPrimitive.U32, WitPrimitive.CHAR -> "${flatVars[0]}.toUInt()"
                WitPrimitive.S32 -> flatVars[0]
                WitPrimitive.U64 -> "${flatVars[0]}.toULong()"
                WitPrimitive.S64 -> flatVars[0]
                WitPrimitive.F32 -> flatVars[0]
                WitPrimitive.F64 -> flatVars[0]
                WitPrimitive.STRING -> {
                    val v = nextTmp("str")
                    appendLine("${indent}val $v = cabiLiftString(${flatVars[0]}, ${flatVars[1]}, $freeOwned)")
                    v
                }
            }
            is ResolvedType.ListType -> emitLiftList(u.element, flatVars[0], flatVars[1], freeOwned, indent)
            is ResolvedType.OptionType -> {
                val disc = flatVars[0]
                val payloadVars = flatVars.drop(1)
                val out = nextTmp("opt")
                appendLine("${indent}val $out: ${kotlinType(u)} = when ($disc) {")
                if (!isNestedOption(u)) {
                    appendLine("${indent}    0 -> null")
                    appendLine("${indent}    1 -> {")
                    val inner = emitLiftFromFlat(u.inner, payloadVars, freeOwned, "$indent        ")
                    appendLine("${indent}        $inner")
                    appendLine("${indent}    }")
                } else {
                    appendLine("${indent}    0 -> WitOption.None")
                    appendLine("${indent}    1 -> {")
                    val inner = emitLiftFromFlat(u.inner, payloadVars, freeOwned, "$indent        ")
                    appendLine("${indent}        WitOption.Some($inner)")
                    appendLine("${indent}    }")
                }
                appendLine("${indent}    else -> error(\"Invalid option discriminant \$$disc\")")
                appendLine("${indent}}")
                out
            }
            is ResolvedType.ResultType -> {
                val joined = CanonicalAbiLayout.flattenVariantPayloads(listOf(u.ok, u.err))
                val disc = flatVars[0]
                val payloadVars = flatVars.drop(1)
                val out = nextTmp("res")
                appendLine("${indent}val $out: ${kotlinType(u)} = when ($disc) {")
                appendLine("${indent}    0 -> {")
                val okExpr = if (u.ok != null) {
                    val okTypes = CanonicalAbiLayout.flatten(u.ok)
                    val coerced = okTypes.mapIndexed { i, target -> coerceFlatIn(payloadVars[i], joined[i], target) }
                    emitLiftFromFlat(u.ok, coerced, freeOwned, "$indent        ")
                } else {
                    "Unit"
                }
                appendLine("${indent}        WitResult.Ok($okExpr)")
                appendLine("${indent}    }")
                appendLine("${indent}    1 -> {")
                val errExpr = if (u.err != null) {
                    val errTypes = CanonicalAbiLayout.flatten(u.err)
                    val coerced = errTypes.mapIndexed { i, target -> coerceFlatIn(payloadVars[i], joined[i], target) }
                    emitLiftFromFlat(u.err, coerced, freeOwned, "$indent        ")
                } else {
                    "Unit"
                }
                appendLine("${indent}        WitResult.Err($errExpr)")
                appendLine("${indent}    }")
                appendLine("${indent}    else -> error(\"Invalid result discriminant \$$disc\")")
                appendLine("${indent}}")
                out
            }
            is ResolvedType.TupleType -> {
                var offset = 0
                val parts = u.elements.map { elem ->
                    val count = CanonicalAbiLayout.flatten(elem).size
                    val slice = flatVars.subList(offset, offset + count)
                    offset += count
                    emitLiftFromFlat(elem, slice, freeOwned, indent)
                }
                val out = nextTmp("tup")
                appendLine("${indent}val $out = ${tupleConstructor(u.elements.size, parts)}")
                out
            }
            is ResolvedType.Defined -> when (val d = u.def) {
                is ResolvedTypeDef.Alias -> emitLiftFromFlat(d.target, flatVars, freeOwned, indent)
                is ResolvedTypeDef.Record -> {
                    val typeName = typeNames.getValue(d.key)
                    var offset = 0
                    val args = d.fields.map { f ->
                        val count = CanonicalAbiLayout.flatten(f.type).size
                        val slice = flatVars.subList(offset, offset + count)
                        offset += count
                        escapeKotlinIdent(toCamelCase(f.name)) to emitLiftFromFlat(f.type, slice, freeOwned, indent)
                    }
                    val out = nextTmp("rec")
                    appendLine("${indent}val $out = $typeName(${args.joinToString(", ") { [n, e] -> "$n = $e" }})")
                    out
                }
                is ResolvedTypeDef.EnumDef -> {
                    val typeName = typeNames.getValue(d.key)
                    val disc = flatVars[0]
                    "$typeName.entries.getOrElse($disc) { error(\"Invalid enum discriminant \$$disc for $typeName\") }"
                }
                is ResolvedTypeDef.FlagsDef -> {
                    val typeName = typeNames.getValue(d.key)
                    if (d.flags.size <= 32) {
                        val raw = flatVars.firstOrNull() ?: "0"
                        "$typeName($raw.toUInt())"
                    } else {
                        "$typeName(intArrayOf(${flatVars.joinToString(", ")}))"
                    }
                }
                is ResolvedTypeDef.Variant -> {
                    val joined = CanonicalAbiLayout.flattenVariantPayloads(d.cases.map { it.payload })
                    val typeName = typeNames.getValue(d.key)
                    val disc = flatVars[0]
                    val payloadVars = flatVars.drop(1)
                    val out = nextTmp("var")
                    appendLine("${indent}val $out: $typeName = when ($disc) {")
                    for ([idx, case] in d.cases.withIndex()) {
                        val caseName = "$typeName.${toPascalCase(case.name)}"
                        if (case.payload == null) {
                            appendLine("${indent}    $idx -> $caseName")
                        } else {
                            appendLine("${indent}    $idx -> {")
                            val caseTypes = CanonicalAbiLayout.flatten(case.payload)
                            val coerced = caseTypes.mapIndexed { i, target -> coerceFlatIn(payloadVars[i], joined[i], target) }
                            val pVal = emitLiftFromFlat(case.payload, coerced, freeOwned, "$indent        ")
                            appendLine("${indent}        $caseName($pVal)")
                            appendLine("${indent}    }")
                        }
                    }
                    appendLine("${indent}    else -> error(\"Invalid variant discriminant \$$disc for $typeName\")")
                    appendLine("${indent}}")
                    out
                }
            }
        }

        private fun coerceFlatOut(expr: String, from: FlatType, to: FlatType): String = when {
            from == to -> expr
            from == FlatType.I32 && to == FlatType.I64 -> "($expr.toLong() and 0xFFFF_FFFFL)"
            from == FlatType.F32 && to == FlatType.I32 -> "$expr.toRawBits()"
            from == FlatType.F32 && to == FlatType.I64 -> "($expr.toRawBits().toLong() and 0xFFFF_FFFFL)"
            from == FlatType.F64 && to == FlatType.I64 -> "$expr.toRawBits()"
            else -> throw IllegalStateException("Impossible Canonical ABI flat join coercion: $from -> $to")
        }

        private fun coerceFlatIn(expr: String, from: FlatType, to: FlatType): String = when {
            from == to -> expr
            from == FlatType.I64 && to == FlatType.I32 -> "$expr.toInt()"
            from == FlatType.I32 && to == FlatType.F32 -> "Float.fromBits($expr)"
            from == FlatType.I64 && to == FlatType.F32 -> "Float.fromBits($expr.toInt())"
            from == FlatType.I64 && to == FlatType.F64 -> "Double.fromBits($expr)"
            else -> throw IllegalStateException("Impossible Canonical ABI flat lift coercion: $from -> $to")
        }

        private fun StringBuilder.emitStoreDiscriminant(
            basePtr: String,
            offset: Int,
            discSize: Int,
            valueExpr: String,
            indent: String,
        ) {
            when (discSize) {
                1 -> appendLine("${indent}cabiStoreU8($basePtr, $offset, $valueExpr)")
                2 -> appendLine("${indent}cabiStoreU16($basePtr, $offset, $valueExpr)")
                else -> appendLine("${indent}cabiStoreI32($basePtr, $offset, $valueExpr)")
            }
        }

        private fun loadDiscriminantExpr(basePtr: String, offset: Int, discSize: Int): String = when (discSize) {
            1 -> "cabiLoadU8($basePtr, $offset)"
            2 -> "cabiLoadU16($basePtr, $offset)"
            else -> "cabiLoadI32($basePtr, $offset)"
        }

        private fun tupleElementAccessor(target: String, arity: Int, index: Int): String = when (arity) {
            2 -> if (index == 0) "$target.first" else "$target.second"
            3 -> when (index) {
                0 -> "$target.first"
                1 -> "$target.second"
                else -> "$target.third"
            }
            else -> "$target.v$index"
        }

        private fun tupleConstructor(arity: Int, parts: List<String>): String = when (arity) {
            2 -> "Pair(${parts[0]}, ${parts[1]})"
            3 -> "Triple(${parts[0]}, ${parts[1]}, ${parts[2]})"
            else -> "WitTuple$arity(${parts.joinToString(", ")})"
        }

        private fun StringBuilder.emitKDoc(doc: String?, indent: String) {
            if (doc.isNullOrBlank()) return
            val lines = doc.lines().map { it.replace("*/", "* /") }
            if (lines.size == 1) {
                appendLine("$indent/** ${lines.single().trim()} */")
            } else {
                appendLine("$indent/**")
                for (line in lines) {
                    val trimmed = line.trimEnd()
                    if (trimmed.isEmpty()) appendLine("$indent *") else appendLine("$indent * $trimmed")
                }
                appendLine("$indent */")
            }
        }

        private fun externalImportFunName(scopeSlug: String, fnName: String): String =
            "cabiImport_${sanitizeSlug(scopeSlug)}_${sanitizeSlug(fnName)}"

        private fun formatCoreSig(params: List<FlatType>, result: FlatType?): String {
            val p = params.joinToString(", ") { it.name.lowercase() }
            val r = result?.name?.lowercase() ?: "()"
            return "($p) -> $r"
        }

        private fun toPascalCase(witIdent: String): String =
            witIdent.split('-', '_').filter { it.isNotEmpty() }.joinToString("") { part ->
                part.replaceFirstChar { it.uppercaseChar() }
            }

        private fun toCamelCase(witIdent: String): String {
            val pascal = toPascalCase(witIdent)
            return pascal.replaceFirstChar { it.lowercaseChar() }
        }

        private fun toUpperSnakeCase(witIdent: String): String =
            witIdent.replace('-', '_').uppercase()

        private fun sanitizeSlug(name: String): String =
            buildString(name.length) {
                for (c in name) {
                    append(if (c.isLetterOrDigit()) c else '_')
                }
            }

        private fun escapeKotlinIdent(name: String): String =
            if (name in KOTLIN_KEYWORDS) "`$name`" else name

        private fun kotlinStringLiteral(value: String): String = buildString(value.length + 2) {
            append('"')
            for (c in value) {
                when (c) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '$' -> append("\\$")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(c)
                }
            }
            append('"')
        }
    }
}
