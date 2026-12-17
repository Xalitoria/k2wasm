package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.OptimizationProfile
import com.xalitoria.k2wasm.core.WasmRuntimeTarget
import com.xalitoria.k2wasm.gradle.tasks.K2WasmPackTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.testfixtures.ProjectBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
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
            expectImportSignature("other.fn", "() -> i32")
        }
        extension.verify.apply {
            expectCall("env.ping", args = listOf(i32(1)), count = 1)
            expectNoCall("host.a")
            smokeCall("run", args = listOf(1), expectedI32 = 2) {
                expectCall("env.ping", args = listOf(i32(1)))
                expectNoCall("host.a")
            }
        }

        val sigs = extension.contract.expectedImportSignatures.get()
        assertEquals("(i32) -> i32", sigs["env.ping"])
        assertEquals("() -> ()", sigs["host.a"])
        assertEquals("(i64) -> f64", sigs["host.b"])
        assertEquals("() -> i32", sigs["other.fn"])
        assertEquals("(i32, i32) -> i32", sigs["wasi_snapshot_preview1.random_get"])
        assertEquals(22, sigs.size) // 18 WASI + 4 custom
        assertEquals(2, extension.verify.expectedHostCalls.get().size)
        assertEquals(2, extension.verify.smokeCalls.get().single().expectedHostCalls.size)
        assertFalse(extension.fastMath.isPresent)

        val sourcesGetter = K2WasmPackTask::class.java.getMethod("getSources")
        val keysGetter = K2WasmPackTask::class.java.getMethod("getSourceArchiveKeys")
        assertTrue(sourcesGetter.isAnnotationPresent(Internal::class.java))
        assertFalse(sourcesGetter.isAnnotationPresent(Input::class.java))
        assertTrue(keysGetter.isAnnotationPresent(Input::class.java))
    }
}
