package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.OptimizationProfile
import com.xalitoria.k2wasm.core.WasmRuntimeTarget
import com.xalitoria.k2wasm.gradle.tasks.K2WasmPackTask
import com.xalitoria.k2wasm.gradle.tasks.K2WasmVerifyTask
import org.gradle.api.GradleException
import org.gradle.api.tasks.Input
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
}
