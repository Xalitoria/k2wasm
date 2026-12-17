package com.xalitoria.k2wasm.gradle.tasks

import com.xalitoria.k2wasm.core.SizeReport
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/** Copies the latest `k2wasmReport` JSON file to the configured baseline path for future diffs. */
@DisableCachingByDefault(because = "Snapshots a baseline file into the project workspace on demand.")
public abstract class K2WasmSaveBaselineTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val reportJsonFile: RegularFileProperty

    @get:OutputFile
    public abstract val baselineReportFile: RegularFileProperty

    @TaskAction
    public fun saveBaseline() {
        val source = reportJsonFile.get().asFile
        val target = baselineReportFile.get().asFile
        target.parentFile?.mkdirs()
        source.copyTo(target, overwrite = true)
        logger.lifecycle("k2wasm baseline saved: ${target.absolutePath} (${target.length()} B)")
    }
}

/** Compares the current `k2wasmReport` JSON against a saved baseline and optionally enforces regression caps. */
@DisableCachingByDefault(because = "Prints a human-readable size diff against a baseline report.")
public abstract class K2WasmDiffTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val currentReportFile: RegularFileProperty

    /** Kept `@Internal` so missing baselines produce a guided Gradle error instead of generic input failure. */
    @get:Internal
    public abstract val baselineReportFile: RegularFileProperty

    /** Optional collection preserving Gradle producer task dependencies when the baseline comes from another task. */
    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val baselineReportFiles: ConfigurableFileCollection

    @get:Input
    @get:Optional
    public abstract val maxRawRegressionBytes: Property<Long>

    @get:Input
    @get:Optional
    public abstract val maxCompressedRegressionBytes: Property<Long>

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    public fun diff() {
        val baselineFile = baselineReportFile.get().asFile
        if (!baselineFile.isFile) {
            throw GradleException(
                "k2wasm baseline file not found: ${baselineFile.absolutePath}. " +
                    "Run 'k2wasmSaveBaseline' first (or pass '-Pk2wasm.baseline=<path>').",
            )
        }
        val baseline = try {
            SizeReport.parseReportJson(baselineFile.readText())
        } catch (e: IllegalArgumentException) {
            throw GradleException("Invalid baseline report JSON (${baselineFile.absolutePath}): ${e.message}", e)
        }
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
