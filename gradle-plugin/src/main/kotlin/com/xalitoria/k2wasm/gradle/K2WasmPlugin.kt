package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.BinaryenPipeline
import com.xalitoria.k2wasm.core.OptimizationProfile
import com.xalitoria.k2wasm.core.ResolvedOptimizationSettings
import com.xalitoria.k2wasm.core.WasmRuntimeTarget
import com.xalitoria.k2wasm.gradle.tasks.K2WasmOptimizeTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmPackTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmReportTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmVerifyTask
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import org.jetbrains.kotlin.gradle.targets.js.dsl.KotlinJsBinaryMode
import org.jetbrains.kotlin.gradle.targets.js.ir.ExecutableWasm
import org.jetbrains.kotlin.gradle.targets.js.ir.LibraryWasm
import org.jetbrains.kotlin.gradle.targets.js.ir.WasmBinary
import java.io.File

/**
 * Gradle plugin (`id("com.xalitoria.k2wasm")`) that configures Kotlin/Wasm (`wasmWasi`) with
 * Rust-inspired build profiles, a K2 IR trimming/checking compiler plugin, tuned Binaryen
 * (`wasm-opt`) pipelines, deterministic custom-section stripping, `twiggy`-style size reports,
 * declarative ABI contracts, embedded Chasm 2.5.0 verification with fuel metering, and optional
 * deterministic ZIP bundling.
 */
class K2WasmPlugin : KotlinCompilerPluginSupportPlugin {

    override fun apply(target: Project) {
        val extension = target.extensions.create("k2wasm", K2WasmExtension::class.java, target.objects, target)

        if (!target.plugins.hasPlugin("org.jetbrains.kotlin.multiplatform")) {
            target.plugins.apply("org.jetbrains.kotlin.multiplatform")
        }

        target.pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
            val kmp = target.extensions.getByType(KotlinMultiplatformExtension::class.java)
            @OptIn(ExperimentalWasmDsl::class)
            val wasmTarget = kmp.wasmWasi {
                wasmtime()
            }

            target.afterEvaluate {
                val settings = resolveSettings(target, extension)

                if (extension.addRuntimeDependency.get()) {
                    kmp.sourceSets.named("commonMain").configure { sourceSet ->
                        sourceSet.dependencies {
                            implementation("${K2WasmBuildInfo.GROUP}:${K2WasmBuildInfo.RUNTIME_ARTIFACT}:${K2WasmBuildInfo.VERSION}")
                        }
                    }
                }

                // Register the requested binary (reactor library or executable) if not already declared.
                val binaryKind = extension.binaryKind.get()
                when (binaryKind) {
                    WasmBinaryKind.LIBRARY -> {
                        if (wasmTarget.binaries.none { it is LibraryWasm }) {
                            wasmTarget.binaries.library()
                        }
                    }
                    WasmBinaryKind.EXECUTABLE -> {
                        if (wasmTarget.binaries.none { it is ExecutableWasm }) {
                            wasmTarget.binaries.executable()
                        }
                    }
                }

                val desiredMode = if (settings.profile == OptimizationProfile.DEBUG) {
                    KotlinJsBinaryMode.DEVELOPMENT
                } else {
                    KotlinJsBinaryMode.PRODUCTION
                }

                val selectedBinary = wasmTarget.binaries
                    .filterIsInstance<WasmBinary>()
                    .first { binary ->
                        binary.mode == desiredMode && when (binaryKind) {
                            WasmBinaryKind.LIBRARY -> binary is LibraryWasm
                            WasmBinaryKind.EXECUTABLE -> binary is ExecutableWasm
                        }
                    }

                val irSizesFile = target.layout.buildDirectory.file("k2wasm/ir-declaration-sizes.txt").get().asFile
                val linkCompilerArgs = BinaryenPipeline.kotlinLinkCompilerArgs(
                    settings = settings,
                    declarationSizesDumpPath = if (extension.dumpIrSizes.get()) irSizesFile.absolutePath else null,
                )

                // Apply compiler flags to both the target's main compilation and the link task.
                selectedBinary.linkTask.configure { linkTask ->
                    linkTask.compilerOptions.moduleName.set(extension.moduleName)
                    if (linkCompilerArgs.isNotEmpty()) {
                        linkTask.compilerOptions.freeCompilerArgs.addAll(linkCompilerArgs)
                    }
                    if (extension.dumpIrSizes.get()) {
                        linkTask.doFirst { irSizesFile.parentFile.mkdirs() }
                    }
                }

                val useBinaryen = extension.runBinaryen.get() && settings.profile != OptimizationProfile.DEBUG
                if (useBinaryen) {
                    val wasmOptArgs = BinaryenPipeline.wasmOptArgs(settings)
                    selectedBinary.optimizeTask.configure { optimizeTask ->
                        optimizeTask.binaryenArguments.set(wasmOptArgs)
                    }
                }

                val outputWasm = extension.outputDirectory.file(extension.outputFileName)
                val outputSha256 = extension.outputDirectory.file(extension.outputFileName.map { "$it.sha256" })

                val optimizeTask = target.tasks.register("k2wasmOptimize", K2WasmOptimizeTask::class.java) { task ->
                    task.group = TASK_GROUP
                    task.description = "Produces the clean, stripped, deterministic .wasm binary for profile '${settings.profile.cliName}'."
                    if (useBinaryen) {
                        task.dependsOn(selectedBinary.optimizeTask)
                        task.inputDirectory.set(selectedBinary.optimizeTask.flatMap { it.outputDirectory })
                    } else {
                        task.dependsOn(selectedBinary.linkTask)
                        task.inputDirectory.set(selectedBinary.linkTask.flatMap { it.destinationDirectory })
                    }
                    task.stripCustomSections.set(settings.stripCustomSections)
                    task.preserveCustomSections.set(settings.preserveCustomSections)
                    task.dropExports.set(settings.effectiveDropExports())
                    task.convertStartToInitialize.set(settings.convertStartToInitialize)
                    task.emitSha256.set(extension.emitSha256)
                    task.outputWasmFile.set(outputWasm)
                    task.outputSha256File.set(outputSha256)
                }

                val reportTask = target.tasks.register("k2wasmReport", K2WasmReportTask::class.java) { task ->
                    task.group = TASK_GROUP
                    task.description = "Prints size, section, import/export, and largest-function breakdown and writes JSON."
                    task.dependsOn(selectedBinary.linkTask, optimizeTask)
                    task.moduleName.set(extension.moduleName)
                    task.profileName.set(settings.profile.cliName)
                    task.runtimeTargetName.set(settings.runtimeTarget.cliName)
                    task.rawWasmDirectory.set(selectedBinary.linkTask.flatMap { it.destinationDirectory })
                    task.finalWasmFile.set(optimizeTask.flatMap { it.outputWasmFile })
                    if (extension.dumpIrSizes.get()) {
                        task.irSizesDumpFile.set(irSizesFile)
                    }
                    task.reportJsonFile.set(extension.outputDirectory.file(extension.moduleName.map { "$it-report.json" }))
                    task.reportTextFile.set(extension.outputDirectory.file(extension.moduleName.map { "$it-report.txt" }))
                }

                val verifyEnabled = extension.verify.enabled
                val verifyTask = target.tasks.register("k2wasmVerify", K2WasmVerifyTask::class.java) { task ->
                    task.group = "verification"
                    task.description = "Checks the compiled .wasm against k2wasm ABI/size contracts and runs Chasm 2.5.0 verification."
                    task.onlyIf { verifyEnabled.get() }
                    task.wasmFile.set(optimizeTask.flatMap { it.outputWasmFile })
                    task.allowedImportModules.set(extension.contract.allowedImportModules)
                    task.allowedImports.set(extension.contract.allowedImports)
                    task.forbiddenImportModules.set(extension.contract.forbiddenImportModules)
                    task.forbiddenImports.set(extension.contract.forbiddenImports)
                    task.requiredExports.set(extension.contract.requiredExports)
                    task.requiredExportSignatures.set(extension.contract.requiredExportSignatures)
                    task.requireMemoryExport.set(extension.contract.requireMemoryExport)
                    task.requireReactorInitialize.set(extension.contract.requireReactorInitialize)
                    task.forbidStartSection.set(extension.contract.forbidStartSection)
                    task.forbidCustomSections.set(extension.contract.forbidCustomSections)
                    task.allowedCustomSections.set(extension.contract.allowedCustomSections)
                    task.forbiddenFeatures.set(
                        extension.contract.forbiddenFeatures.map { user ->
                            user + settings.runtimeTarget.forbiddenFeatureNames()
                        },
                    )
                    task.maxRawBytes.set(extension.contract.maxRawBytes)
                    task.maxCompressedBytes.set(extension.contract.maxCompressedBytes)
                    task.maxInitialMemoryPages.set(extension.contract.maxInitialMemoryPages)
                    task.maxInitFuel.set(extension.contract.maxInitFuel)
                    task.runChasm.set(extension.verify.runChasm)
                    task.instantiateModule.set(extension.verify.instantiateModule)
                    task.invokeInitialize.set(extension.verify.invokeInitialize)
                    task.autoStubHostImports.set(extension.verify.autoStubHostImports)
                    task.fuelBudgetPerCall.set(extension.verify.fuelBudgetPerCall)
                    task.mockI32Returns.set(extension.verify.mockI32Returns)
                    task.mockI64Returns.set(extension.verify.mockI64Returns)
                    task.smokeCalls.set(extension.verify.smokeCalls)
                    task.verificationSummaryFile.set(
                        extension.outputDirectory.file(extension.moduleName.map { "$it-verify.txt" }),
                    )
                }

                val bundleEnabled = extension.bundle.enabled
                val projectVersion = target.version.toString()
                val projectLayout = target.layout
                val packTask = target.tasks.register("k2wasmPack", K2WasmPackTask::class.java) { task ->
                    task.group = TASK_GROUP
                    task.description = "Packages the verified .wasm binary and configured resources into a deterministic ZIP archive."
                    task.onlyIf { bundleEnabled.get() }
                    task.dependsOn(verifyTask)
                    task.wasmFile.set(optimizeTask.flatMap { it.outputWasmFile })
                    task.entryName.set(extension.bundle.entryName.orElse(extension.outputFileName))
                    task.compressionLevel.set(extension.bundle.compressionLevel)
                    task.emitSha256.set(extension.bundle.emitSha256)
                    task.forbiddenArchivePrefixes.set(extension.bundle.forbiddenArchivePrefixes)
                    task.sources.set(extension.bundle.sources)
                    task.sourceFiles.from(
                        extension.bundle.sources.map { entries ->
                            entries.map { File(it.sourcePath) }.filter { it.exists() }
                        },
                    )
                    val defaultArchive = extension.outputDirectory.file(
                        extension.moduleName.map { "$it-$projectVersion.zip" },
                    )
                    val resolvedArchive = extension.bundle.outputFile.orElse(defaultArchive)
                    task.outputArchiveFile.set(resolvedArchive)
                    task.outputSha256File.set(
                        resolvedArchive.map { archive ->
                            projectLayout.projectDirectory.file("${archive.asFile.absolutePath}.sha256")
                        },
                    )
                }

                target.tasks.register("k2wasmBuild") { task ->
                    task.group = TASK_GROUP
                    task.description = "Builds, optimizes, verifies, reports, and (if enabled) packs the WebAssembly module."
                    task.dependsOn(optimizeTask, verifyTask, reportTask)
                    if (extension.bundle.enabled.get()) {
                        task.dependsOn(packTask)
                    }
                }

                if (extension.wireIntoCheck.get() && extension.verify.enabled.get()) {
                    target.tasks.matching { it.name == "check" }.configureEach { checkTask ->
                        checkTask.dependsOn(verifyTask)
                    }
                }
            }
        }
    }

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean =
        kotlinCompilation.target.platformType == KotlinPlatformType.wasm

    override fun applyToCompilation(kotlinCompilation: KotlinCompilation<*>): Provider<List<SubpluginOption>> {
        val project = kotlinCompilation.target.project
        val extension = project.extensions.getByType(K2WasmExtension::class.java)
        val cliProfileProvider = project.providers.gradleProperty("k2wasm.profile")
        val cliTargetProvider = project.providers.gradleProperty("k2wasm.target")
        return project.provider {
            val profile = cliProfileProvider.orNull?.let(OptimizationProfile::parse) ?: extension.profile.get()
            val stripMsgs = extension.ir.stripPreconditionMessages.orNull ?: profile.stripPreconditionMessages
            val stripAsserts = extension.ir.stripAssertions.orNull ?: profile.stripAssertions
            buildList {
                add(SubpluginOption("enabled", extension.ir.enabled.get().toString()))
                add(SubpluginOption("stripPreconditionMessages", stripMsgs.toString()))
                add(SubpluginOption("stripAssertions", stripAsserts.toString()))
                add(SubpluginOption("noAllocMode", extension.ir.noAllocMode.get()))
                add(SubpluginOption("forbiddenApiMode", extension.ir.forbiddenApiMode.get()))
                for (prefix in extension.ir.forbiddenApiPrefixes.get()) {
                    add(SubpluginOption("forbiddenApiPrefix", prefix))
                }
            }
        }
    }

    override fun getCompilerPluginId(): String = K2WasmBuildInfo.COMPILER_PLUGIN_ID

    override fun getPluginArtifact(): SubpluginArtifact = SubpluginArtifact(
        groupId = K2WasmBuildInfo.GROUP,
        artifactId = K2WasmBuildInfo.COMPILER_PLUGIN_ARTIFACT,
        version = K2WasmBuildInfo.VERSION,
    )

    private fun resolveSettings(project: Project, extension: K2WasmExtension): ResolvedOptimizationSettings {
        val profile = project.providers.gradleProperty("k2wasm.profile").orNull
            ?.let(OptimizationProfile::parse)
            ?: extension.profile.get()
        val runtimeTarget = project.providers.gradleProperty("k2wasm.target").orNull
            ?.let(WasmRuntimeTarget::parse)
            ?: extension.runtimeTarget.get()
        val trapsInsteadOfExceptions = extension.useTrapsInsteadOfExceptions.orNull ?: profile.useTrapsInsteadOfExceptions
        return ResolvedOptimizationSettings(
            profile = profile,
            runtimeTarget = runtimeTarget,
            useTrapsInsteadOfExceptions = trapsInsteadOfExceptions,
            disableArrayRangeChecks = extension.disableArrayRangeChecks.orNull ?: profile.disableArrayRangeChecks,
            disableDebugInfo = extension.disableDebugInfo.orNull ?: profile.disableDebugInfo,
            disableKClassFqn = extension.disableKClassFqn.orNull ?: profile.disableKClassFqn,
            enableTailCalls = extension.enableTailCalls.orNull ?: (profile.enableTailCalls && runtimeTarget.supportsTailCall),
            enableAdvancedOptimizations = extension.enableAdvancedOptimizations.orNull ?: profile.enableAdvancedOptimizations,
            stripPreconditionMessages = extension.ir.stripPreconditionMessages.orNull ?: profile.stripPreconditionMessages,
            stripAssertions = extension.ir.stripAssertions.orNull ?: profile.stripAssertions,
            stripCustomSections = extension.stripCustomSections.orNull ?: profile.stripCustomSections,
            preserveCustomSections = extension.preserveCustomSections.get(),
            dropComponentModelExports = extension.dropComponentModelExports.orNull ?: (profile != OptimizationProfile.DEBUG),
            dropExports = extension.dropExports.get(),
            convertStartToInitialize = extension.convertStartToInitialize.get(),
            closedWorld = extension.closedWorld.orNull ?: profile.closedWorld,
            converge = extension.converge.orNull ?: profile.converge,
            fastMath = extension.fastMath.orNull ?: (profile != OptimizationProfile.DEBUG),
            ignoreImplicitTraps = extension.ignoreImplicitTraps.orNull ?: false,
            trapsNeverHappen = extension.trapsNeverHappen.orNull ?: (profile != OptimizationProfile.DEBUG && !trapsInsteadOfExceptions),
            extraBinaryenArgs = extension.extraBinaryenArgs.get(),
        )
    }

    companion object {
        private const val TASK_GROUP: String = "k2wasm"
    }
}
