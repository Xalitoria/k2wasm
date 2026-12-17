package com.xalitoria.k2wasm.compiler

/** Matches normalized fully-qualified declaration names against configured forbidden-API prefixes. */
internal class ForbiddenApiChecker(rawPrefixes: List<String>) {
    private val prefixes: List<String> = rawPrefixes
        .map(K2WasmConfigurationKeys::normalizePrefix)
        .filter { it.isNotEmpty() }
        .distinct()

    fun findMatch(fqName: String?): String? {
        if (fqName == null || prefixes.isEmpty()) return null
        return prefixes.firstOrNull { prefix ->
            fqName == prefix || fqName.startsWith("$prefix.")
        }
    }
}
