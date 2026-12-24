package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.BinaryenPipeline
import com.xalitoria.k2wasm.core.ComponentPipeline
import com.xalitoria.k2wasm.core.ResolvedOptimizationSettings
import com.xalitoria.k2wasm.core.WasmEntityKind
import com.xalitoria.k2wasm.core.WasmFeatureNames
import com.xalitoria.k2wasm.core.WitBindingsConfig
import com.xalitoria.k2wasm.gradle.tasks.K2WasmComponentizeTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmDiffTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmGenerateWitBindingsTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmOptimizeTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmPackTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmReportTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmSaveBaselineTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmVerifyTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.KotlinTarget
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinMetadataTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.targets.js.KotlinWasmTarget
import org.jetbrains.kotlin.gradle.targets.js.KotlinWasmTargetType
import org.jetbrains.kotlin.gradle.targets.js.dsl.KotlinJsBinaryMode
import org.jetbrains.kotlin.gradle.targets.js.ir.ExecutableWasm
import org.jetbrains.kotlin.gradle.targets.js.ir.KotlinJsIrTarget
import org.jetbrains.kotlin.gradle.targets.js.ir.LibraryWasm
import org.jetbrains.kotlin.gradle.targets.js.ir.WasmBinary
import java.io.File

/**
 * Gradle plugin (`id("com.xalitoria.k2wasm")`) that configures Kotlin/Wasm (`wasmWasi`) with
 * Rust-inspired build profiles, a K2 IR trimming/checking compiler plugin, tuned Binaryen
 * (`wasm-opt`) pipelines, deterministic custom-section stripping, `twiggy`-style size reports,
 * declarative ABI contracts, embedded Chasm 2.5.0 verification with fuel metering, optional
 * Component Model wrapping, and deterministic ZIP bundling.
 *
 * All `k2wasm*` tasks are registered eagerly during plugin application so `tasks.named(...)` works
 * directly in build script bodies, with inputs wired lazily via Gradle [Provider]s.
 */
public class K2WasmPlugin : KotlinCompilerPluginSupportPlugin {

    override fun apply(target: Project) {
        val extension = target.extensions.create(
            "k2wasm",
            K2WasmExtension::class.java,
            target.objects,
            target.layout,
            target.providers,
            target.name,
        )

        if (!target.plugins.hasPlugin("org.jetbrains.kotlin.multiplatform")) {
            target.plugins.apply("org.jetbrains.kotlin.multiplatform")
        }

        target.pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
            val kmp = target.extensions.getByType(KotlinMultiplatformExtension::class.java)
            // Do not create a default wasmWasi() target during apply(): wait until afterEvaluate so
            // custom `kotlin { wasmWasi("server") }` / `k2wasm { targetName = "server" }` or
            // `-Pk2wasm.targetName=...` never leaves behind a stray "wasmWasi" target.

            extension.onEnableJvmTests = {
                if (kmp.targets.none { it.platformType == KotlinPlatformType.jvm }) {
                    kmp.jvm {
                        testRuns.named("test").configure { run ->
                            run.executionTask.configure { it.useJUnitPlatform() }
                        }
                    }
                }
            }

            val settingsProvider: Provider<ResolvedOptimizationSettings> = target.provider { extension.resolveSettings() }
            val projectLayout = target.layout
            val projectDirFile = projectLayout.projectDirectory.asFile
            val projectVersionProvider: Provider<String> = target.provider { target.version.toString() }
            val outputWasm = extension.outputDirectory.file(extension.outputFileName)
            val abiDescriptorFile = extension.outputDirectory.file(extension.moduleName.map { "$it-abi.json" })
            val defaultComponentFile = extension.outputDirectory.file(extension.moduleName.map { "$it.component.wasm" })
            val resolvedComponentFile = extension.component.outputFile.orElse(defaultComponentFile)
            val defaultArchive = extension.outputDirectory.file(
                extension.moduleName.zip(projectVersionProvider) { name, ver -> "$name-$ver.zip" },
            )
            val resolvedArchive = extension.bundle.outputFile.orElse(defaultArchive)

            val verifyEnabled = extension.verify.enabled
            val componentEnabled = extension.component.enabled
            val generateBindingsEnabled = extension.component.generateBindings
            val preserveComponentTypes = extension.component.preserveComponentTypeSections
            val bundleEnabled = extension.bundle.enabled
            val packedAsComponentProvider: Provider<Boolean> =
                componentEnabled.zip(extension.component.packComponent) { c, p -> c && p }
            val defaultEntryName: Provider<String> = packedAsComponentProvider.flatMap { isComp ->
                if (isComp) resolvedComponentFile.map { it.asFile.name } else extension.outputFileName
            }
            val effectiveEntryName: Provider<String> = extension.bundle.entryName.orElse(defaultEntryName)
            val reportEntryName: Provider<String> = bundleEnabled.flatMap { isBundled ->
                if (isBundled) effectiveEntryName else defaultEntryName
            }

            val resolvedWasmToolsProvider: Provider<String> =
                extension.component.effectiveWasmToolsExecutable.map { resolveExecutablePath(it, projectDirFile) }
            val wasmToolsVersionProvider: Provider<String> = target.providers.of(ToolVersionValueSource::class.java) { spec ->
                spec.parameters.executable.set(resolvedWasmToolsProvider)
            }

            // Register all tasks eagerly so tasks.named("k2wasm*") works in build script bodies.
            val generateWitBindingsTask = target.tasks.register("k2wasmGenerateWitBindings", K2WasmGenerateWitBindingsTask::class.java) { task ->
                task.group = TASK_GROUP
                task.description = "Generates Kotlin/Wasm Canonical ABI bindings from the configured WIT definition."
                task.onlyIf { generateBindingsEnabled.get() }
                task.witDirectory.set(extension.component.witDirectory)
                task.witFile.set(extension.component.witFile)
                task.world.set(extension.component.world)
                task.encoding.set(extension.component.encoding.orElse("utf8"))
                task.packageName.set(extension.component.bindingsPackage)
                task.exportImpls.set(extension.component.exportImpls)
                task.outputDirectory.set(extension.component.bindingsOutputDirectory)
            }

            val optimizeTask = target.tasks.register("k2wasmOptimize", K2WasmOptimizeTask::class.java) { task ->
                task.group = TASK_GROUP
                task.description = "Produces the clean, stripped, deterministic .wasm binary for the active k2wasm profile."
                task.expectedWasmFileName.set(extension.moduleName.map { "$it.wasm" })
                task.stripCustomSections.set(settingsProvider.map { it.stripCustomSections })
                task.preserveCustomSections.set(settingsProvider.map { it.preserveCustomSections })
                task.dropExports.set(settingsProvider.map { it.effectiveDropExports() })
                task.pruneDeadInitStringTable.set(settingsProvider.map { !it.isDebug })
                task.convertStartToInitialize.set(settingsProvider.map { it.convertStartToInitialize })
                task.ensureReactorInitialize.set(settingsProvider.map { it.ensureReactorInitialize })
                task.initializeExportName.set(extension.verify.initializeExportName)
                task.extraPasses.set(extension.extraBinaryPasses)
                task.extraPassCount.set(extension.extraBinaryPasses.map { it.size })
                task.outputs.doNotCacheIf("Custom binary passes are configured") {
                    (it as K2WasmOptimizeTask).extraPasses.get().isNotEmpty()
                }
                task.outputs.upToDateWhen {
                    (it as K2WasmOptimizeTask).extraPasses.get().isEmpty()
                }
                task.emitSha256.set(extension.emitSha256)
                task.outputWasmFile.set(outputWasm)
            }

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
                task.adapterFiles.from(extension.component.trackedAdapterFiles)
                task.validate.set(extension.component.validate)
                task.validateFeatures.set(
                    extension.component.validateFeatures.zip(settingsProvider) { explicit, settings ->
                        explicit.ifEmpty { ComponentPipeline.defaultValidateFeatures(settings) }
                    },
                )
                task.wasmToolsExecutable.set(resolvedWasmToolsProvider)
                task.emitSha256.set(extension.component.emitSha256)
                task.outputComponentFile.set(resolvedComponentFile)
            }

            val reportTask = target.tasks.register("k2wasmReport", K2WasmReportTask::class.java) { task ->
                task.group = TASK_GROUP
                task.description = "Prints size, section, import/export, and largest-function breakdown and writes JSON and ABI descriptor."
                task.dependsOn(optimizeTask)
                task.moduleName.set(extension.moduleName)
                task.projectVersion.set(projectVersionProvider)
                task.outputEntryName.set(reportEntryName)
                task.profileName.set(settingsProvider.map { it.profileSpec.cliName })
                task.debugProfile.set(settingsProvider.map { it.isDebug })
                task.trapsInsteadOfExceptions.set(settingsProvider.map { it.useTrapsInsteadOfExceptions })
                task.runtimeTargetName.set(settingsProvider.map { it.targetSpec.cliName })
                task.componentMode.set(componentEnabled)
                task.packedAsComponent.set(packedAsComponentProvider)
                task.extraBloatHintRules.set(extension.extraBloatHintRules)
                task.extraBloatHintRuleCount.set(extension.extraBloatHintRules.map { it.size })
                task.outputs.doNotCacheIf("Custom bloat hint rules are configured") {
                    (it as K2WasmReportTask).extraBloatHintRules.get().isNotEmpty()
                }
                task.outputs.upToDateWhen {
                    (it as K2WasmReportTask).extraBloatHintRules.get().isEmpty()
                }
                task.finalWasmFile.set(optimizeTask.flatMap { it.outputWasmFile })
                task.reportJsonFile.set(extension.outputDirectory.file(extension.moduleName.map { "$it-report.json" }))
                task.reportTextFile.set(extension.outputDirectory.file(extension.moduleName.map { "$it-report.txt" }))
                task.abiDescriptorFile.set(abiDescriptorFile)
            }

            val verifyTask = target.tasks.register("k2wasmVerify", K2WasmVerifyTask::class.java) { task ->
                task.group = "verification"
                task.description = "Checks the compiled .wasm against k2wasm ABI/size contracts and runs Chasm 2.5.0 verification."
                task.onlyIf { verifyEnabled.get() }
                task.wasmFile.set(optimizeTask.flatMap { it.outputWasmFile })
                task.profileName.set(settingsProvider.map { it.profileSpec.cliName })
                task.debugProfile.set(settingsProvider.map { it.isDebug })
                task.strictInDebug.set(extension.contract.strictInDebug)
                task.requireDocumentedCapabilities.set(extension.contract.requireDocumentedCapabilities)
                task.allowIncompleteFeatureScan.set(extension.contract.allowIncompleteFeatureScan)
                task.customRules.set(extension.contract.customRules)
                task.customRuleCount.set(extension.contract.customRules.map { it.size })
                task.enforceFuelBudgets.set(extension.verify.enforceFuelBudgets)
                task.failOnUnusedMocks.set(extension.verify.failOnUnusedMocks)
                task.customHostImports.set(extension.verify.customHostImports)
                task.customHostImportNames.set(extension.verify.customHostImports.keySet())
                task.outputs.doNotCacheIf("Custom contract rules or host imports are configured") {
                    val verify = it as K2WasmVerifyTask
                    verify.customRules.get().isNotEmpty() || verify.customHostImports.get().isNotEmpty()
                }
                task.outputs.upToDateWhen {
                    val verify = it as K2WasmVerifyTask
                    verify.customRules.get().isEmpty() && verify.customHostImports.get().isEmpty()
                }
                task.mockMemoryWrites.set(extension.verify.mockMemoryWrites)
                task.memoryCaptures.set(extension.verify.memoryCaptures)
                task.expectedHostCalls.set(extension.verify.expectedHostCalls)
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
                    extension.contract.allowedCustomSections
                        .zip(componentEnabled) { user, isComp -> user to isComp }
                        .zip(preserveComponentTypes) { [user, isComp], preserve ->
                            if (isComp && preserve) user + "component-type:*" else user
                        },
                )
                task.forbiddenFeatures.set(
                    extension.contract.forbiddenFeatures.zip(settingsProvider) { user, settings ->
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
                task.autoProvisionImportedMemory.set(extension.verify.autoProvisionImportedMemory)
                task.fuelBudgetPerCall.set(extension.verify.fuelBudgetPerCall)
                task.memoryExportName.set(extension.verify.memoryExportName)
                task.initializeExportName.set(extension.verify.initializeExportName)
                task.mockI32Returns.set(extension.verify.mockI32Returns)
                task.mockI64Returns.set(extension.verify.mockI64Returns)
                task.mockF32Returns.set(extension.verify.mockF32Returns)
                task.mockF64Returns.set(extension.verify.mockF64Returns)
                task.mockVoidImports.set(extension.verify.mockVoidImports)
                task.smokeCalls.set(extension.verify.smokeCalls)
                task.verificationSummaryFile.set(extension.outputDirectory.file(extension.moduleName.map { "$it-verify.txt" }))
            }

            val packTask = target.tasks.register("k2wasmPack", K2WasmPackTask::class.java) { task ->
                task.group = TASK_GROUP
                task.description = "Packages the verified .wasm binary and configured resources into a deterministic ZIP archive."
                task.onlyIf { bundleEnabled.get() }
                task.dependsOn(verifyTask)
                task.entryName.set(effectiveEntryName)
                task.compressionLevel.set(extension.bundle.compressionLevel)
                task.emitSha256.set(extension.bundle.emitSha256)
                task.includeAbiDescriptor.set(extension.bundle.includeAbiDescriptor)
                task.abiDescriptorEntryName.set(extension.bundle.abiDescriptorEntryName)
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
                task.sourceFiles.from(extension.bundle.trackedFiles)
                task.outputArchiveFile.set(resolvedArchive)
            }

            val saveBaselineTask = target.tasks.register("k2wasmSaveBaseline", K2WasmSaveBaselineTask::class.java) { task ->
                task.group = TASK_GROUP
                task.description = "Saves the latest k2wasmReport JSON as the baseline snapshot for k2wasmDiff."
                task.reportJsonFile.set(reportTask.flatMap { it.reportJsonFile })
                task.baselineReportFile.set(extension.effectiveBaselineReportFile)
            }

            target.tasks.register("k2wasmDiff", K2WasmDiffTask::class.java) { task ->
                task.group = "verification"
                task.description = "Compares the current build size and ABI against the saved baseline report."
                task.mustRunAfter(saveBaselineTask)
                task.currentReportFile.set(reportTask.flatMap { it.reportJsonFile })
                task.baselineReportFile.set(extension.effectiveBaselineReportFile)
                task.baselineReportFiles.from(extension.effectiveBaselineReportFile)
                task.maxRawRegressionBytes.set(extension.maxRawRegressionBytes)
                task.maxCompressedRegressionBytes.set(extension.maxCompressedRegressionBytes)
            }

            val buildTask = target.tasks.register("k2wasmBuild") { task ->
                task.group = TASK_GROUP
                task.description = "Builds, optimizes, verifies, reports, and (if enabled) packs the WebAssembly module."
                task.dependsOn(optimizeTask, verifyTask, reportTask)
            }

            // Finalize KMP target/binary-dependent links once the build script configures the extension.
            target.afterEvaluate {
                validateConfiguration(target, extension)
                val settings = settingsProvider.get()
                val configuredTargetName = resolveWasiTargetName(kmp, extension)
                extension.adoptedTargetName.set(configuredTargetName)
                @OptIn(ExperimentalWasmDsl::class)
                val wasmTarget = when (val existingTarget = kmp.targets.findByName(configuredTargetName)) {
                    null -> kmp.wasmWasi(configuredTargetName)
                    is KotlinJsIrTarget if existingTarget.wasmTargetType == KotlinWasmTargetType.WASI -> existingTarget
                    else -> throw GradleException(
                        "Invalid k2wasm configuration: target '$configuredTargetName' is not a Kotlin/Wasm WASI target " +
                            "(found platformType=${existingTarget.platformType}).",
                    )
                }

                // Configure wasmtime() only if enabled and the user did not already attach a runner (e.g. nodejs()).
                if (extension.effectiveConfigureWasmtimeTestRunner.get() && wasmTarget is KotlinWasmTarget && wasmTarget.subTargets.isEmpty()) {
                    @OptIn(ExperimentalWasmDsl::class)
                    wasmTarget.wasmtime()
                }

                if (extension.autoOptInWasmInterop.get()) {
                    val mainSs = "${configuredTargetName}Main"
                    val testSs = "${configuredTargetName}Test"
                    kmp.sourceSets.matching { it.name == mainSs || it.name == testSs }.configureEach { ss ->
                        ss.languageSettings.optIn("kotlin.wasm.ExperimentalWasmInterop")
                    }
                }

                if (extension.addRuntimeDependency.get()) {
                    attachRuntimeDependency(target, kmp, configuredTargetName)
                }

                if (generateBindingsEnabled.get()) {
                    kmp.sourceSets.named("${configuredTargetName}Main").configure { ss ->
                        ss.kotlin.srcDir(generateWitBindingsTask.flatMap { it.outputDirectory })
                    }
                }

                val binaryKind = extension.binaryKind.get()
                val desiredMode = if (settings.isDebug) {
                    KotlinJsBinaryMode.DEVELOPMENT
                } else {
                    KotlinJsBinaryMode.PRODUCTION
                }
                when (binaryKind) {
                    WasmBinaryKind.LIBRARY -> {
                        if (wasmTarget.binaries.none { it is LibraryWasm && it.mode == desiredMode }) {
                            wasmTarget.binaries.library()
                        }
                    }
                    WasmBinaryKind.EXECUTABLE -> {
                        if (wasmTarget.binaries.none { it is ExecutableWasm && it.mode == desiredMode }) {
                            wasmTarget.binaries.executable()
                        }
                    }
                }

                val selectedBinary = wasmTarget.binaries
                    .filterIsInstance<WasmBinary>()
                    .firstOrNull { binary ->
                        binary.mode == desiredMode && when (binaryKind) {
                            WasmBinaryKind.LIBRARY -> binary is LibraryWasm
                            WasmBinaryKind.EXECUTABLE -> binary is ExecutableWasm
                        }
                    }
                    ?: throw GradleException(
                        "k2wasm could not find a $desiredMode ${binaryKind.name.lowercase()} binary on target '$configuredTargetName'.",
                    )

                val useBinaryen = extension.runBinaryen.get() && !settings.isDebug
                if (extension.runBinaryen.get() && settings.isDebug &&
                    (extension.extraBinaryenArgs.get().isNotEmpty() || extension.customBinaryenArgs.get().isNotEmpty())
                ) {
                    target.logger.warn(
                        "[k2wasm] 'debug' profile skips Binaryen wasm-opt, so extraBinaryenArgs/customBinaryenArgs will not run. " +
                            "Use a non-debug profile (e.g. 'balanced') to run wasm-opt.",
                    )
                }

                if (extension.verify.runChasm.get()) {
                    if (settings.enableStackSwitching) {
                        target.logger.warn(
                            "[k2wasm] enableStackSwitching = true with verify.runChasm = true: Chasm 2.5.0 does not execute stack-switching. " +
                                "Set verify.runChasm = false if your binary emits stack-switching instructions.",
                        )
                    }
                    if (settings.enableThreads || settings.enableMemory64) {
                        target.logger.warn(
                            "[k2wasm] enableThreads/enableMemory64 enabled with verify.runChasm = true: Chasm 2.5.0 rejects threads/memory64 modules. " +
                                "Set verify.runChasm = false if your binary emits those features.",
                        )
                    }
                }
                if (extension.customBinaryenArgs.get().isNotEmpty() && extension.extraBinaryenArgs.get().isNotEmpty()) {
                    target.logger.warn(
                        "[k2wasm] Both customBinaryenArgs and extraBinaryenArgs are set; extraBinaryenArgs is ignored when customBinaryenArgs replaces the pipeline.",
                    )
                }
                if (extension.effectiveSymbolMap.get() && !useBinaryen) {
                    target.logger.warn(
                        "[k2wasm] emitSymbolMap = true is ignored because Binaryen is skipped (runBinaryen=${extension.runBinaryen.get()}, isDebug=${settings.isDebug}).",
                    )
                }
                if (extension.cliProfile.isPresent && extension.customProfileSpec.isPresent) {
                    target.logger.warn(
                        "[k2wasm] CLI -Pk2wasm.profile='${extension.cliProfile.get().cliName}' overrides DSL customProfileSpec (CLI > DSL > default).",
                    )
                }
                if (extension.cliRuntimeTarget.isPresent && extension.customTargetSpec.isPresent) {
                    target.logger.warn(
                        "[k2wasm] CLI -Pk2wasm.target='${extension.cliRuntimeTarget.get().cliName}' overrides DSL customTargetSpec (CLI > DSL > default).",
                    )
                }

                val emitSymbolMap = extension.effectiveSymbolMap.get() && useBinaryen
                val symbolMapFile = extension.outputDirectory.file(extension.moduleName.map { "$it.sym" }).get().asFile
                val intermediatesDir = "intermediates/k2wasm/$configuredTargetName"
                val sourceMetadataFile = projectLayout.buildDirectory.file("$intermediatesDir/main/source-abi-metadata.json").get().asFile
                val fragmentsDir = projectLayout.buildDirectory.dir("$intermediatesDir/main/abi-fragments").get().asFile
                val irEnabled = extension.ir.enabled.get()
                val mainCompileTask = wasmTarget.compilations
                    .getByName(KotlinCompilation.MAIN_COMPILATION_NAME)
                    .compileTaskProvider
                if (irEnabled) {
                    mainCompileTask.configure { compileTask ->
                        compileTask.outputs.file(sourceMetadataFile).optional()
                        compileTask.localState.register(fragmentsDir)
                    }
                }

                val irSizesFile = projectLayout.buildDirectory.file("$intermediatesDir/ir-declaration-sizes.txt").get().asFile
                val dumpIrSizes = extension.dumpIrSizes.get()
                val linkCompilerArgs = BinaryenPipeline.kotlinLinkCompilerArgs(
                    settings = settings,
                    declarationSizesDumpPath = if (dumpIrSizes) irSizesFile.absolutePath else null,
                    keepDebugNamesForSymbolMap = emitSymbolMap,
                )
                selectedBinary.linkTask.configure { linkTask ->
                    linkTask.compilerOptions.moduleName.set(extension.moduleName)
                    if (linkCompilerArgs.isNotEmpty()) {
                        linkTask.compilerOptions.freeCompilerArgs.addAll(linkCompilerArgs)
                    }
                    if (dumpIrSizes) {
                        linkTask.outputs.file(irSizesFile).optional()
                        linkTask.doFirst { irSizesFile.parentFile.mkdirs() }
                    }
                }

                val resolvedExplicitWasmOpt: Provider<String> =
                    extension.effectiveWasmOptExecutable.map { resolveExecutablePath(it, projectDirFile) }
                val explicitWasmOpt = resolvedExplicitWasmOpt.orNull
                if (useBinaryen) {
                    val baseArgs = BinaryenPipeline.wasmOptArgs(settings)
                    val wasmOptArgs = if (emitSymbolMap) {
                        baseArgs + "--symbolmap=${symbolMapFile.absolutePath}"
                    } else {
                        baseArgs
                    }
                    selectedBinary.optimizeTask.configure { binTask ->
                        if (explicitWasmOpt != null) {
                            binTask.executable = explicitWasmOpt
                        }
                        binTask.binaryenArguments.set(wasmOptArgs)
                        if (emitSymbolMap) {
                            binTask.outputs.file(symbolMapFile)
                            binTask.doFirst { symbolMapFile.parentFile.mkdirs() }
                        }
                    }
                }

                optimizeTask.configure { task ->
                    if (extension.extraBinaryPasses.get().isNotEmpty()) {
                        task.notCompatibleWithConfigurationCache("k2wasm.extraBinaryPasses contains custom WasmBinaryPass callbacks.")
                    }
                    if (useBinaryen) {
                        val resolvedWasmOptProvider: Provider<String> = resolvedExplicitWasmOpt
                            .orElse(selectedBinary.optimizeTask.map { it.executable.orEmpty() })
                        val wasmOptVersionProvider: Provider<String> = target.providers.of(ToolVersionValueSource::class.java) { spec ->
                            spec.parameters.executable.set(resolvedWasmOptProvider)
                        }
                        task.dependsOn(selectedBinary.optimizeTask)
                        task.inputDirectory.set(selectedBinary.optimizeTask.flatMap { it.outputDirectory })
                        task.wasmOptExecutable.set(resolvedWasmOptProvider)
                        task.wasmOptVersion.set(wasmOptVersionProvider)
                        task.postPruneArgs.set(BinaryenPipeline.postPruneCleanupArgs(settings))
                    } else {
                        task.dependsOn(selectedBinary.linkTask)
                        task.inputDirectory.set(selectedBinary.linkTask.flatMap { it.destinationDirectory })
                        task.postPruneArgs.set(emptyList())
                    }
                    if (extension.emitSha256.get()) {
                        task.outputSha256File.set(extension.outputDirectory.file(extension.outputFileName.map { "$it.sha256" }))
                    }
                }

                val isComponentEnabled = componentEnabled.get()
                componentizeTask.configure { task ->
                    if (isComponentEnabled) {
                        task.wasmToolsVersion.set(wasmToolsVersionProvider)
                    }
                    if (extension.component.emitSha256.get()) {
                        task.outputSha256File.set(
                            resolvedComponentFile.map { file ->
                                projectLayout.projectDirectory.file("${file.asFile.absolutePath}.sha256")
                            },
                        )
                    }
                }
                reportTask.configure { task ->
                    if (extension.extraBloatHintRules.get().isNotEmpty()) {
                        task.notCompatibleWithConfigurationCache("k2wasm.extraBloatHintRules contains custom BloatHintRule callbacks.")
                    }
                    task.dependsOn(selectedBinary.linkTask)
                    task.rawWasmDirectory.set(selectedBinary.linkTask.flatMap { it.destinationDirectory })
                    if (dumpIrSizes) {
                        task.irSizesDumpFiles.from(irSizesFile)
                        task.irSizesDumpFiles.builtBy(selectedBinary.linkTask)
                    }
                    if (emitSymbolMap) {
                        task.dependsOn(selectedBinary.optimizeTask)
                        task.symbolMapFile.set(symbolMapFile)
                    }
                    if (irEnabled) {
                        task.sourceMetadataFiles.from(sourceMetadataFile)
                        task.sourceMetadataFiles.builtBy(mainCompileTask)
                    }
                    if (isComponentEnabled) {
                        task.componentWasmFile.set(componentizeTask.flatMap { it.outputComponentFile })
                    }
                }

                verifyTask.configure { task ->
                    if (extension.contract.customRules.get().isNotEmpty() || extension.verify.customHostImports.get().isNotEmpty()) {
                        task.notCompatibleWithConfigurationCache("k2wasm verify/contract contains custom rule or CustomHostImport callbacks.")
                    }
                    if (irEnabled) {
                        task.sourceMetadataFiles.from(sourceMetadataFile)
                        task.sourceMetadataFiles.builtBy(mainCompileTask)
                    }
                }

                val packComponentBinary = isComponentEnabled && extension.component.packComponent.get()
                packTask.configure { task ->
                    if (packComponentBinary) {
                        task.wasmFile.set(componentizeTask.flatMap { it.outputComponentFile })
                    } else {
                        task.wasmFile.set(optimizeTask.flatMap { it.outputWasmFile })
                    }
                    if (extension.bundle.includeAbiDescriptor.get()) {
                        task.abiDescriptorFile.set(reportTask.flatMap { it.abiDescriptorFile })
                    }
                    if (extension.bundle.emitSha256.get()) {
                        task.outputSha256File.set(
                            resolvedArchive.map { archive ->
                                projectLayout.projectDirectory.file("${archive.asFile.absolutePath}.sha256")
                            },
                        )
                    }
                }

                buildTask.configure { task ->
                    if (isComponentEnabled) task.dependsOn(componentizeTask)
                    if (bundleEnabled.get()) task.dependsOn(packTask)
                }

                if (extension.wireIntoCheck.get() && verifyEnabled.get()) {
                    target.tasks.matching { it.name == "check" }.configureEach { checkTask ->
                        checkTask.dependsOn(verifyTask)
                    }
                }
                if (extension.wireIntoCheck.get() && isComponentEnabled && extension.component.wireIntoCheck.get()) {
                    target.tasks.matching { it.name == "check" }.configureEach { checkTask ->
                        checkTask.dependsOn(componentizeTask)
                    }
                }
            }
        }
    }

    private fun validateConfiguration(project: Project, extension: K2WasmExtension) {
        try {
            validateDiagnosticMode("ir.noAllocMode", extension.ir.noAllocMode.get())
            validateDiagnosticMode("ir.forbiddenApiMode", extension.ir.forbiddenApiMode.get())
            extension.component.encoding.orNull?.takeIf { it.isNotBlank() }?.let(ComponentPipeline::normalizeEncoding)
            if (extension.component.generateBindings.get()) {
                val hasWitDir = extension.component.witDirectory.isPresent
                val hasWitFile = extension.component.witFile.isPresent
                require(hasWitDir || hasWitFile) {
                    "component.generateBindings = true requires component.wit(...) (either witFile or witDirectory)."
                }
                require(!(hasWitDir && hasWitFile)) {
                    "component.generateBindings cannot set both witDirectory and witFile; choose one."
                }
                val pkg = extension.component.bindingsPackage.orNull
                require(!pkg.isNullOrBlank()) {
                    "component.generateBindings = true requires component.bindingsPackage (or component.generateBindings(\"com.example.bindings\"))."
                }
                WitBindingsConfig(
                    packageName = pkg,
                    world = extension.component.world.orNull,
                    encoding = extension.component.encoding.orNull?.takeIf { it.isNotBlank() } ?: "utf8",
                    exportImpls = extension.component.exportImpls.get(),
                )
            }
            for (feature in extension.contract.forbiddenFeatures.get()) {
                WasmFeatureNames.validate(feature)
            }
            for (kindRaw in extension.contract.requiredExports.get().values) {
                WasmEntityKind.parseOrWildcard(kindRaw)
            }
            extension.contract.maxRawBytes.orNull?.let { require(it >= 0L) { "contract.maxRawBytes must be >= 0 (got $it)." } }
            extension.contract.maxCompressedBytes.orNull?.let { require(it >= 0L) { "contract.maxCompressedBytes must be >= 0 (got $it)." } }
            extension.contract.maxInitialMemoryPages.orNull?.let { require(it >= 0L) { "contract.maxInitialMemoryPages must be >= 0 (got $it)." } }
            extension.contract.maxInitFuel.orNull?.let { require(it >= 0L) { "contract.maxInitFuel must be >= 0 (got $it)." } }
            require(extension.verify.fuelBudgetPerCall.get() > 0L) {
                "verify.fuelBudgetPerCall must be > 0 (got ${extension.verify.fuelBudgetPerCall.get()})."
            }
            require(extension.bundle.compressionLevel.get() in 0..9) {
                "bundle.compressionLevel must be in 0..9 (got ${extension.bundle.compressionLevel.get()})."
            }
        } catch (e: IllegalArgumentException) {
            throw GradleException("Invalid k2wasm configuration: ${e.message}", e)
        }

        if (!extension.ir.enabled.get()) {
            if (extension.contract.requireDocumentedCapabilities.get()) {
                throw GradleException(
                    "Invalid k2wasm configuration: contract.requireDocumentedCapabilities = true requires ir.enabled = true " +
                        "so the compiler plugin can collect @WasmCapability metadata.",
                )
            }
            if (extension.verify.enabled.get() && extension.verify.enforceFuelBudgets.get()) {
                project.logger.warn(
                    "[k2wasm] ir.enabled = false while verify.enforceFuelBudgets = true: " +
                        "@WasmFuelBudget annotations will not be collected or enforced unless ir.enabled = true.",
                )
            }
        }
    }

    private fun attachRuntimeDependency(project: Project, kmp: KotlinMultiplatformExtension, wasiTargetName: String) {
        val notation = "${K2WasmBuildInfo.GROUP}:${K2WasmBuildInfo.RUNTIME_ARTIFACT}:${K2WasmBuildInfo.VERSION}"
        val concreteTargets = kmp.targets.filterNot { it is KotlinMetadataTarget }
        val unsupported = concreteTargets.filterNot(::isRuntimeSupportedTarget)
        if (unsupported.isEmpty()) {
            kmp.sourceSets.named("commonMain").configure { sourceSet ->
                sourceSet.dependencies { implementation(notation) }
            }
        } else {
            val supportedNames = concreteTargets.filter(::isRuntimeSupportedTarget).map { "${it.name}Main" }.toSet()
            for (ssName in supportedNames + "${wasiTargetName}Main") {
                kmp.sourceSets.matching { it.name == ssName }.configureEach { sourceSet ->
                    sourceSet.dependencies { implementation(notation) }
                }
            }
            project.logger.info(
                "[k2wasm] Added k2wasm-runtime to supported target source sets ($supportedNames) instead of commonMain " +
                    "because target(s) ${unsupported.map { it.name }} are not published by k2wasm-runtime.",
            )
        }
    }

    private fun isRuntimeSupportedTarget(target: KotlinTarget): Boolean = when (target.platformType) {
        KotlinPlatformType.jvm -> true
        KotlinPlatformType.wasm -> {
            val wasmType = (target as? KotlinJsIrTarget)?.wasmTargetType
            wasmType == KotlinWasmTargetType.WASI || wasmType == KotlinWasmTargetType.JS
        }
        KotlinPlatformType.native -> {
            val konanName = (target as? KotlinNativeTarget)?.konanTarget?.name
            konanName in SUPPORTED_NATIVE_TARGETS
        }
        else -> false
    }

    private fun resolveExecutablePath(configured: String, projectDir: File): String {
        val trimmed = configured.trim()
        if (trimmed.isEmpty()) return trimmed
        if ('/' !in trimmed && '\\' !in trimmed) return trimmed
        val file = File(trimmed)
        return if (file.isAbsolute) file.absolutePath else File(projectDir, trimmed).absolutePath
    }

    private fun resolveWasiTargetName(kmp: KotlinMultiplatformExtension, extension: K2WasmExtension): String {
        extension.cliTargetName.orNull?.let { return it }
        extension.targetName.orNull?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val existingWasi = kmp.targets.filterIsInstance<KotlinJsIrTarget>()
            .firstOrNull { it.wasmTargetType == KotlinWasmTargetType.WASI }
        return existingWasi?.name ?: "wasmWasi"
    }

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean {
        val wasmTarget = kotlinCompilation.target as? KotlinJsIrTarget ?: return false
        if (wasmTarget.wasmTargetType != KotlinWasmTargetType.WASI) return false
        val project = kotlinCompilation.target.project
        val extension = project.extensions.findByType(K2WasmExtension::class.java) ?: return false
        val kmp = project.extensions.findByType(KotlinMultiplatformExtension::class.java) ?: return false
        return wasmTarget.name == resolveWasiTargetName(kmp, extension)
    }

    override fun applyToCompilation(kotlinCompilation: KotlinCompilation<*>): Provider<List<SubpluginOption>> {
        val project = kotlinCompilation.target.project
        val extension = project.extensions.getByType(K2WasmExtension::class.java)
        val targetName = kotlinCompilation.target.name
        val compilationName = kotlinCompilation.name
        val isMain = compilationName == KotlinCompilation.MAIN_COMPILATION_NAME
        val baseDir = "intermediates/k2wasm/$targetName/$compilationName"
        val metadataPathProvider = project.layout.buildDirectory.file("$baseDir/source-abi-metadata.json").map { it.asFile.absolutePath }
        val fragmentsDirProvider = project.layout.buildDirectory.dir("$baseDir/abi-fragments").map { it.asFile.absolutePath }
        return project.provider {
            val active = extension.ir.enabled.get() && (isMain || extension.ir.applyToTests.get())
            val settings = extension.resolveSettings()
            buildList {
                add(SubpluginOption("enabled", active.toString()))
                add(SubpluginOption("stripPreconditionMessages", settings.stripPreconditionMessages.toString()))
                add(SubpluginOption("stripAssertions", settings.stripAssertions.toString()))
                add(SubpluginOption("noAllocMode", validateDiagnosticMode("ir.noAllocMode", extension.ir.noAllocMode.get())))
                add(SubpluginOption("forbiddenApiMode", validateDiagnosticMode("ir.forbiddenApiMode", extension.ir.forbiddenApiMode.get())))
                for (prefix in extension.ir.forbiddenApiPrefixes.get()) {
                    add(SubpluginOption("forbiddenApiPrefix", prefix))
                }
                for (prefix in extension.ir.allocatingApiPrefixes.get()) {
                    add(SubpluginOption("allocatingApiPrefix", prefix))
                }
                if (isMain && active) {
                    add(SubpluginOption("metadataOutput", metadataPathProvider.get()))
                    add(SubpluginOption("metadataFragmentsDir", fragmentsDirProvider.get()))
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

    private companion object {
        private const val TASK_GROUP: String = "k2wasm"
        private val SUPPORTED_NATIVE_TARGETS: Set<String> = setOf(
            "linux_x64",
            "linux_arm64",
            "macos_arm64",
            "ios_arm64",
            "ios_simulator_arm64",
            "ios_x64",
            "mingw_x64",
        )
    }
}
