package com.xalitoria.k2wasm.core

import java.io.File

/** Parsed WIT package identifier (`namespace:name` or `namespace:name@version`). */
public data class WitPackageName(
    val namespace: String,
    val name: String,
    val version: String? = null,
) {
    init {
        require(namespace.isNotBlank()) { "WIT package namespace must not be blank." }
        require(name.isNotBlank()) { "WIT package name must not be blank." }
        if (version != null) {
            require(version.isNotBlank()) { "WIT package version must not be blank when present." }
        }
    }

    /** Canonical WIT package string (e.g. `audesign:addon@0.5.0`). */
    public val formatted: String
        get() = if (version != null) "$namespace:$name@$version" else "$namespace:$name"

    /** Formats an interface belonging to this package (e.g. `audesign:addon/host@0.5.0`). */
    public fun formatInterface(interfaceName: String): String =
        if (version != null) "$namespace:$name/$interfaceName@$version" else "$namespace:$name/$interfaceName"
}

/** Built-in WIT scalar and string types. */
public enum class WitPrimitive(public val witName: String) {
    BOOL("bool"),
    U8("u8"),
    U16("u16"),
    U32("u32"),
    U64("u64"),
    S8("s8"),
    S16("s16"),
    S32("s32"),
    S64("s64"),
    F32("f32"),
    F64("f64"),
    CHAR("char"),
    STRING("string"),
    ;

    internal companion object {
        private val BY_NAME: Map<String, WitPrimitive> = entries.associateBy { it.witName }

        fun find(name: String): WitPrimitive? = BY_NAME[name]
    }
}

/** Type expression inside a WIT definition. */
public sealed interface WitType {
    public data class Primitive(val kind: WitPrimitive) : WitType
    public data class ListType(val element: WitType) : WitType
    public data class OptionType(val inner: WitType) : WitType
    public data class ResultType(val ok: WitType?, val err: WitType?) : WitType
    public data class TupleType(val elements: List<WitType>) : WitType {
        init {
            require(elements.isNotEmpty()) { "WIT tuple must have at least one element." }
        }
    }

    public data class Named(val name: String) : WitType {
        init {
            require(name.isNotBlank()) { "WIT type reference name must not be blank." }
        }
    }
}

/** Record field definition. */
public data class WitField(
    val name: String,
    val type: WitType,
    val doc: String? = null,
)

/** Enum case definition. */
public data class WitEnumCase(
    val name: String,
    val doc: String? = null,
)

/** Flags member definition. */
public data class WitFlag(
    val name: String,
    val doc: String? = null,
)

/** Variant case definition. */
public data class WitVariantCase(
    val name: String,
    val payload: WitType? = null,
    val doc: String? = null,
)

/** Named type definition inside an interface or world. */
public sealed interface WitTypeDef {
    public val name: String
    public val doc: String?

    public data class Alias(
        override val name: String,
        val target: WitType,
        override val doc: String? = null,
    ) : WitTypeDef

    public data class Record(
        override val name: String,
        val fields: List<WitField>,
        override val doc: String? = null,
    ) : WitTypeDef {
        init {
            require(fields.isNotEmpty()) { "WIT record '$name' must have at least one field." }
        }
    }

    public data class EnumDef(
        override val name: String,
        val cases: List<WitEnumCase>,
        override val doc: String? = null,
    ) : WitTypeDef {
        init {
            require(cases.isNotEmpty()) { "WIT enum '$name' must have at least one case." }
        }
    }

    public data class FlagsDef(
        override val name: String,
        val flags: List<WitFlag>,
        override val doc: String? = null,
    ) : WitTypeDef {
        init {
            require(flags.isNotEmpty()) { "WIT flags '$name' must have at least one flag." }
        }
    }

    public data class Variant(
        override val name: String,
        val cases: List<WitVariantCase>,
        override val doc: String? = null,
    ) : WitTypeDef {
        init {
            require(cases.isNotEmpty()) { "WIT variant '$name' must have at least one case." }
        }
    }
}

/** Function parameter. */
public data class WitParam(
    val name: String,
    val type: WitType,
)

/** WIT function signature. */
public data class WitFunction(
    val name: String,
    val params: List<WitParam>,
    val result: WitType?,
    val doc: String? = null,
)

/** Single imported symbol in a WIT `use` statement. */
public data class WitUseItem(
    val name: String,
    val alias: String? = null,
) {
    /** Effective local name introduced in the importing scope. */
    public val localName: String
        get() = alias ?: name
}

/** WIT `use source.{item1, item2 as alias};` directive. */
public data class WitUse(
    val sourceInterface: String,
    val items: List<WitUseItem>,
)

/** WIT `interface` declaration. */
public data class WitInterface(
    val name: String,
    val packageName: WitPackageName?,
    val uses: List<WitUse>,
    val types: List<WitTypeDef>,
    val functions: List<WitFunction>,
    val doc: String? = null,
) {
    /** Canonical Component Model interface identifier used in core import/export names. */
    public val qualifiedName: String
        get() = packageName?.formatInterface(name) ?: name
}

/** Import or export entry inside a WIT `world`. */
public sealed interface WitWorldItem {
    public data class InterfaceRef(val name: String, val doc: String? = null) : WitWorldItem
    public data class InlineInterface(val witInterface: WitInterface) : WitWorldItem
    public data class FunctionItem(val function: WitFunction) : WitWorldItem
}

/** WIT `world` declaration. */
public data class WitWorld(
    val name: String,
    val packageName: WitPackageName?,
    val uses: List<WitUse>,
    val types: List<WitTypeDef>,
    val imports: List<WitWorldItem>,
    val exports: List<WitWorldItem>,
    val includes: List<String>,
    val doc: String? = null,
)

/** Parsed WIT package combining one `.wit` file or a directory of `.wit` files. */
public data class WitDocument(
    val packageName: WitPackageName?,
    val interfaces: List<WitInterface>,
    val worlds: List<WitWorld>,
) {
    public fun findInterface(name: String): WitInterface? =
        interfaces.firstOrNull { it.name == name || it.qualifiedName == name }

    public fun findWorld(name: String?): WitWorld {
        val trimmed = name?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed != null) {
            return worlds.firstOrNull { it.name == trimmed }
                ?: throw IllegalArgumentException(
                    "WIT world '$trimmed' not found (available: ${worlds.joinToString { it.name }.ifEmpty { "none" }}).",
                )
        }
        return when (worlds.size) {
            0 -> throw IllegalArgumentException("WIT document declares no worlds.")
            1 -> worlds.single()
            else -> throw IllegalArgumentException(
                "WIT document declares multiple worlds (${worlds.joinToString { it.name }}); specify `world` explicitly.",
            )
        }
    }
}

/**
 * Pure-Kotlin, fail-closed parser for WebAssembly Interface Types (`.wit`) files and directories.
 *
 * Supports packages, interfaces, worlds, `use`, `include`, `type`, `record`, `enum`, `flags`,
 * `variant`, `option`, `result`, `tuple`, `list`, primitives, and `///` doc comments.
 * Rejects unsupported constructs (such as `resource`, `borrow`, `own`, `future`, `stream`, `async`)
 * with actionable diagnostics rather than emitting incomplete bindings.
 */
public object WitParser {
    private const val MAX_SOURCE_BYTES: Int = 4 * 1024 * 1024
    private const val MAX_TYPE_DEPTH: Int = 64

    /** Parses a single WIT source string. */
    public fun parse(source: String, sourceName: String = "<input>"): WitDocument {
        val byteLen = source.encodeToByteArray().size
        require(byteLen <= MAX_SOURCE_BYTES) {
            "WIT source '$sourceName' exceeds maximum size of $MAX_SOURCE_BYTES bytes ($byteLen bytes)."
        }
        val tokens = Lexer(source, sourceName).tokenize()
        return Parser(tokens, sourceName).parseDocument()
    }

    /** Parses either a single `.wit` file or all top-level `.wit` files in a directory. */
    public fun parsePath(path: File): WitDocument {
        require(path.exists()) { "WIT path does not exist: ${path.absolutePath}" }
        if (path.isFile) {
            require(path.length() <= MAX_SOURCE_BYTES) {
                "WIT file '${path.name}' exceeds maximum size of $MAX_SOURCE_BYTES bytes (${path.length()} bytes)."
            }
            return parse(path.readText(Charsets.UTF_8), path.name)
        }
        val files = path.listFiles()
            ?.filter { it.isFile && it.extension.equals("wit", ignoreCase = true) }
            ?.sortedBy { it.name }
            .orEmpty()
        require(files.isNotEmpty()) {
            "WIT directory '${path.absolutePath}' contains no '.wit' files."
        }
        var packageName: WitPackageName? = null
        val interfaces = mutableListOf<WitInterface>()
        val worlds = mutableListOf<WitWorld>()
        val seenInterfaces = mutableSetOf<String>()
        val seenWorlds = mutableSetOf<String>()
        for (file in files) {
            require(file.length() <= MAX_SOURCE_BYTES) {
                "WIT file '${file.name}' exceeds maximum size of $MAX_SOURCE_BYTES bytes (${file.length()} bytes)."
            }
            val doc = parse(file.readText(Charsets.UTF_8), file.name)
            if (doc.packageName != null) {
                if (packageName == null) {
                    packageName = doc.packageName
                } else if (packageName != doc.packageName) {
                    throw IllegalArgumentException(
                        "WIT directory '${path.name}' mixes packages '${packageName.formatted}' and '${doc.packageName.formatted}' (${file.name}).",
                    )
                }
            }
            for (iface in doc.interfaces) {
                if (!seenInterfaces.add(iface.name)) {
                    throw IllegalArgumentException("Duplicate WIT interface '${iface.name}' in '${file.name}'.")
                }
                interfaces.add(iface)
            }
            for (world in doc.worlds) {
                if (!seenWorlds.add(world.name)) {
                    throw IllegalArgumentException("Duplicate WIT world '${world.name}' in '${file.name}'.")
                }
                worlds.add(world)
            }
        }
        val resolvedInterfaces = interfaces.map { if (it.packageName == null) it.copy(packageName = packageName) else it }
        val resolvedWorlds = worlds.map { if (it.packageName == null) it.copy(packageName = packageName) else it }
        return WitDocument(packageName = packageName, interfaces = resolvedInterfaces, worlds = resolvedWorlds)
    }

    private enum class TokenKind {
        IDENT,
        DOC,
        LBRACE,
        RBRACE,
        LPAREN,
        RPAREN,
        LANGLE,
        RANGLE,
        COLON,
        SEMI,
        COMMA,
        DOT,
        SLASH,
        AT,
        EQ,
        ARROW,
        UNDERSCORE,
        VERSION,
        EOF,
    }

    private data class Token(
        val kind: TokenKind,
        val text: String,
        val line: Int,
        val column: Int,
    )

    private class Lexer(
        private val src: String,
        private val sourceName: String,
    ) {
        private var index: Int = 0
        private var line: Int = 1
        private var col: Int = 1

        fun tokenize(): List<Token> {
            val out = mutableListOf<Token>()
            while (index < src.length) {
                val c = src[index]
                when {
                    c == ' ' || c == '\t' || c == '\r' || c == '\n' -> advance()
                    c == '/' && peek(1) == '/' -> readLineComment(out)
                    c == '/' && peek(1) == '*' -> skipBlockComment()
                    c == '{' -> emit(out, TokenKind.LBRACE, "{")
                    c == '}' -> emit(out, TokenKind.RBRACE, "}")
                    c == '(' -> emit(out, TokenKind.LPAREN, "(")
                    c == ')' -> emit(out, TokenKind.RPAREN, ")")
                    c == '<' -> emit(out, TokenKind.LANGLE, "<")
                    c == '>' -> emit(out, TokenKind.RANGLE, ">")
                    c == ':' -> emit(out, TokenKind.COLON, ":")
                    c == ';' -> emit(out, TokenKind.SEMI, ";")
                    c == ',' -> emit(out, TokenKind.COMMA, ",")
                    c == '.' -> emit(out, TokenKind.DOT, ".")
                    c == '/' -> emit(out, TokenKind.SLASH, "/")
                    c == '=' -> emit(out, TokenKind.EQ, "=")
                    c == '_' && !isIdentPart(peek(1)) -> emit(out, TokenKind.UNDERSCORE, "_")
                    c == '-' && peek(1) == '>' -> {
                        val l = line
                        val cl = col
                        advance()
                        advance()
                        out.add(Token(TokenKind.ARROW, "->", l, cl))
                    }
                    c == '@' -> {
                        emit(out, TokenKind.AT, "@")
                        readVersionIfPresent(out)
                    }
                    c == '%' && isIdentStart(peek(1)) -> readIdentifier(out, escaped = true)
                    isIdentStart(c) -> readIdentifier(out, escaped = false)
                    else -> fail("Unexpected character '$c'")
                }
            }
            out.add(Token(TokenKind.EOF, "", line, col))
            return out
        }

        private fun emit(out: MutableList<Token>, kind: TokenKind, text: String) {
            out.add(Token(kind, text, line, col))
            advance()
        }

        private fun readLineComment(out: MutableList<Token>) {
            val startLine = line
            val startCol = col
            val isDoc = peek(2) == '/' && peek(3) != '/'
            advance()
            advance()
            if (isDoc) {
                advance()
                if (index < src.length && src[index] == ' ') advance()
            }
            val start = index
            while (index < src.length && src[index] != '\n') {
                advance()
            }
            if (isDoc) {
                out.add(Token(TokenKind.DOC, src.substring(start, index).trimEnd('\r'), startLine, startCol))
            }
        }

        private fun skipBlockComment() {
            val startLine = line
            val startCol = col
            advance()
            advance()
            var depth = 1
            while (index < src.length && depth > 0) {
                if (src[index] == '/' && peek(1) == '*') {
                    advance()
                    advance()
                    depth++
                } else if (src[index] == '*' && peek(1) == '/') {
                    advance()
                    advance()
                    depth--
                } else {
                    advance()
                }
            }
            if (depth != 0) {
                throw IllegalArgumentException("$sourceName:$startLine:$startCol: Unterminated block comment.")
            }
        }

        private fun readVersionIfPresent(out: MutableList<Token>) {
            if (index >= src.length || !src[index].isDigit()) return
            val startLine = line
            val startCol = col
            val start = index
            while (index < src.length && isVersionChar(src[index])) {
                advance()
            }
            out.add(Token(TokenKind.VERSION, src.substring(start, index), startLine, startCol))
        }

        private fun readIdentifier(out: MutableList<Token>, escaped: Boolean) {
            val startLine = line
            val startCol = col
            if (escaped) advance()
            val start = index
            while (index < src.length && isIdentPart(src[index])) {
                advance()
            }
            val ident = src.substring(start, index)
            if (ident.endsWith('-') || "--" in ident) {
                throw IllegalArgumentException("$sourceName:$startLine:$startCol: Invalid WIT identifier '$ident'.")
            }
            out.add(Token(TokenKind.IDENT, ident, startLine, startCol))
        }

        private fun peek(offset: Int): Char =
            if (index + offset < src.length) src[index + offset] else '\u0000'

        private fun advance() {
            if (src[index] == '\n') {
                line++
                col = 1
            } else {
                col++
            }
            index++
        }

        private fun isIdentStart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'
        private fun isIdentPart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-'
        private fun isVersionChar(c: Char): Boolean =
            c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' || c == '.' || c == '-' || c == '+'

        private fun fail(message: String): Nothing =
            throw IllegalArgumentException("$sourceName:$line:$col: $message")
    }

    private class Parser(
        private val tokens: List<Token>,
        private val sourceName: String,
    ) {
        private var pos: Int = 0

        fun parseDocument(): WitDocument {
            var packageName: WitPackageName? = null
            val interfaces = mutableListOf<WitInterface>()
            val worlds = mutableListOf<WitWorld>()
            val seenInterfaces = mutableSetOf<String>()
            val seenWorlds = mutableSetOf<String>()

            while (!at(TokenKind.EOF)) {
                val doc = collectDoc()
                if (at(TokenKind.EOF)) break
                val tok = current()
                if (tok.kind == TokenKind.AT) {
                    // Reject gate annotations cleanly if unsupported, or skip `@since(...)` / `@unstable(...)`?
                    skipFeatureGate()
                    continue
                }
                if (tok.kind != TokenKind.IDENT) {
                    fail("Expected 'package', 'interface', or 'world', found '${tok.text}'.")
                }
                when (tok.text) {
                    "package" -> {
                        if (packageName != null) fail("Duplicate 'package' declaration.")
                        packageName = parsePackageHeader()
                        if (at(TokenKind.LBRACE)) {
                            fail("Nested 'package { ... }' blocks are not supported yet; use top-level 'package ns:name@ver;'.")
                        }
                        expect(TokenKind.SEMI)
                    }
                    "interface" -> {
                        val iface = parseInterface(packageName, doc)
                        if (!seenInterfaces.add(iface.name)) fail("Duplicate interface '${iface.name}'.")
                        interfaces.add(iface)
                    }
                    "world" -> {
                        val world = parseWorld(packageName, doc)
                        if (!seenWorlds.add(world.name)) fail("Duplicate world '${world.name}'.")
                        worlds.add(world)
                    }
                    else -> fail("Unexpected top-level declaration '${tok.text}' (expected 'package', 'interface', or 'world').")
                }
            }
            return WitDocument(packageName = packageName, interfaces = interfaces, worlds = worlds)
        }

        private fun skipFeatureGate() {
            expect(TokenKind.AT)
            val gateName = expectIdent()
            if (at(TokenKind.LPAREN)) {
                expect(TokenKind.LPAREN)
                var depth = 1
                while (!at(TokenKind.EOF) && depth > 0) {
                    when (current().kind) {
                        TokenKind.LPAREN -> depth++
                        TokenKind.RPAREN -> depth--
                        else -> Unit
                    }
                    pos++
                }
                if (depth != 0) fail("Unterminated '@$gateName(...)' annotation.")
            }
        }

        private fun parsePackageHeader(): WitPackageName {
            expectKeyword("package")
            val namespace = expectIdent()
            expect(TokenKind.COLON)
            val name = expectIdent()
            val version = if (consume(TokenKind.AT)) {
                expect(TokenKind.VERSION).text
            } else {
                null
            }
            return WitPackageName(namespace = namespace, name = name, version = version)
        }

        private fun parseInterface(packageName: WitPackageName?, doc: String?): WitInterface {
            expectKeyword("interface")
            val name = expectIdent()
            return parseInterfaceBody(name, packageName, doc)
        }

        private fun parseInterfaceBody(name: String, packageName: WitPackageName?, doc: String?): WitInterface {
            expect(TokenKind.LBRACE)
            val uses = mutableListOf<WitUse>()
            val types = mutableListOf<WitTypeDef>()
            val functions = mutableListOf<WitFunction>()
            val seenTypes = mutableSetOf<String>()
            val seenFuncs = mutableSetOf<String>()

            while (!at(TokenKind.RBRACE) && !at(TokenKind.EOF)) {
                val itemDoc = collectDoc()
                if (at(TokenKind.RBRACE)) break
                if (at(TokenKind.AT)) {
                    skipFeatureGate()
                    continue
                }
                val tok = current()
                if (tok.kind != TokenKind.IDENT) fail("Expected interface item, found '${tok.text}'.")
                when {
                    tok.text == "use" -> uses.add(parseUse())
                    tok.text == "type" -> addUnique(types, seenTypes, parseTypeAlias(itemDoc))
                    tok.text == "record" -> addUnique(types, seenTypes, parseRecord(itemDoc))
                    tok.text == "enum" -> addUnique(types, seenTypes, parseEnum(itemDoc))
                    tok.text == "flags" -> addUnique(types, seenTypes, parseFlags(itemDoc))
                    tok.text == "variant" -> addUnique(types, seenTypes, parseVariant(itemDoc))
                    tok.text == "resource" -> fail("WIT 'resource' declarations are not yet supported by k2wasm WIT codegen.")
                    peek(1).kind == TokenKind.COLON -> {
                        val fn = parseFunctionDecl(itemDoc)
                        if (!seenFuncs.add(fn.name)) fail("Duplicate function '${fn.name}' in interface '$name'.")
                        functions.add(fn)
                    }
                    else -> fail("Unexpected token '${tok.text}' inside interface '$name'.")
                }
            }
            expect(TokenKind.RBRACE)
            return WitInterface(
                name = name,
                packageName = packageName,
                uses = uses,
                types = types,
                functions = functions,
                doc = doc,
            )
        }

        private fun parseWorld(packageName: WitPackageName?, doc: String?): WitWorld {
            expectKeyword("world")
            val name = expectIdent()
            expect(TokenKind.LBRACE)
            val uses = mutableListOf<WitUse>()
            val types = mutableListOf<WitTypeDef>()
            val imports = mutableListOf<WitWorldItem>()
            val exports = mutableListOf<WitWorldItem>()
            val includes = mutableListOf<String>()
            val seenTypes = mutableSetOf<String>()

            while (!at(TokenKind.RBRACE) && !at(TokenKind.EOF)) {
                val itemDoc = collectDoc()
                if (at(TokenKind.RBRACE)) break
                if (at(TokenKind.AT)) {
                    skipFeatureGate()
                    continue
                }
                val tok = current()
                if (tok.kind != TokenKind.IDENT) fail("Expected world item, found '${tok.text}'.")
                when (tok.text) {
                    "use" -> uses.add(parseUse())
                    "type" -> addUnique(types, seenTypes, parseTypeAlias(itemDoc))
                    "record" -> addUnique(types, seenTypes, parseRecord(itemDoc))
                    "enum" -> addUnique(types, seenTypes, parseEnum(itemDoc))
                    "flags" -> addUnique(types, seenTypes, parseFlags(itemDoc))
                    "variant" -> addUnique(types, seenTypes, parseVariant(itemDoc))
                    "resource" -> fail("WIT 'resource' declarations are not yet supported by k2wasm WIT codegen.")
                    "include" -> {
                        expectKeyword("include")
                        includes.add(parseUsePath())
                        expect(TokenKind.SEMI)
                    }
                    "import" -> {
                        expectKeyword("import")
                        imports.add(parseWorldExternItem(packageName, itemDoc))
                    }
                    "export" -> {
                        expectKeyword("export")
                        exports.add(parseWorldExternItem(packageName, itemDoc))
                    }
                    else -> fail("Unexpected token '${tok.text}' inside world '$name'.")
                }
            }
            expect(TokenKind.RBRACE)
            return WitWorld(
                name = name,
                packageName = packageName,
                uses = uses,
                types = types,
                imports = imports,
                exports = exports,
                includes = includes,
                doc = doc,
            )
        }

        private fun parseWorldExternItem(packageName: WitPackageName?, doc: String?): WitWorldItem {
            if (peek(1).kind == TokenKind.COLON && peek(2).kind == TokenKind.IDENT &&
                (peek(2).text == "func" || peek(2).text == "interface" || peek(2).text == "async")
            ) {
                val itemName = expectIdent()
                expect(TokenKind.COLON)
                return when (current().text) {
                    "interface" -> {
                        expectKeyword("interface")
                        WitWorldItem.InlineInterface(parseInterfaceBody(itemName, packageName = null, doc = doc))
                    }
                    "func" -> WitWorldItem.FunctionItem(parseFunctionAfterColon(itemName, doc))
                    "async" -> fail("WIT 'async func' declarations are not supported by k2wasm WIT codegen.")
                    else -> fail("Unexpected world extern item '${current().text}'.")
                }
            }
            val ref = parseUsePath()
            expect(TokenKind.SEMI)
            return WitWorldItem.InterfaceRef(ref, doc)
        }

        private fun parseUse(): WitUse {
            expectKeyword("use")
            val source = parseUsePath()
            expect(TokenKind.DOT)
            expect(TokenKind.LBRACE)
            val items = mutableListOf<WitUseItem>()
            while (!at(TokenKind.RBRACE) && !at(TokenKind.EOF)) {
                val orig = expectIdent()
                val alias = if (current().kind == TokenKind.IDENT && current().text == "as") {
                    pos++
                    expectIdent()
                } else {
                    null
                }
                items.add(WitUseItem(name = orig, alias = alias))
                if (!consume(TokenKind.COMMA)) break
            }
            expect(TokenKind.RBRACE)
            expect(TokenKind.SEMI)
            if (items.isEmpty()) fail("WIT 'use $source.{}' must import at least one symbol.")
            return WitUse(sourceInterface = source, items = items)
        }

        private fun parseUsePath(): String {
            val first = expectIdent()
            if (!consume(TokenKind.COLON)) return first
            val pkg = expectIdent()
            expect(TokenKind.SLASH)
            val iface = expectIdent()
            val version = if (consume(TokenKind.AT)) expect(TokenKind.VERSION).text else null
            return if (version != null) "$first:$pkg/$iface@$version" else "$first:$pkg/$iface"
        }

        private fun parseTypeAlias(doc: String?): WitTypeDef.Alias {
            expectKeyword("type")
            val name = expectIdent()
            expect(TokenKind.EQ)
            val target = parseType(0)
            expect(TokenKind.SEMI)
            return WitTypeDef.Alias(name = name, target = target, doc = doc)
        }

        private fun parseRecord(doc: String?): WitTypeDef.Record {
            expectKeyword("record")
            val name = expectIdent()
            expect(TokenKind.LBRACE)
            val fields = mutableListOf<WitField>()
            val seen = mutableSetOf<String>()
            while (!at(TokenKind.RBRACE) && !at(TokenKind.EOF)) {
                val fieldDoc = collectDoc()
                if (at(TokenKind.RBRACE)) break
                val fieldName = expectIdent()
                if (!seen.add(fieldName)) fail("Duplicate field '$fieldName' in record '$name'.")
                expect(TokenKind.COLON)
                val type = parseType(0)
                fields.add(WitField(name = fieldName, type = type, doc = fieldDoc))
                if (!consume(TokenKind.COMMA)) break
            }
            expect(TokenKind.RBRACE)
            if (fields.isEmpty()) fail("Record '$name' must have at least one field.")
            return WitTypeDef.Record(name = name, fields = fields, doc = doc)
        }

        private fun parseEnum(doc: String?): WitTypeDef.EnumDef {
            expectKeyword("enum")
            val name = expectIdent()
            expect(TokenKind.LBRACE)
            val cases = mutableListOf<WitEnumCase>()
            val seen = mutableSetOf<String>()
            while (!at(TokenKind.RBRACE) && !at(TokenKind.EOF)) {
                val caseDoc = collectDoc()
                if (at(TokenKind.RBRACE)) break
                val caseName = expectIdent()
                if (!seen.add(caseName)) fail("Duplicate enum case '$caseName' in enum '$name'.")
                cases.add(WitEnumCase(name = caseName, doc = caseDoc))
                if (!consume(TokenKind.COMMA)) break
            }
            expect(TokenKind.RBRACE)
            if (cases.isEmpty()) fail("Enum '$name' must have at least one case.")
            return WitTypeDef.EnumDef(name = name, cases = cases, doc = doc)
        }

        private fun parseFlags(doc: String?): WitTypeDef.FlagsDef {
            expectKeyword("flags")
            val name = expectIdent()
            expect(TokenKind.LBRACE)
            val flags = mutableListOf<WitFlag>()
            val seen = mutableSetOf<String>()
            while (!at(TokenKind.RBRACE) && !at(TokenKind.EOF)) {
                val flagDoc = collectDoc()
                if (at(TokenKind.RBRACE)) break
                val flagName = expectIdent()
                if (!seen.add(flagName)) fail("Duplicate flag '$flagName' in flags '$name'.")
                flags.add(WitFlag(name = flagName, doc = flagDoc))
                if (!consume(TokenKind.COMMA)) break
            }
            expect(TokenKind.RBRACE)
            if (flags.isEmpty()) fail("Flags '$name' must have at least one flag.")
            return WitTypeDef.FlagsDef(name = name, flags = flags, doc = doc)
        }

        private fun parseVariant(doc: String?): WitTypeDef.Variant {
            expectKeyword("variant")
            val name = expectIdent()
            expect(TokenKind.LBRACE)
            val cases = mutableListOf<WitVariantCase>()
            val seen = mutableSetOf<String>()
            while (!at(TokenKind.RBRACE) && !at(TokenKind.EOF)) {
                val caseDoc = collectDoc()
                if (at(TokenKind.RBRACE)) break
                val caseName = expectIdent()
                if (!seen.add(caseName)) fail("Duplicate variant case '$caseName' in variant '$name'.")
                val payload = if (consume(TokenKind.LPAREN)) {
                    val t = parseType(0)
                    expect(TokenKind.RPAREN)
                    t
                } else {
                    null
                }
                cases.add(WitVariantCase(name = caseName, payload = payload, doc = caseDoc))
                if (!consume(TokenKind.COMMA)) break
            }
            expect(TokenKind.RBRACE)
            if (cases.isEmpty()) fail("Variant '$name' must have at least one case.")
            return WitTypeDef.Variant(name = name, cases = cases, doc = doc)
        }

        private fun parseFunctionDecl(doc: String?): WitFunction {
            val name = expectIdent()
            expect(TokenKind.COLON)
            return parseFunctionAfterColon(name, doc)
        }

        private fun parseFunctionAfterColon(name: String, doc: String?): WitFunction {
            if (current().kind == TokenKind.IDENT && current().text == "async") {
                fail("WIT 'async func' ('$name') is not supported by k2wasm WIT codegen.")
            }
            expectKeyword("func")
            expect(TokenKind.LPAREN)
            val params = mutableListOf<WitParam>()
            val seen = mutableSetOf<String>()
            while (!at(TokenKind.RPAREN) && !at(TokenKind.EOF)) {
                val paramName = expectIdent()
                if (!seen.add(paramName)) fail("Duplicate parameter '$paramName' in function '$name'.")
                expect(TokenKind.COLON)
                val paramType = parseType(0)
                params.add(WitParam(name = paramName, type = paramType))
                if (!consume(TokenKind.COMMA)) break
            }
            expect(TokenKind.RPAREN)
            val result = if (consume(TokenKind.ARROW)) {
                if (at(TokenKind.LPAREN)) {
                    fail("Legacy named multi-return syntax in '$name' is not supported; use a tuple or record return type.")
                }
                parseType(0)
            } else {
                null
            }
            expect(TokenKind.SEMI)
            return WitFunction(name = name, params = params, result = result, doc = doc)
        }

        private fun parseType(depth: Int): WitType {
            if (depth > MAX_TYPE_DEPTH) fail("WIT type nesting exceeds maximum depth of $MAX_TYPE_DEPTH.")
            val name = expectIdent()
            WitPrimitive.find(name)?.let { return WitType.Primitive(it) }
            return when (name) {
                "list" -> {
                    expect(TokenKind.LANGLE)
                    val elem = parseType(depth + 1)
                    expect(TokenKind.RANGLE)
                    WitType.ListType(elem)
                }
                "option" -> {
                    expect(TokenKind.LANGLE)
                    val inner = parseType(depth + 1)
                    expect(TokenKind.RANGLE)
                    WitType.OptionType(inner)
                }
                "result" -> {
                    if (!consume(TokenKind.LANGLE)) {
                        WitType.ResultType(ok = null, err = null)
                    } else {
                        val ok = if (consume(TokenKind.UNDERSCORE)) null else parseType(depth + 1)
                        val err = if (consume(TokenKind.COMMA)) {
                            if (consume(TokenKind.UNDERSCORE)) null else parseType(depth + 1)
                        } else {
                            null
                        }
                        expect(TokenKind.RANGLE)
                        WitType.ResultType(ok = ok, err = err)
                    }
                }
                "tuple" -> {
                    expect(TokenKind.LANGLE)
                    val elems = mutableListOf<WitType>()
                    while (!at(TokenKind.RANGLE) && !at(TokenKind.EOF)) {
                        elems.add(parseType(depth + 1))
                        if (!consume(TokenKind.COMMA)) break
                    }
                    expect(TokenKind.RANGLE)
                    if (elems.isEmpty()) fail("WIT tuple<> must have at least one element.")
                    WitType.TupleType(elems)
                }
                "borrow", "own" -> fail("WIT resource handle type '$name<...>' is not yet supported by k2wasm WIT codegen.")
                "future", "stream" -> fail("WIT async type '$name<...>' is not yet supported by k2wasm WIT codegen.")
                else -> WitType.Named(name)
            }
        }

        private fun addUnique(list: MutableList<WitTypeDef>, seen: MutableSet<String>, def: WitTypeDef) {
            if (!seen.add(def.name)) fail("Duplicate type definition '${def.name}'.")
            list.add(def)
        }

        private fun collectDoc(): String? {
            if (!at(TokenKind.DOC)) return null
            val lines = mutableListOf<String>()
            while (at(TokenKind.DOC)) {
                lines.add(tokens[pos++].text)
            }
            return lines.joinToString("\n").trimEnd()
        }

        private fun current(): Token = tokens[pos]
        private fun peek(offset: Int): Token = tokens[(pos + offset).coerceAtMost(tokens.lastIndex)]
        private fun at(kind: TokenKind): Boolean = tokens[pos].kind == kind

        private fun consume(kind: TokenKind): Boolean {
            if (!at(kind)) return false
            pos++
            return true
        }

        private fun expect(kind: TokenKind): Token {
            val tok = current()
            if (tok.kind != kind) fail("Expected $kind, found '${tok.text}' (${tok.kind}).")
            pos++
            return tok
        }

        private fun expectIdent(): String = expect(TokenKind.IDENT).text

        private fun expectKeyword(keyword: String) {
            val tok = current()
            if (tok.kind != TokenKind.IDENT || tok.text != keyword) {
                fail("Expected '$keyword', found '${tok.text}'.")
            }
            pos++
        }

        private fun fail(message: String): Nothing {
            val tok = current()
            throw IllegalArgumentException("$sourceName:${tok.line}:${tok.column}: $message")
        }
    }
}
