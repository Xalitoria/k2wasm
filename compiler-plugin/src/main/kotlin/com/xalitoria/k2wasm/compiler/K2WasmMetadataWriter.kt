package com.xalitoria.k2wasm.compiler

import java.io.File
import java.security.MessageDigest

internal data class ExportMetadataRecord(
    val exportName: String,
    val kotlinFqName: String,
    val signature: String,
    val noAlloc: Boolean,
    val fuelBudget: Long?,
    val sourceFile: String = "",
)

internal data class ImportMetadataRecord(
    val moduleName: String,
    val importName: String,
    val kotlinFqName: String,
    val signature: String,
    val capabilities: List<String>,
    val sourceFile: String = "",
)

internal object K2WasmMetadataWriter {
    const val CURRENT_SCHEMA_VERSION: Int = 1
    private const val FRAGMENT_SUFFIX: String = ".k2wfrag"

    fun formatJson(
        exports: List<ExportMetadataRecord>,
        imports: List<ImportMetadataRecord>,
    ): String = buildString {
        val sortedExports = exports.sortedWith(compareBy<ExportMetadataRecord> { it.exportName }.thenBy { it.kotlinFqName })
        val sortedImports = imports.sortedWith(
            compareBy<ImportMetadataRecord> { it.moduleName }
                .thenBy { it.importName }
                .thenBy { it.kotlinFqName },
        )
        val capabilities = sortedImports.flatMap { it.capabilities }.distinct().sorted()

        appendLine("{")
        appendLine("  \"schemaVersion\": $CURRENT_SCHEMA_VERSION,")
        appendLine("  \"capabilities\": [${capabilities.joinToString { quote(it) }}],")
        appendLine("  \"exports\": [")
        sortedExports.forEachIndexed { index, exp ->
            val comma = if (index == sortedExports.lastIndex) "" else ","
            val budget = exp.fuelBudget?.toString() ?: "null"
            appendLine(
                "    {\"name\": ${quote(exp.exportName)}, \"kotlinFqName\": ${quote(exp.kotlinFqName)}, " +
                    "\"signature\": ${quote(exp.signature)}, \"noAlloc\": ${exp.noAlloc}, \"fuelBudget\": $budget}$comma",
            )
        }
        appendLine("  ],")
        appendLine("  \"imports\": [")
        sortedImports.forEachIndexed { index, imp ->
            val comma = if (index == sortedImports.lastIndex) "" else ","
            val caps = imp.capabilities.distinct().sorted().joinToString { quote(it) }
            appendLine(
                "    {\"module\": ${quote(imp.moduleName)}, \"name\": ${quote(imp.importName)}, " +
                    "\"kotlinFqName\": ${quote(imp.kotlinFqName)}, \"signature\": ${quote(imp.signature)}, " +
                    "\"capabilities\": [$caps]}$comma",
            )
        }
        appendLine("  ]")
        appendLine("}")
    }

    fun writeToFile(
        path: String,
        exports: List<ExportMetadataRecord>,
        imports: List<ImportMetadataRecord>,
    ) {
        val file = File(path)
        file.parentFile?.mkdirs()
        file.writeText(formatJson(exports, imports))
    }

    /**
     * Updates per-source-file fragments inside [fragmentsDir] for every file compiled in the
     * current invocation, prunes fragments for deleted source files, merges all remaining fragments
     * into [outputPath], and returns any cross-file duplicate `@WasmExport` diagnostic messages.
     */
    fun mergeAndWrite(
        outputPath: String,
        fragmentsDir: File,
        visitedSourceFiles: Set<String>,
        exports: List<ExportMetadataRecord>,
        imports: List<ImportMetadataRecord>,
        fileExists: (String) -> Boolean = { File(it).isFile },
    ): List<String> {
        fragmentsDir.mkdirs()
        val exportsByFile = exports.groupBy { it.sourceFile }
        val importsByFile = imports.groupBy { it.sourceFile }

        for (sourceFile in visitedSourceFiles) {
            if (sourceFile.isEmpty()) continue
            val fragFile = File(fragmentsDir, "${sha256Hex(sourceFile)}$FRAGMENT_SUFFIX")
            val fileExports = exportsByFile[sourceFile].orEmpty()
            val fileImports = importsByFile[sourceFile].orEmpty()
            if (fileExports.isEmpty() && fileImports.isEmpty()) {
                fragFile.delete()
            } else {
                fragFile.writeText(encodeFragment(sourceFile, fileExports, fileImports))
            }
        }

        val mergedExports = mutableListOf<ExportMetadataRecord>()
        val mergedImports = mutableListOf<ImportMetadataRecord>()
        val fragmentFiles = fragmentsDir.listFiles { f -> f.isFile && f.name.endsWith(FRAGMENT_SUFFIX) }
            ?.sortedBy { it.name }
            .orEmpty()
        for (fragFile in fragmentFiles) {
            val parsed = decodeFragment(fragFile.readText()) ?: continue
            if (!fileExists(parsed.sourceFile)) {
                fragFile.delete()
                continue
            }
            mergedExports.addAll(parsed.exports)
            mergedImports.addAll(parsed.imports)
        }
        // Also retain any synthetic records without a sourceFile.
        exportsByFile[""]?.let(mergedExports::addAll)
        importsByFile[""]?.let(mergedImports::addAll)

        // Detect cross-file duplicate @WasmExport across incremental compilation runs.
        val duplicateErrors = mutableListOf<String>()
        val seenCrossFile = LinkedHashMap<String, ExportMetadataRecord>()
        for (exp in mergedExports.sortedWith(compareBy<ExportMetadataRecord> { it.exportName }.thenBy { it.sourceFile }.thenBy { it.kotlinFqName })) {
            val prev = seenCrossFile.putIfAbsent(exp.exportName, exp)
            if (prev != null && prev.sourceFile != exp.sourceFile &&
                (prev.sourceFile !in visitedSourceFiles || exp.sourceFile !in visitedSourceFiles)
            ) {
                duplicateErrors.add(
                    "[k2wasm] Duplicate @WasmExport('${exp.exportName}') on '${exp.kotlinFqName}' (${exp.sourceFile}) " +
                        "(already declared on '${prev.kotlinFqName}' in ${prev.sourceFile}).",
                )
            }
        }

        writeToFile(outputPath, mergedExports, mergedImports)
        return duplicateErrors
    }

    internal data class ParsedFragment(
        val sourceFile: String,
        val exports: List<ExportMetadataRecord>,
        val imports: List<ImportMetadataRecord>,
    )

    internal fun encodeFragment(
        sourceFile: String,
        exports: List<ExportMetadataRecord>,
        imports: List<ImportMetadataRecord>,
    ): String = buildString {
        appendLine("F\t${quote(sourceFile)}")
        for ((exportName, kotlinFqName, signature, noAlloc, fuelBudget) in exports) {
            appendLine("E\t${quote(exportName)}\t${quote(kotlinFqName)}\t${quote(signature)}\t$noAlloc\t${fuelBudget ?: ""}")
        }
        for ((moduleName, importName, kotlinFqName, signature, capabilities) in imports) {
            val caps = capabilities.joinToString("\t") { quote(it) }
            val capSuffix = if (caps.isEmpty()) "" else "\t$caps"
            appendLine("I\t${quote(moduleName)}\t${quote(importName)}\t${quote(kotlinFqName)}\t${quote(signature)}$capSuffix")
        }
    }

    internal fun decodeFragment(text: String): ParsedFragment? {
        var sourceFile: String? = null
        val exports = mutableListOf<ExportMetadataRecord>()
        val imports = mutableListOf<ImportMetadataRecord>()
        for (line in text.lineSequence()) {
            if (line.isEmpty()) continue
            val parts = line.split('\t')
            when (parts[0]) {
                "F" -> if (parts.size >= 2) sourceFile = unquote(parts[1])
                "E" -> if (parts.size >= 6) {
                    exports.add(
                        ExportMetadataRecord(
                            exportName = unquote(parts[1]),
                            kotlinFqName = unquote(parts[2]),
                            signature = unquote(parts[3]),
                            noAlloc = parts[4].toBooleanStrictOrNull() ?: false,
                            fuelBudget = parts[5].takeIf { it.isNotEmpty() }?.toLongOrNull(),
                            sourceFile = sourceFile.orEmpty(),
                        ),
                    )
                }
                "I" -> if (parts.size >= 5) {
                    val caps = if (parts.size > 5) parts.subList(5, parts.size).map(::unquote) else emptyList()
                    imports.add(
                        ImportMetadataRecord(
                            moduleName = unquote(parts[1]),
                            importName = unquote(parts[2]),
                            kotlinFqName = unquote(parts[3]),
                            signature = unquote(parts[4]),
                            capabilities = caps,
                            sourceFile = sourceFile.orEmpty(),
                        ),
                    )
                }
            }
        }
        val sf = sourceFile ?: return null
        return ParsedFragment(sf, exports, imports)
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
        val hex = "0123456789abcdef"
        val chars = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val b = digest[i].toInt() and 0xFF
            chars[i * 2] = hex[b ushr 4]
            chars[i * 2 + 1] = hex[b and 0x0F]
        }
        return String(chars)
    }

    /** RFC 8259 JSON string escaper matching `MiniJson.quote` (escapes `\b`, `\f`, and all `< 0x20` control chars). */
    internal fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    private fun unquote(token: String): String {
        if (token.length < 2 || token.first() != '"' || token.last() != '"') return token
        val out = StringBuilder(token.length - 2)
        var i = 1
        val end = token.length - 1
        while (i < end) {
            val ch = token[i++]
            if (ch == '\\' && i < end) {
                when (val esc = token[i++]) {
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    '/' -> out.append('/')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'u' -> if (i + 4 <= end) {
                        out.append(token.substring(i, i + 4).toInt(16).toChar())
                        i += 4
                    }
                    else -> out.append(esc)
                }
            } else {
                out.append(ch)
            }
        }
        return out.toString()
    }
}
