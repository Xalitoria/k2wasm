package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.OptimizationProfile
import com.xalitoria.k2wasm.core.WasmBinaryFormat
import com.xalitoria.k2wasm.core.WasmBinaryInspector
import com.xalitoria.k2wasm.core.WasmRuntimeTarget
import com.xalitoria.k2wasm.gradle.tasks.K2WasmComponentizeTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmPackTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmVerifyTask
import org.gradle.api.GradleException
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.testfixtures.ProjectBuilder
import java.io.ByteArrayOutputStream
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
    fun `supports import signature DSL and outbound smoke call expectations`(): Unit {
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
    fun `K2WasmVerifyTask skips Chasm on contract violation and marks failed expected-trap line`(): Unit {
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
    fun `wasmComponent preset configures defaults and K2WasmComponentizeTask invokes wasm-tools and writes sha256`(): Unit {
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
        assertTrue("component-type:*" in extension.preserveCustomSections.get())
        assertTrue("component-type:*" in extension.contract.allowedCustomSections.get())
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
                """
                #!/usr/bin/env bash
                set -euo pipefail
                echo "${'$'}*" >> "${logFile.absolutePath}"
                if [ "${'$'}{FAKE_FAIL:-0}" = "1" ] && [ "${'$'}1" = "component" ] && [ "${'$'}2" = "new" ]; then
                  echo "simulated adapter failure" >&2
                  exit 2
                fi
                out=""
                prev=""
                for arg in "${'$'}@"; do
                  if [ "${'$'}prev" = "-o" ]; then out="${'$'}arg"; fi
                  prev="${'$'}arg"
                done
                if [ "${'$'}1" = "component" ] && [ "${'$'}2" = "embed" ]; then
                  printf '\x00asm\x01\x00\x00\x00' > "${'$'}out"
                elif [ "${'$'}1" = "component" ] && [ "${'$'}2" = "new" ]; then
                  printf '\x00asm\x0d\x00\x01\x00\x01\x08\x00asm\x01\x00\x00\x00' > "${'$'}out"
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
}
