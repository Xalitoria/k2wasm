package com.xalitoria.k2wasm.compiler

import java.io.File

internal data class ExportMetadataRecord(
    val exportName: String,
    val kotlinFqName: String,
    val signature: String,
    val noAlloc: Boolean,
    val fuelBudget: Long?,
)

internal data class ImportMetadataRecord(
    val moduleName: String,
    val importName: String,
    val kotlinFqName: String,
    val signature: String,
    val capabilities: List<String>,
)

internal object K2WasmMetadataWriter {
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
        appendLine("  \"schemaVersion\": 1,")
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

    private fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }
}
