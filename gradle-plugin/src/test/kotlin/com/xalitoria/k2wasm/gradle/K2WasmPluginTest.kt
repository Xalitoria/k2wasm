package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.OptimizationProfile
import com.xalitoria.k2wasm.core.WasmRuntimeTarget
import org.gradle.testfixtures.ProjectBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
