package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.ContractViolation
import com.xalitoria.k2wasm.core.OptimizationProfile
import com.xalitoria.k2wasm.core.WasmBinaryFormat
import com.xalitoria.k2wasm.core.WasmBinaryInspector
import com.xalitoria.k2wasm.core.WasmRuntimeTarget
import com.xalitoria.k2wasm.gradle.tasks.K2WasmComponentizeTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmGenerateWitBindingsTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmOptimizeTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmPackTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmReportTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmVerifyTask
import org.gradle.api.GradleException
import org.gradle.api.ProjectConfigurationException
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.testfixtures.ProjectBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class K2WasmPluginTest {
    @Test
    fun `applies KMP wasmWasi and exposes k2wasm extension with expected defaults`() {
        val project = ProjectBuilder.builder().withName("demo-plugin").build()
        project.pluginManager.apply("com.xalitoria.k2wasm")

        assertTrue(project.pluginManager.hasPlugin("org.jetbrains.kotlin.multiplatform"))
        val extension = project.extensions.findByType(K2WasmExtension::class.java)
        assertNotNull(extension)
        assertEquals("demo-plugin", extension.moduleName.get())
        assertEquals("demo-plugin.wasm", extension.outputFileName.get())
        assertEquals(OptimizationProfile.TINY, extension.profile.get())
        assertEquals(WasmRuntimeTarget.PORTABLE_WASM_3, extension.runtimeTarget.get())
        assertEquals(WasmBinaryKind.LIBRARY, extension.binaryKind.get())
        assertTrue(extension.addRuntimeDependency.get())
        assertTrue(extension.runBinaryen.get())
        assertTrue(extension.verify.enabled.get())
        assertTrue(extension.verify.runChasm.get())
        assertTrue(extension.autoOptInWasmInterop.get())
        assertTrue(extension.verify.enforceFuelBudgets.get())
    }

    @Test
    fun `supports zero-import string setters, strictReactor preset, and enableJvmTests`() {
        val project = ProjectBuilder.builder().withName("dsl-plugin").build()
        project.pluginManager.apply("com.xalitoria.k2wasm")
        val extension = project.extensions.getByType(K2WasmExtension::class.java)

        extension.profile("ultra-tiny")
        extension.runtimeTarget("chasm")
        extension.binaryKind("reactor")
        extension.strictReactor(requireInitialize = true)
        extension.enableJvmTests()

        assertEquals(OptimizationProfile.ULTRA_TINY, extension.profile.get())
        assertEquals(WasmRuntimeTarget.CHASM, extension.runtimeTarget.get())
        assertEquals(WasmBinaryKind.LIBRARY, extension.binaryKind.get())
        assertTrue(extension.convertStartToInitialize.get())
        assertTrue(extension.ensureReactorInitialize.get())
        assertTrue(extension.contract.forbidStartSection.get())
        assertTrue(extension.contract.forbidCustomSections.get())
        assertTrue(extension.contract.requireReactorInitialize.get())
        assertTrue(project.tasks.names.contains("jvmTest"))
    }

    @Test
    fun `supports import signature DSL and outbound smoke call expectations`() {
        val project = ProjectBuilder.builder().withName("sig-plugin").build()
        project.pluginManager.apply("com.xalitoria.k2wasm")
        val extension = project.extensions.getByType(K2WasmExtension::class.java)

        extension.contract.apply {
            allowSafeWasiPreview1()
            allowImport("env", "ping", signature = "(i32) -> i32")
            allowImports("host", mapOf("a" to "() -> ()", "b" to "(i64) -> f64"))
            allowImports("host", emptyMap())
            allowImports("empty", emptyMap())
            expectImportSignature("other.fn", "() -> i32")
        }
        extension.verify.apply {
            expectCall("env.ping", args = listOf(i32(1)), count = 1)
            expectCall("env.chat", args = listOf(i32(42), anyArg(), anyArg()), count = 1)
            expectNoCall("host.a")
            smokeCall("run", args = listOf(1), expectedI32 = 2) {
                expectCall("env.ping", args = listOf(i32(1)))
                expectCall("env.chat", args = listOf(i32(42), anyArg(), null))
                expectNoCall("host.a")
            }
        }

        val allowed = extension.contract.allowedImports.get()
        assertEquals(setOf("a", "b"), allowed["host"])
        assertEquals(emptySet(), allowed["empty"])
        val sigs = extension.contract.expectedImportSignatures.get()
        assertEquals("(i32) -> i32", sigs["env.ping"])
        assertEquals("() -> ()", sigs["host.a"])
        assertEquals("(i64) -> f64", sigs["host.b"])
        assertEquals("() -> i32", sigs["other.fn"])
        assertEquals("(i32, i32) -> i32", sigs["wasi_snapshot_preview1.random_get"])
        assertEquals(22, sigs.size) // 18 WASI + 4 custom
        assertEquals(3, extension.verify.expectedHostCalls.get().size)
        assertEquals(listOf(null, null), extension.verify.expectedHostCalls.get()[1].expectedArgs?.drop(1))
        assertEquals(3, extension.verify.smokeCalls.get().single().expectedHostCalls.size)
        assertFalse(extension.fastMath.isPresent)

        val sourcesGetter = K2WasmPackTask::class.java.getMethod("getSources")
        val keysGetter = K2WasmPackTask::class.java.getMethod("getSourceArchiveKeys")
        assertTrue(sourcesGetter.isAnnotationPresent(Internal::class.java))
        assertFalse(sourcesGetter.isAnnotationPresent(Input::class.java))
        assertTrue(keysGetter.isAnnotationPresent(Input::class.java))
    }

    @Test
    fun `K2WasmVerifyTask skips Chasm on contract violation and marks failed expected-trap line`() {
        fun buildTrapModule(): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
            fun section(id: Int, vararg body: Int) {
                out.write(id)
                out.write(body.size)
                for (b in body) out.write(b)
            }
            fun name(s: String): IntArray = intArrayOf(s.length) + s.encodeToByteArray().map { it.toInt() and 0xFF }
            section(1, 1, 0x60, 0, 0) // 0: () -> ()
            section(2, 1, *name("env"), *name("ping"), 0x00, 0)
            section(3, 1, 0)
            section(7, 1, *name("boom"), 0x00, 1)
            val body = intArrayOf(0x00, 0x10, 0x00, 0x00, 0x0B) // call env.ping; unreachable
            section(10, 1, body.size, *body)
            return out.toByteArray()
        }

        val project = ProjectBuilder.builder().withName("verify-task-test").build()
        val wasmFile = project.file("build/test.wasm").apply {
            parentFile.mkdirs()
            writeBytes(buildTrapModule())
        }
        val verifyExtension = project.objects.newInstance(VerifyExtension::class.java)
        verifyExtension.smokeCall("boom", expectTrap = true) {
            expectNoCall("env.ping")
        }

        fun createTask(taskName: String): K2WasmVerifyTask =
            project.tasks.register(taskName, K2WasmVerifyTask::class.java).get().apply {
                this.wasmFile.set(wasmFile)
                allowedImportModules.set(emptySet())
                allowedImports.set(emptyMap())
                expectedImportSignatures.set(emptyMap())
                forbiddenImportModules.set(emptySet())
                forbiddenImports.set(emptySet())
                requiredExports.set(emptyMap())
                requiredExportSignatures.set(emptyMap())
                requireMemoryExport.set(false)
                requireReactorInitialize.set(false)
                forbidStartSection.set(false)
                forbidCustomSections.set(false)
                allowedCustomSections.set(emptySet())
                forbiddenFeatures.set(emptySet())
                runChasm.set(true)
                instantiateModule.set(true)
                invokeInitialize.set(false)
                autoStubHostImports.set(true)
                fuelBudgetPerCall.set(1_000_000L)
                mockI32Returns.set(emptyMap())
                mockI64Returns.set(emptyMap())
                profileName.set("tiny")
                strictInDebug.set(false)
                requireDocumentedCapabilities.set(false)
                enforceFuelBudgets.set(false)
                mockMemoryWrites.set(emptyList())
                memoryCaptures.set(emptyList())
                expectedHostCalls.set(emptyList())
                smokeCalls.set(verifyExtension.smokeCalls.get())
                verificationSummaryFile.set(project.file("build/$taskName.txt"))
            }

        // 1. Contract signature mismatch skips Chasm completely.
        val sigTask = createTask("verifySigFail").apply {
            expectedImportSignatures.set(mapOf("env.ping" to "(i32) -> i32"))
        }
        val sigEx = assertFailsWith<GradleException> { sigTask.verify() }
        assertTrue(sigEx.message.orEmpty().contains("Chasm 2.5.0: skipped (contract verification failed)"), sigEx.message)
        assertFalse(sigEx.message.orEmpty().contains("instantiate="), sigEx.message)
        assertTrue(sigEx.message.orEmpty().contains("Import 'env.ping' has signature"), sigEx.message)

        // 2. Expected trap with failing outbound-call expectation marks the per-call line FAILED + error.
        val trapTask = createTask("verifyTrapCallFail")
        val trapEx = assertFailsWith<GradleException> { trapTask.verify() }
        val boomLine = trapEx.message.orEmpty().lineSequence().firstOrNull { it.trimStart().startsWith("boom():") }
        assertNotNull(boomLine, "Missing boom() summary line:\n${trapEx.message}")
        assertTrue(boomLine.contains("FAILED"), boomLine)
        assertTrue(boomLine.contains("error="), boomLine)
        assertTrue(boomLine.contains("env.ping(*)"), boomLine)
    }

    @Test
    fun `wasmComponent preset configures defaults and K2WasmComponentizeTask invokes wasm-tools and writes sha256`() {
        val project = ProjectBuilder.builder().withName("comp-plugin").build()
        project.pluginManager.apply("com.xalitoria.k2wasm")
        val extension = project.extensions.getByType(K2WasmExtension::class.java)

        val witDir = project.file("wit").apply {
            mkdirs()
            resolve("world.wit").writeText("package demo:addon@0.1.0;\nworld addon {}\n")
        }
        val adapter = project.file("adapters/p1.wasm").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        }
        extension.wasmComponent()
        extension.component {
            it.wit("wit")
            it.world.set("addon")
            it.encoding.set("utf8")
            it.adapt("wasi_snapshot_preview1", "adapters/p1.wasm")
        }

        assertTrue(extension.component.enabled.get())
        assertEquals(false, extension.dropComponentModelExports.get())
        assertTrue(extension.convertStartToInitialize.get())
        assertTrue(extension.ensureReactorInitialize.get())
        assertTrue("component-type:*" in extension.resolveSettings().preserveCustomSections)
        assertTrue("component-type:*" !in extension.preserveCustomSections.get())
        assertTrue(
            "component-type:*" in project.tasks.named("k2wasmVerify", K2WasmVerifyTask::class.java).get().allowedCustomSections.get(),
        )
        // Toggling preserveComponentTypeSections off AFTER wasmComponent() must cleanly remove component-type:*.
        extension.component.preserveComponentTypeSections.set(false)
        assertFalse("component-type:*" in extension.resolveSettings().preserveCustomSections)
        assertFalse(
            "component-type:*" in project.tasks.named("k2wasmVerify", K2WasmVerifyTask::class.java).get().allowedCustomSections.get(),
        )
        extension.component.preserveComponentTypeSections.set(true)
        assertEquals(witDir.canonicalFile, extension.component.witDirectory.get().asFile.canonicalFile)
        assertFalse(extension.component.witFile.isPresent)
        assertEquals(1, extension.component.adapters.get().size)

        // Verify cache-safety annotations on K2WasmComponentizeTask.
        val adaptersGetter = K2WasmComponentizeTask::class.java.getMethod("getAdapters")
        val adapterKeysGetter = K2WasmComponentizeTask::class.java.getMethod("getAdapterKeys")
        val adapterFilesGetter = K2WasmComponentizeTask::class.java.getMethod("getAdapterFiles")
        val exeGetter = K2WasmComponentizeTask::class.java.getMethod("getWasmToolsExecutable")
        assertTrue(adaptersGetter.isAnnotationPresent(Internal::class.java))
        assertFalse(adaptersGetter.isAnnotationPresent(Input::class.java))
        assertTrue(adapterKeysGetter.isAnnotationPresent(Input::class.java))
        assertTrue(adapterFilesGetter.isAnnotationPresent(InputFiles::class.java))
        assertTrue(exeGetter.isAnnotationPresent(Internal::class.java))

        val isWindows = System.getProperty("os.name").lowercase().contains("windows")
        if (isWindows) return

        val logFile = project.file("build/wasm-tools.log")
        val fakeExe = project.file("build/fake-wasm-tools.sh").apply {
            parentFile.mkdirs()
            writeText(
                $$"""
                #!/usr/bin/env bash
                set -euo pipefail
                echo "$*" >> "$${logFile.absolutePath}"
                if [ "${FAKE_FAIL:-0}" = "1" ] && [ "$1" = "component" ] && [ "$2" = "new" ]; then
                  echo "simulated adapter failure" >&2
                  exit 2
                fi
                out=""
                prev=""
                for arg in "$@"; do
                  if [ "$prev" = "-o" ]; then out="$arg"; fi
                  prev="$arg"
                done
                if [ "$1" = "component" ] && [ "$2" = "embed" ]; then
                  printf '\x00asm\x01\x00\x00\x00' > "$out"
                elif [ "$1" = "component" ] && [ "$2" = "new" ]; then
                  printf '\x00asm\x0d\x00\x01\x00\x01\x08\x00asm\x01\x00\x00\x00' > "$out"
                fi
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val coreFile = project.file("build/core.wasm").apply {
            writeBytes(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        }
        val outComp = project.file("build/out.component.wasm")
        val outSha = project.file("build/out.component.wasm.sha256")
        val task = project.tasks.register("testComponentize", K2WasmComponentizeTask::class.java).get().apply {
            coreWasmFile.set(coreFile)
            witDirectory.set(witDir)
            world.set("addon")
            encoding.set("utf8")
            witFeatures.set(listOf("feat1"))
            extraEmbedArgs.set(emptyList())
            extraNewArgs.set(emptyList())
            adapters.set(listOf(ComponentAdapterEntry("wasi_snapshot_preview1", adapter.absolutePath)))
            adapterKeys.set(listOf("wasi_snapshot_preview1|adapters/p1.wasm"))
            adapterFiles.from(adapter)
            validate.set(true)
            validateFeatures.set(listOf("component-model", "gc"))
            wasmToolsExecutable.set(fakeExe.absolutePath)
            emitSha256.set(true)
            outputComponentFile.set(outComp)
            outputSha256File.set(outSha)
        }
        task.componentize()

        assertTrue(outComp.isFile)
        assertEquals(WasmBinaryFormat.COMPONENT, WasmBinaryInspector.detectFormat(outComp.readBytes()))
        assertTrue(outSha.readText().contains("out.component.wasm"))
        val invocations = logFile.readLines()
        assertEquals(3, invocations.size, "invocations=$invocations")
        assertTrue(invocations[0].startsWith("component embed --world addon --encoding utf8 --features=feat1"), invocations[0])
        assertTrue(invocations[1].startsWith("component new --adapt wasi_snapshot_preview1="), invocations[1])
        assertTrue(invocations[2].startsWith("validate --features=component-model,gc "), invocations[2])

        // Omitting WIT skips `component embed`.
        logFile.delete()
        val noWitTask = project.tasks.register("testComponentizeNoWit", K2WasmComponentizeTask::class.java).get().apply {
            coreWasmFile.set(coreFile)
            witFeatures.set(emptyList())
            extraEmbedArgs.set(emptyList())
            extraNewArgs.set(emptyList())
            adapters.set(emptyList())
            adapterKeys.set(emptyList())
            validate.set(false)
            validateFeatures.set(emptyList())
            wasmToolsExecutable.set(fakeExe.absolutePath)
            emitSha256.set(false)
            outputComponentFile.set(project.file("build/nowit.component.wasm"))
            outputSha256File.set(project.file("build/nowit.component.wasm.sha256"))
        }
        noWitTask.componentize()
        assertEquals(1, logFile.readLines().size)
        assertTrue(logFile.readLines().single().startsWith("component new "), logFile.readText())

        // Missing executable fails with a clear install hint.
        val missingTask = project.tasks.register("testComponentizeMissing", K2WasmComponentizeTask::class.java).get().apply {
            coreWasmFile.set(coreFile)
            witFeatures.set(emptyList())
            extraEmbedArgs.set(emptyList())
            extraNewArgs.set(emptyList())
            adapters.set(emptyList())
            adapterKeys.set(emptyList())
            validate.set(false)
            validateFeatures.set(emptyList())
            wasmToolsExecutable.set("/no/such/wasm-tools-binary")
            emitSha256.set(false)
            outputComponentFile.set(project.file("build/missing.component.wasm"))
            outputSha256File.set(project.file("build/missing.component.wasm.sha256"))
        }
        val missingEx = assertFailsWith<GradleException> { missingTask.componentize() }
        assertTrue(missingEx.message.orEmpty().contains("cargo install wasm-tools"), missingEx.message)
    }

    @Test
    fun `registers tasks eagerly, uses conventions for presets, and respects preserveComponentTypeSections false`() {
        val project = ProjectBuilder.builder().withName("eager-demo").build()
        project.pluginManager.apply("com.xalitoria.k2wasm")

        // All 8 k2wasm tasks are registered eagerly before afterEvaluate.
        for (name in listOf(
            "k2wasmOptimize",
            "k2wasmComponentize",
            "k2wasmVerify",
            "k2wasmReport",
            "k2wasmPack",
            "k2wasmSaveBaseline",
            "k2wasmDiff",
            "k2wasmBuild",
        )) {
            assertNotNull(project.tasks.named(name))
        }

        val ext = project.extensions.getByType(K2WasmExtension::class.java)
        // Explicit user override BEFORE strictReactor/wasmComponent must not be clobbered.
        ext.contract.forbidCustomSections.set(false)
        ext.wasmComponent(requireInitialize = true, preserveComponentTypeSections = false)
        assertFalse(ext.contract.forbidCustomSections.get())
        assertFalse(ext.component.preserveComponentTypeSections.get())
        assertFalse("component-type:*" in ext.preserveCustomSections.get())
        assertFalse("component-type:*" in ext.resolveSettings().preserveCustomSections)

        // Input version annotations exist on optimize/componentize tasks for relocatable caching.
        assertTrue(K2WasmOptimizeTask::class.java.getMethod("getWasmOptVersion").isAnnotationPresent(Input::class.java))
        assertTrue(K2WasmComponentizeTask::class.java.getMethod("getWasmToolsVersion").isAnnotationPresent(Input::class.java))
    }

    @Test
    fun `validates parseHexBytes, findPrimaryWasmFile, stale sha256 deletion, and ir-disabled fail-fast`() {
        assertEquals("0aff", parseHexBytes("env.x", "0x0a_ff").joinToString("") { "%02x".format(it) })
        assertFailsWith<IllegalArgumentException> { parseHexBytes("env.x", "-1") }
        assertFailsWith<IllegalArgumentException> { parseHexBytes("env.x", "+1") }
        assertFailsWith<IllegalArgumentException> { parseHexBytes("env.x", "abc") }

        val dir = Files.createTempDirectory("k2wasm-primary").toFile()
        try {
            val a = File(dir, "a.wasm").apply { writeBytes(byteArrayOf(1)) }
            val b = File(dir, "b.wasm").apply { writeBytes(byteArrayOf(2)) }
            assertEquals(b.absolutePath, K2WasmOptimizeTask.findPrimaryWasmFile(dir, "b.wasm").absolutePath)
            assertFailsWith<GradleException> { K2WasmOptimizeTask.findPrimaryWasmFile(dir, "missing.wasm") }
            assertFailsWith<GradleException> { K2WasmOptimizeTask.findPrimaryWasmFile(dir, null) }
            assertTrue(a.delete())
            // Missing expected filename must still fail even when only 1 other .wasm exists.
            assertFailsWith<GradleException> { K2WasmOptimizeTask.findPrimaryWasmFile(dir, "missing.wasm") }
            assertEquals(b.absolutePath, K2WasmOptimizeTask.findPrimaryWasmFile(dir, null).absolutePath)
        } finally {
            dir.deleteRecursively()
        }

        // emitSha256 = false deletes stale .sha256 instead of leaving a 0-byte file.
        val project = ProjectBuilder.builder().withName("sha-demo").build()
        project.pluginManager.apply("com.xalitoria.k2wasm")
        val rawDir = project.file("build/raw").apply { mkdirs() }
        File(rawDir, "sha-demo.wasm").writeBytes(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        val outWasm = project.file("build/out/sha-demo.wasm")
        val staleSha = project.file("build/out/sha-demo.wasm.sha256").apply {
            parentFile.mkdirs()
            writeText("stale-digest  sha-demo.wasm\n")
        }
        val optTask = project.tasks.register("testOptNoSha", K2WasmOptimizeTask::class.java).get().apply {
            inputDirectory.set(rawDir)
            expectedWasmFileName.set("sha-demo.wasm")
            dropExports.set(emptySet())
            pruneDeadInitStringTable.set(false)
            convertStartToInitialize.set(false)
            ensureReactorInitialize.set(false)
            stripCustomSections.set(false)
            preserveCustomSections.set(emptySet())
            postPruneArgs.set(emptyList())
            emitSha256.set(false)
            outputWasmFile.set(outWasm)
            outputSha256File.set(staleSha)
        }
        optTask.finalizeBinary()
        assertTrue(outWasm.isFile)
        assertFalse(staleSha.exists(), "Stale .sha256 must be deleted when emitSha256 = false")

        // ir.enabled = false + requireDocumentedCapabilities = true fails fast on evaluation.
        val badProject = ProjectBuilder.builder().withName("bad-ir-cap").build()
        badProject.pluginManager.apply("com.xalitoria.k2wasm")
        val badExt = badProject.extensions.getByType(K2WasmExtension::class.java)
        badExt.ir.enabled.set(false)
        badExt.contract.requireDocumentedCapabilities.set(true)
        assertFailsWith<ProjectConfigurationException> { (badProject as ProjectInternal).evaluate() }
    }

    @Test
    fun `wires DSL extension seams, accepts any export kind, respects custom isDebug, and rejects non-WASI targetName`() {
        val project = ProjectBuilder.builder().withName("seams-demo").build()
        project.pluginManager.apply("com.xalitoria.k2wasm")
        val ext = project.extensions.getByType(K2WasmExtension::class.java)
        ext.customProfileSpec.set(OptimizationProfile.DEBUG.toSpec().copy(cliName = "my-dev"))
        ext.configureWasmtimeTestRunner.set(false)
        ext.customBinaryenArgs.set(listOf("-O1"))
        ext.extraBinaryenArgs.set(listOf("--dce"))
        ext.wasmOptExecutable.set("tools/wasm-opt")
        ext.contract.requireExport("foo", "any")
        ext.contract.requiredExports.put("bar", "any")
        ext.binaryPass { it }
        ext.bloatHintRule { _, _, _, _ -> listOf("hint") }
        ext.contract.rule { listOf(ContractViolation("X", "msg")) }
        ext.verify.hostImport("env.f") { _, _ -> emptyList() }
        ext.verify.failOnUnusedMocks.set(true)
        ext.contract.allowIncompleteFeatureScan.set(true)

        (project as ProjectInternal).evaluate()
        val settings = ext.resolveSettings()
        assertTrue(settings.isDebug)
        assertEquals(null, settings.profile)
        val verifyTask = project.tasks.named("k2wasmVerify", K2WasmVerifyTask::class.java).get()
        val reportTask = project.tasks.named("k2wasmReport", K2WasmReportTask::class.java).get()
        val optTask = project.tasks.named("k2wasmOptimize", K2WasmOptimizeTask::class.java).get()
        assertTrue(verifyTask.debugProfile.get())
        assertTrue(reportTask.debugProfile.get())
        assertEquals(1, optTask.extraPasses.get().size)
        assertEquals(1, optTask.extraPassCount.get())
        assertEquals(1, reportTask.extraBloatHintRules.get().size)
        assertEquals(1, reportTask.extraBloatHintRuleCount.get())
        assertEquals(1, verifyTask.customRules.get().size)
        assertEquals(1, verifyTask.customRuleCount.get())
        assertEquals(1, verifyTask.customHostImports.get().size)
        assertEquals(setOf("env.f"), verifyTask.customHostImportNames.get())
        assertTrue(verifyTask.failOnUnusedMocks.get())
        assertTrue(verifyTask.allowIncompleteFeatureScan.get())

        // Non-WASI targetName must fail clearly during evaluation.
        val badTargetProj = ProjectBuilder.builder().withName("bad-target").build()
        badTargetProj.pluginManager.apply("com.xalitoria.k2wasm")
        badTargetProj.extensions.getByType(org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension::class.java).jvm("notWasi")
        badTargetProj.extensions.getByType(K2WasmExtension::class.java).targetName.set("notWasi")
        assertFailsWith<ProjectConfigurationException> { (badTargetProj as ProjectInternal).evaluate() }

        // Blank targetName falls back cleanly to "wasmWasi" before evaluation, and adopts an existing custom WASI target.
        val blankTargetProj = ProjectBuilder.builder().withName("blank-target").build()
        blankTargetProj.pluginManager.apply("com.xalitoria.k2wasm")
        val blankExt = blankTargetProj.extensions.getByType(K2WasmExtension::class.java)
        blankExt.targetName.set("   ")
        assertEquals("wasmWasi", blankExt.effectiveTargetName.get())
        val blankAdoptedProj = ProjectBuilder.builder().withName("blank-adopted").build()
        blankAdoptedProj.pluginManager.apply("com.xalitoria.k2wasm")
        val blankAdoptedKmp = blankAdoptedProj.extensions.getByType(org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension::class.java)
        @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
        blankAdoptedKmp.wasmWasi("server")
        val blankAdoptedExt = blankAdoptedProj.extensions.getByType(K2WasmExtension::class.java)
        blankAdoptedExt.targetName.set("   ")
        blankAdoptedExt.targetName.finalizeValue()
        blankAdoptedExt.addRuntimeDependency.set(false)
        (blankAdoptedProj as ProjectInternal).evaluate()
        assertEquals("server", blankAdoptedExt.effectiveTargetName.get())
        assertEquals(listOf("metadata", "server"), blankAdoptedKmp.targets.map { it.name }.sorted())

        // Unset finalized targetName also evaluates cleanly without throwing and exposes the adopted target.
        val unsetFinalProj = ProjectBuilder.builder().withName("unset-final").build()
        unsetFinalProj.pluginManager.apply("com.xalitoria.k2wasm")
        val unsetFinalKmp = unsetFinalProj.extensions.getByType(org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension::class.java)
        @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
        unsetFinalKmp.wasmWasi("server")
        val unsetFinalExt = unsetFinalProj.extensions.getByType(K2WasmExtension::class.java)
        unsetFinalExt.targetName.finalizeValue()
        unsetFinalExt.addRuntimeDependency.set(false)
        (unsetFinalProj as ProjectInternal).evaluate()
        assertEquals("server", unsetFinalExt.effectiveTargetName.get())

        // Relative File arguments in bundle.include and component.adapt resolve against projectDir, not JVM CWD.
        blankExt.bundle.include(File("manifest.toml"))
        blankExt.component.adapt(File("adapter.wasm"))
        blankExt.component.adapt("wasi", File("wasi.wasm"))
        assertEquals(File(blankTargetProj.projectDir, "manifest.toml").absolutePath, blankExt.bundle.sources.get().single().sourcePath)
        assertEquals(
            listOf(
                File(blankTargetProj.projectDir, "adapter.wasm").absolutePath,
                File(blankTargetProj.projectDir, "wasi.wasm").absolutePath,
            ),
            blankExt.component.adapters.get().map { it.adapterPath },
        )

        // Custom profile spec propagates useTrapsInsteadOfExceptions to k2wasmReport.
        blankExt.customProfileSpec.set(
            OptimizationProfile.BALANCED.toSpec().copy(
                cliName = "custom-traps",
                useTrapsInsteadOfExceptions = true,
            ),
        )
        assertEquals(true, blankTargetProj.tasks.named("k2wasmReport", K2WasmReportTask::class.java).get().trapsInsteadOfExceptions.get())

        // Standalone (non-bundled) component build uses component filename as abi.json entry even if bundle.entryName is set.
        val compProj = ProjectBuilder.builder().withName("comp-entry").build()
        compProj.pluginManager.apply("com.xalitoria.k2wasm")
        val compExt = compProj.extensions.getByType(K2WasmExtension::class.java)
        compExt.wasmComponent()
        compExt.bundle.entryName.set("ignored-when-unbundled.wasm")
        val compReport = compProj.tasks.named("k2wasmReport", K2WasmReportTask::class.java).get()
        assertEquals("comp-entry.component.wasm", compReport.outputEntryName.get())
    }

    @Test
    fun `k2wasmGenerateWitBindings configures cache-safe task, validates inputs, and generates Kotlin bindings`() {
        val project = ProjectBuilder.builder().withName("wit-gen-plugin").build()
        project.pluginManager.apply("com.xalitoria.k2wasm")
        val extension = project.extensions.getByType(K2WasmExtension::class.java)

        val witFile = project.file("wit/demo.wit").apply {
            parentFile.mkdirs()
            writeText(
                """
                package demo:plugin@0.1.0;
                interface host {
                    log: func(msg: string);
                }
                interface api {
                    greet: func(name: string) -> string;
                }
                world demo {
                    import host;
                    export api;
                }
                """.trimIndent(),
            )
        }
        extension.wasmComponent()
        extension.component {
            it.wit(witFile)
            it.world.set("demo")
            it.generateBindings(
                packageName = "com.demo.bindings",
                exportImpls = mapOf("api" to "com.demo.ApiImpl"),
            )
        }

        val genTask = project.tasks.named("k2wasmGenerateWitBindings", K2WasmGenerateWitBindingsTask::class.java).get()
        assertTrue(K2WasmGenerateWitBindingsTask::class.java.isAnnotationPresent(CacheableTask::class.java))
        assertEquals("com.demo.bindings", genTask.packageName.get())
        assertEquals("utf8", genTask.encoding.get())
        assertEquals(mapOf("api" to "com.demo.ApiImpl"), genTask.exportImpls.get())

        genTask.generate()
        val outDir = genTask.outputDirectory.get().asFile
        assertTrue(File(outDir, "com/demo/bindings/Types.kt").isFile)
        assertTrue(File(outDir, "com/demo/bindings/CabiRuntime.kt").isFile)
        assertTrue(File(outDir, "com/demo/bindings/Imports.kt").isFile)
        assertTrue(File(outDir, "com/demo/bindings/Exports.kt").isFile)

        // Missing wit path fails fast during configuration validation.
        val badProj = ProjectBuilder.builder().withName("wit-gen-missing").build()
        badProj.pluginManager.apply("com.xalitoria.k2wasm")
        val badExt = badProj.extensions.getByType(K2WasmExtension::class.java)
        badExt.addRuntimeDependency.set(false)
        badExt.component {
            it.generateBindings("com.demo.bad")
        }
        val err = assertFailsWith<Exception> { (badProj as ProjectInternal).evaluate() }
        val fullMsg = generateSequence<Throwable>(err) { it.cause }.joinToString(" | ") { it.message.orEmpty() }
        assertTrue("component.wit" in fullMsg, fullMsg)
    }
}
