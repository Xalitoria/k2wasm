package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.BinaryenPipeline
import com.xalitoria.k2wasm.core.ComponentPipeline
import com.xalitoria.k2wasm.core.OptimizationProfile
import com.xalitoria.k2wasm.core.ResolvedOptimizationSettings
import com.xalitoria.k2wasm.core.WasmRuntimeTarget
import com.xalitoria.k2wasm.gradle.tasks.K2WasmComponentizeTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmDiffTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmOptimizeTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmPackTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmReportTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmSaveBaselineTask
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
            extension.onEnableJvmTests = {
                if (kmp.targets.none { it.platformType == KotlinPlatformType.jvm }) {
                    kmp.jvm {
                        testRuns.named("test").configure { run ->
                            run.executionTask.configure { it.useJUnitPlatform() }
                        }
                    }
                }
            }

            target.afterEvaluate {
                val settings = resolveSettings(target, extension)

                if (extension.autoOptInWasmInterop.get()) {
                    kmp.sourceSets.matching { it.name == "wasmWasiMain" || it.name == "wasmWasiTest" }.configureEach { ss ->
                        ss.languageSettings.optIn("kotlin.wasm.ExperimentalWasmInterop")
                    }
                }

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

                val useBinaryen = extension.runBinaryen.get() && settings.profile != OptimizationProfile.DEBUG
                val emitSymbolMap = extension.emitSymbolMap.get() && useBinaryen
                val symbolMapFile = target.layout.buildDirectory
                    .file("k2wasm/${extension.moduleName.get()}.sym")
                    .get()
                    .asFile
                val sourceMetadataFile = target.layout.buildDirectory
                    .file("k2wasm/source-abi-metadata.json")
                    .get()
                    .asFile
                val irEnabled = extension.ir.enabled.get()
                val mainCompileTask = wasmTarget.compilations
                    .getByName(KotlinCompilation.MAIN_COMPILATION_NAME)
                    .compileTaskProvider
                if (irEnabled) {
                    mainCompileTask.configure { compileTask ->
                        compileTask.outputs.file(sourceMetadataFile)
                    }
                }

                val irSizesFile = target.layout.buildDirectory.file("k2wasm/ir-declaration-sizes.txt").get().asFile
                val linkCompilerArgs = BinaryenPipeline.kotlinLinkCompilerArgs(
                    settings = settings,
                    declarationSizesDumpPath = if (extension.dumpIrSizes.get()) irSizesFile.absolutePath else null,
                    keepDebugNamesForSymbolMap = emitSymbolMap,
                )

                // Apply compiler flags to the link task.
                selectedBinary.linkTask.configure { linkTask ->
                    linkTask.compilerOptions.moduleName.set(extension.moduleName)
                    if (linkCompilerArgs.isNotEmpty()) {
                        linkTask.compilerOptions.freeCompilerArgs.addAll(linkCompilerArgs)
                    }
                    if (extension.dumpIrSizes.get()) {
                        linkTask.doFirst { irSizesFile.parentFile.mkdirs() }
                    }
                }

                if (useBinaryen) {
                    val baseArgs = BinaryenPipeline.wasmOptArgs(settings)
                    val wasmOptArgs = if (emitSymbolMap) {
                        baseArgs + "--symbolmap=${symbolMapFile.absolutePath}"
                    } else {
                        baseArgs
                    }
                    selectedBinary.optimizeTask.configure { optimizeTask ->
                        optimizeTask.binaryenArguments.set(wasmOptArgs)
                        if (emitSymbolMap) {
                            optimizeTask.outputs.file(symbolMapFile)
                            optimizeTask.doFirst { symbolMapFile.parentFile.mkdirs() }
                        }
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
                        task.wasmOptExecutable.set(selectedBinary.optimizeTask.map { it.executable.orEmpty() })
                        task.postPruneArgs.set(BinaryenPipeline.postPruneCleanupArgs(settings))
                    } else {
                        task.dependsOn(selectedBinary.linkTask)
                        task.inputDirectory.set(selectedBinary.linkTask.flatMap { it.destinationDirectory })
                        task.postPruneArgs.set(emptyList())
                    }
                    task.stripCustomSections.set(settings.stripCustomSections)
                    task.preserveCustomSections.set(settings.preserveCustomSections)
                    task.dropExports.set(settings.effectiveDropExports())
                    task.pruneDeadInitStringTable.set(settings.profile != OptimizationProfile.DEBUG)
                    task.convertStartToInitialize.set(settings.convertStartToInitialize)
                    task.ensureReactorInitialize.set(extension.ensureReactorInitialize)
                    task.emitSha256.set(extension.emitSha256)
                    task.outputWasmFile.set(outputWasm)
                    task.outputSha256File.set(outputSha256)
                }

                val projectVersion = target.version.toString()
                val abiDescriptorFile = extension.outputDirectory.file(extension.moduleName.map { "$it-abi.json" })
                val reportTask = target.tasks.register("k2wasmReport", K2WasmReportTask::class.java) { task ->
                    task.group = TASK_GROUP
                    task.description = "Prints size, section, import/export, and largest-function breakdown and writes JSON and ABI descriptor."
                    task.dependsOn(selectedBinary.linkTask, optimizeTask)
                    task.moduleName.set(extension.moduleName)
                    task.projectVersion.set(projectVersion)
                    task.outputEntryName.set(extension.bundle.entryName.orElse(extension.outputFileName))
                    task.profileName.set(settings.profile.cliName)
                    task.runtimeTargetName.set(settings.runtimeTarget.cliName)
                    task.componentMode.set(extension.component.enabled)
                    task.rawWasmDirectory.set(selectedBinary.linkTask.flatMap { it.destinationDirectory })
                    task.finalWasmFile.set(optimizeTask.flatMap { it.outputWasmFile })
                    if (extension.dumpIrSizes.get()) {
                        task.irSizesDumpFile.set(irSizesFile)
                    }
                    if (emitSymbolMap) {
                        task.dependsOn(selectedBinary.optimizeTask)
                        task.symbolMapFile.set(symbolMapFile)
                    }
                    if (irEnabled) {
                        task.dependsOn(mainCompileTask)
                        task.sourceMetadataFile.set(sourceMetadataFile)
                    }
                    task.reportJsonFile.set(extension.outputDirectory.file(extension.moduleName.map { "$it-report.json" }))
                    task.reportTextFile.set(extension.outputDirectory.file(extension.moduleName.map { "$it-report.txt" }))
                    task.abiDescriptorFile.set(abiDescriptorFile)
                }

                val verifyEnabled = extension.verify.enabled
                val componentEnabled = extension.component.enabled
                val verifyTask = target.tasks.register("k2wasmVerify", K2WasmVerifyTask::class.java) { task ->
                    task.group = "verification"
                    task.description = "Checks the compiled .wasm against k2wasm ABI/size contracts and runs Chasm 2.5.0 verification."
                    task.onlyIf { verifyEnabled.get() }
                    task.wasmFile.set(optimizeTask.flatMap { it.outputWasmFile })
                    task.profileName.set(settings.profile.cliName)
                    task.strictInDebug.set(extension.contract.strictInDebug)
                    task.requireDocumentedCapabilities.set(extension.contract.requireDocumentedCapabilities)
                    task.enforceFuelBudgets.set(extension.verify.enforceFuelBudgets)
                    task.mockMemoryWrites.set(extension.verify.mockMemoryWrites)
                    task.memoryCaptures.set(extension.verify.memoryCaptures)
                    task.expectedHostCalls.set(extension.verify.expectedHostCalls)
                    if (irEnabled) {
                        task.dependsOn(mainCompileTask)
                        task.sourceMetadataFile.set(sourceMetadataFile)
                    }
                    task.allowedImportModules.set(extension.contract.allowedImportModules)
                    task.allowedImports.set(extension.contract.allowedImports)
                    task.expectedImportSignatures.set(extension.contract.expectedImportSignatures)
                    task.forbiddenImportModules.set(extension.contract.forbiddenImportModules)
                    task.forbiddenImports.set(extension.contract.forbiddenImports)
                    task.requiredExports.set(extension.contract.requiredExports)
                    task.requiredExportSignatures.set(extension.contract.requiredExportSignatures)
                    task.requireMemoryExport.set(extension.contract.requireMemoryExport)
                    task.requireReactorInitialize.set(extension.contract.requireReactorInitialize)
                    task.forbidStartSection.set(extension.contract.forbidStartSection)
                    task.forbidCustomSections.set(extension.contract.forbidCustomSections)
                    task.allowedCustomSections.set(
                        extension.contract.allowedCustomSections.zip(componentEnabled) { user, isComponent ->
                            if (isComponent) user + "component-type:*" else user
                        },
                    )
                    task.forbiddenFeatures.set(
                        extension.contract.forbiddenFeatures.map { user ->
                            user + settings.forbiddenFeatureNames()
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

                val projectLayout = target.layout
                val projectDirFile = projectLayout.projectDirectory.asFile
                val defaultComponentFile = extension.outputDirectory.file(
                    extension.moduleName.map { "$it.component.wasm" },
                )
                val resolvedComponentFile = extension.component.outputFile.orElse(defaultComponentFile)
                val componentizeTask = target.tasks.register("k2wasmComponentize", K2WasmComponentizeTask::class.java) { task ->
                    task.group = TASK_GROUP
                    task.description = "Wraps the optimized core .wasm module into a WebAssembly Component via wasm-tools."
                    task.onlyIf { componentEnabled.get() }
                    task.coreWasmFile.set(optimizeTask.flatMap { it.outputWasmFile })
                    task.witDirectory.set(extension.component.witDirectory)
                    task.witFile.set(extension.component.witFile)
                    task.world.set(extension.component.world)
                    task.encoding.set(extension.component.encoding)
                    task.witFeatures.set(extension.component.witFeatures)
                    task.extraEmbedArgs.set(extension.component.extraEmbedArgs)
                    task.extraNewArgs.set(extension.component.extraNewArgs)
                    task.adapters.set(extension.component.adapters)
                    task.adapterKeys.set(
                        extension.component.adapters.map { entries ->
                            entries.map { entry ->
                                val file = File(entry.adapterPath)
                                val rel = file.relativeToOrNull(projectDirFile)?.invariantSeparatorsPath ?: file.name
                                "${entry.moduleName.orEmpty()}|$rel"
                            }
                        },
                    )
                    task.adapterFiles.from(
                        extension.component.adapters.map { entries ->
                            entries.map { File(it.adapterPath) }
                        },
                    )
                    task.validate.set(extension.component.validate)
                    val defaultFeatures = ComponentPipeline.defaultValidateFeatures(settings)
                    task.validateFeatures.set(
                        extension.component.validateFeatures.map { explicit ->
                            explicit.ifEmpty { defaultFeatures }
                        },
                    )
                    task.wasmToolsExecutable.set(extension.component.wasmToolsExecutable)
                    task.emitSha256.set(extension.component.emitSha256)
                    task.outputComponentFile.set(resolvedComponentFile)
                    task.outputSha256File.set(
                        resolvedComponentFile.map { file ->
                            projectLayout.projectDirectory.file("${file.asFile.absolutePath}.sha256")
                        },
                    )
                }

                val bundleEnabled = extension.bundle.enabled
                val packComponentBinary = extension.component.enabled.get() && extension.component.packComponent.get()
                val packTask = target.tasks.register("k2wasmPack", K2WasmPackTask::class.java) { task ->
                    task.group = TASK_GROUP
                    task.description = "Packages the verified .wasm binary and configured resources into a deterministic ZIP archive."
                    task.onlyIf { bundleEnabled.get() }
                    task.dependsOn(verifyTask)
                    if (packComponentBinary) {
                        task.wasmFile.set(componentizeTask.flatMap { it.outputComponentFile })
                    } else {
                        task.wasmFile.set(optimizeTask.flatMap { it.outputWasmFile })
                    }
                    task.entryName.set(extension.bundle.entryName.orElse(extension.outputFileName))
                    task.compressionLevel.set(extension.bundle.compressionLevel)
                    task.emitSha256.set(extension.bundle.emitSha256)
                    task.includeAbiDescriptor.set(extension.bundle.includeAbiDescriptor)
                    task.abiDescriptorEntryName.set(extension.bundle.abiDescriptorEntryName)
                    if (extension.bundle.includeAbiDescriptor.get()) {
                        task.abiDescriptorFile.set(reportTask.flatMap { it.abiDescriptorFile })
                    }
                    task.forbiddenArchivePrefixes.set(extension.bundle.forbiddenArchivePrefixes)
                    task.sources.set(extension.bundle.sources)
                    task.sourceArchiveKeys.set(
                        extension.bundle.sources.map { entries ->
                            entries.map { entry ->
                                val file = File(entry.sourcePath)
                                val rel = file.relativeToOrNull(projectDirFile)?.invariantSeparatorsPath ?: file.name
                                "${entry.archivePrefix}|$rel"
                            }
                        },
                    )
                    task.sourceFiles.from(
                        extension.bundle.sources.map { entries ->
                            entries.map { File(it.sourcePath) }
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

                target.tasks.register("k2wasmSaveBaseline", K2WasmSaveBaselineTask::class.java) { task ->
                    task.group = TASK_GROUP
                    task.description = "Saves the latest k2wasmReport JSON as the baseline snapshot for k2wasmDiff."
                    task.reportJsonFile.set(reportTask.flatMap { it.reportJsonFile })
                    task.baselineReportFile.set(extension.baselineReportFile)
                }

                target.tasks.register("k2wasmDiff", K2WasmDiffTask::class.java) { task ->
                    task.group = "verification"
                    task.description = "Compares the current build size and ABI against the saved baseline report."
                    task.currentReportFile.set(reportTask.flatMap { it.reportJsonFile })
                    task.baselineReportPath.set(extension.baselineReportFile.map { it.asFile.absolutePath })
                    task.maxRawRegressionBytes.set(extension.maxRawRegressionBytes)
                    task.maxCompressedRegressionBytes.set(extension.maxCompressedRegressionBytes)
                }

                target.tasks.register("k2wasmBuild") { task ->
                    task.group = TASK_GROUP
                    task.description = "Builds, optimizes, verifies, reports, and (if enabled) packs the WebAssembly module."
                    task.dependsOn(optimizeTask, verifyTask, reportTask)
                    if (extension.component.enabled.get()) {
                        task.dependsOn(componentizeTask)
                    }
                    if (extension.bundle.enabled.get()) {
                        task.dependsOn(packTask)
                    }
                }

                if (extension.wireIntoCheck.get() && extension.verify.enabled.get()) {
                    target.tasks.matching { it.name == "check" }.configureEach { checkTask ->
                        checkTask.dependsOn(verifyTask)
                    }
                }
                if (extension.wireIntoCheck.get() && extension.component.enabled.get() && extension.component.wireIntoCheck.get()) {
                    target.tasks.matching { it.name == "check" }.configureEach { checkTask ->
                        checkTask.dependsOn(componentizeTask)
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
        val isMain = kotlinCompilation.name == KotlinCompilation.MAIN_COMPILATION_NAME
        val metadataPathProvider = project.layout.buildDirectory.file("k2wasm/source-abi-metadata.json").map { it.asFile.absolutePath }
        return project.provider {
            val active = extension.ir.enabled.get() && (isMain || extension.ir.applyToTests.get())
            val profile = cliProfileProvider.orNull?.let(OptimizationProfile::parse) ?: extension.profile.get()
            val stripMsgs = extension.ir.stripPreconditionMessages.orNull ?: profile.stripPreconditionMessages
            val stripAsserts = extension.ir.stripAssertions.orNull ?: profile.stripAssertions
            buildList {
                add(SubpluginOption("enabled", active.toString()))
                add(SubpluginOption("stripPreconditionMessages", stripMsgs.toString()))
                add(SubpluginOption("stripAssertions", stripAsserts.toString()))
                add(SubpluginOption("noAllocMode", extension.ir.noAllocMode.get()))
                add(SubpluginOption("forbiddenApiMode", extension.ir.forbiddenApiMode.get()))
                for (prefix in extension.ir.forbiddenApiPrefixes.get()) {
                    add(SubpluginOption("forbiddenApiPrefix", prefix))
                }
                if (isMain && active) {
                    add(SubpluginOption("metadataOutput", metadataPathProvider.get()))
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
        val componentEnabled = extension.component.enabled.get()
        val preservedCustomSections = extension.preserveCustomSections.get() +
            if (componentEnabled) setOf("component-type:*") else emptySet()
        return ResolvedOptimizationSettings(
            profile = profile,
            runtimeTarget = runtimeTarget,
            useTrapsInsteadOfExceptions = trapsInsteadOfExceptions,
            disableArrayRangeChecks = extension.disableArrayRangeChecks.orNull ?: profile.disableArrayRangeChecks,
            disableDebugInfo = extension.disableDebugInfo.orNull ?: profile.disableDebugInfo,
            disableKClassFqn = extension.disableKClassFqn.orNull ?: profile.disableKClassFqn,
            enableTailCalls = extension.enableTailCalls.orNull ?: (profile.enableTailCalls && runtimeTarget.supportsTailCall),
            enableStackSwitching = extension.enableStackSwitching.orNull ?: runtimeTarget.supportsStackSwitching,
            enableSimd = extension.enableSimd.orNull ?: runtimeTarget.supportsSimd,
            enableAdvancedOptimizations = extension.enableAdvancedOptimizations.orNull ?: profile.enableAdvancedOptimizations,
            stripPreconditionMessages = extension.ir.stripPreconditionMessages.orNull ?: profile.stripPreconditionMessages,
            stripAssertions = extension.ir.stripAssertions.orNull ?: profile.stripAssertions,
            stripCustomSections = extension.stripCustomSections.orNull ?: profile.stripCustomSections,
            preserveCustomSections = preservedCustomSections,
            dropComponentModelExports = extension.dropComponentModelExports.orNull ?: (!componentEnabled && profile != OptimizationProfile.DEBUG),
            dropExports = extension.dropExports.get(),
            convertStartToInitialize = extension.convertStartToInitialize.get(),
            closedWorld = extension.closedWorld.orNull ?: profile.closedWorld,
            converge = extension.converge.orNull ?: profile.converge,
            fastMath = extension.fastMath.orNull ?: false,
            ignoreImplicitTraps = extension.ignoreImplicitTraps.orNull ?: false,
            trapsNeverHappen = extension.trapsNeverHappen.orNull ?: (profile != OptimizationProfile.DEBUG && !trapsInsteadOfExceptions),
            extraBinaryenArgs = extension.extraBinaryenArgs.get(),
        )
    }

    companion object {
        private const val TASK_GROUP: String = "k2wasm"
    }
}
