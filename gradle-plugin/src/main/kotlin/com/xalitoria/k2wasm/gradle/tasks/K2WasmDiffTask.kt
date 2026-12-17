package com.xalitoria.k2wasm.gradle.tasks

import com.xalitoria.k2wasm.core.SizeReport
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/** Copies the latest `k2wasmReport` JSON file to the configured baseline path for future diffs. */
@DisableCachingByDefault(because = "Snapshots a baseline file into the project workspace on demand.")
abstract class K2WasmSaveBaselineTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val reportJsonFile: RegularFileProperty

    @get:OutputFile
    abstract val baselineReportFile: RegularFileProperty

    @TaskAction
    fun saveBaseline() {
        val source = reportJsonFile.get().asFile
        val target = baselineReportFile.get().asFile
        target.parentFile?.mkdirs()
        source.copyTo(target, overwrite = true)
        logger.lifecycle("k2wasm baseline saved: ${target.absolutePath} (${target.length()} B)")
    }
}

/** Compares the current `k2wasmReport` JSON against a saved baseline and optionally enforces regression caps. */
@DisableCachingByDefault(because = "Prints a human-readable size diff against a baseline report.")
abstract class K2WasmDiffTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val currentReportFile: RegularFileProperty

    @get:Input
    abstract val baselineReportPath: Property<String>

    @get:Input
    @get:Optional
    abstract val maxRawRegressionBytes: Property<Long>

    @get:Input
    @get:Optional
    abstract val maxCompressedRegressionBytes: Property<Long>

    @TaskAction
    fun diff() {
        val baselineFile = File(baselineReportPath.get())
        if (!baselineFile.isFile) {
            throw GradleException(
                "k2wasm baseline file not found: ${baselineFile.absolutePath}. " +
                    "Run 'k2wasmSaveBaseline' first (or pass '-Pk2wasm.baseline=<path>').",
            )
        }
        val baseline = SizeReport.parseReportJson(baselineFile.readText())
        val current = SizeReport.parseReportJson(currentReportFile.get().asFile.readText())
        val result = SizeReport.diff(baseline, current)
        val text = SizeReport.formatDiffText(result)
        logger.lifecycle(text.trimEnd())

        val violations = mutableListOf<String>()
        maxRawRegressionBytes.orNull?.let { cap ->
            if (result.rawDelta > cap) {
                violations.add("Raw .wasm grew by +${result.rawDelta} B, exceeding maxRawRegressionBytes ($cap B).")
            }
        }
        maxCompressedRegressionBytes.orNull?.let { cap ->
            if (result.deflateDelta > cap) {
                violations.add("DEFLATE .wasm grew by +${result.deflateDelta} B, exceeding maxCompressedRegressionBytes ($cap B).")
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException("k2wasm diff failed:\n" + violations.joinToString("\n") { "  - $it" })
        }
    }
}
