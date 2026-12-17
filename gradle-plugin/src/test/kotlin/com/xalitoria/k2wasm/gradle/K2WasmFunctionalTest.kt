package com.xalitoria.k2wasm.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class K2WasmFunctionalTest {
    private lateinit var workspaceDir: File

    private val k2wasmRoot: String by lazy {
        System.getProperty("k2wasm.rootDir")
            ?: File("..").canonicalPath
    }

    @BeforeAll
    fun setUpWorkspace(@TempDir tempDir: File) {
        workspaceDir = tempDir
        val escapedRoot = k2wasmRoot.replace("\\", "\\\\")
        File(workspaceDir, "settings.gradle.kts").writeText(
            """
            pluginManagement {
                includeBuild("$escapedRoot")
                repositories {
                    gradlePluginPortal()
                    mavenCentral()
                }
            }
            includeBuild("$escapedRoot")
            dependencyResolutionManagement {
                repositories {
                    mavenCentral()
                }
            }
            rootProject.name = "k2wasm-functional"
            include(
                ":ok-reactor",
                ":ok-outbound",
                ":ok-component",
                ":bad-noalloc",
                ":bad-noalloc-scratch",
                ":bad-forbid-api",
                ":bad-dup-export",
                ":bad-contract",
                ":bad-import-sig",
                ":bad-outbound",
                ":bad-dup-bundle",
            )
            """.trimIndent() + "\n",
        )
        File(workspaceDir, "gradle.properties").writeText(
            """
            kotlin.code.style=official
            kotlin.mpp.stability.nowarn=true
            org.gradle.parallel=true
            """.trimIndent() + "\n",
        )

        // 1. Clean reactor verifying zero-import DSL, auto opt-in, @WasmCapability, @WasmFuelBudget,
        //    strictReactor(requireInitialize = true), abi.json bundling, and baseline save/diff.
        writeModule(
            name = "ok-reactor",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                version = "1.0.0"
                k2wasm {
                    profile("tiny")
                    runtimeTarget("chasm")
                    strictReactor(requireInitialize = true)
                    dropExports.add("memory")
                    ir { noAllocMode = "error" }
                    contract {
                        allowImport("env", "seed", signature = "() -> i32")
                        requireDocumentedCapabilities = true
                        requireExport("compute", signature = "(i32) -> i32")
                        maxRawBytes = 512
                    }
                    verify {
                        mockI32("env.seed", 40)
                        smokeCall("compute", args = listOf(2), expectedI32 = 42) {
                            expectCall("env.seed", args = emptyList(), count = 1)
                        }
                    }
                    bundle {
                        enabled = true
                        includeAbiDescriptor = true
                        outputFile = layout.buildDirectory.file("dist/ok.zip")
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package ok
                import com.xalitoria.k2wasm.runtime.WasmCapability
                import com.xalitoria.k2wasm.runtime.WasmFuelBudget
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                import kotlin.wasm.WasmExport
                import kotlin.wasm.WasmImport

                @WasmCapability("rng-seed")
                @WasmImport("env", "seed")
                external fun seed(): Int

                @WasmNoAlloc
                @WasmFuelBudget(10_000)
                @WasmExport("compute")
                fun compute(delta: Int): Int = seed() + delta
            """.trimIndent(),
        )

        // 1b. Reusable scratch buffer + big-endian write + outbound memory capture + @WasmNoAlloc hot path.
        writeModule(
            name = "ok-outbound",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    runtimeTarget("chasm")
                    strictReactor()
                    ir { noAllocMode = "error" }
                    contract {
                        allowSafeWasiPreview1()
                        allowImport("env", "emit", signature = "(i32, i32, i32) -> i32")
                        requireMemoryExport = true
                        requireExport("write_be", signature = "(i32) -> i32")
                    }
                    verify {
                        smokeCall("write_be", args = listOf(0x01020304), expectedI32 = 4) {
                            expectCallHex(
                                "env.emit",
                                "01 02 03 04",
                                ptrParamIndex = 1,
                                lenParamIndex = 2,
                                args = listOf(i32(42), anyArg(), anyArg()),
                                count = 1,
                            )
                        }
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package ok
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                import com.xalitoria.k2wasm.runtime.allocateScratchBuffer
                import kotlin.wasm.WasmExport
                import kotlin.wasm.WasmImport

                @WasmImport("env", "emit")
                external fun emit(entityId: Int, ptr: Int, len: Int): Int

                private val sharedScratch = allocateScratchBuffer(16)

                @WasmNoAlloc
                @WasmExport("write_be")
                fun writeBe(value: Int): Int {
                    sharedScratch.putIntBe(0, value)
                    emit(42, sharedScratch.baseAddress, 4)
                    return 4
                }
            """.trimIndent(),
        )

        // 1c. Component Model build using wasmComponent() preset + fake wasm-tools script.
        val fakeWasmTools = File(workspaceDir, "fake-wasm-tools.sh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                out=""
                prev=""
                for arg in "${'$'}@"; do
                  if [ "${'$'}prev" = "-o" ]; then out="${'$'}arg"; fi
                  prev="${'$'}arg"
                done
                if [ "${'$'}1" = "component" ] && [ "${'$'}2" = "embed" ]; then
                  cp "${'$'}{@: -3:1}" "${'$'}out"
                elif [ "${'$'}1" = "component" ] && [ "${'$'}2" = "new" ]; then
                  printf '\x00asm\x0d\x00\x01\x00\x01\x08\x00asm\x01\x00\x00\x00' > "${'$'}out"
                fi
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val fakeExeEscaped = fakeWasmTools.absolutePath.replace("\\", "\\\\")
        writeModule(
            name = "ok-component",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                version = "0.2.0"
                k2wasm {
                    profile("tiny")
                    runtimeTarget("wasmtime")
                    wasmComponent()
                    contract {
                        allowSafeWasiPreview1()
                        requireExport("cabi_realloc")
                        requireExport("ping", signature = "() -> i32")
                    }
                    verify {
                        smokeCall("ping", expectedI32 = 7)
                    }
                    component {
                        wasmToolsExecutable = "$fakeExeEscaped"
                        wit("wit/addon.wit")
                        world = "addon"
                        encoding = "utf8"
                    }
                    bundle {
                        enabled = true
                        entryName = "addon.wasm"
                        outputFile = layout.buildDirectory.file("dist/ok.addon")
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package ok
                import kotlin.wasm.WasmExport

                @WasmExport("ping")
                fun ping(): Int = 7
            """.trimIndent(),
        )
        File(workspaceDir, "ok-component/wit/addon.wit").apply {
            parentFile.mkdirs()
            writeText("package demo:addon@0.1.0;\nworld addon {}\n")
        }

        // 2. Negative: @WasmNoAlloc catches non-value-class allocation in error mode.
        writeModule(
            name = "bad-noalloc",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    ir { noAllocMode = "error" }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                import kotlin.wasm.WasmExport

                class Box(val v: Int)

                @WasmNoAlloc
                @WasmExport("alloc")
                fun alloc(x: Int): Int = Box(x).v
            """.trimIndent(),
        )

        // 2b. Negative: @WasmNoAlloc catches calling allocateScratchBuffer inside annotated function.
        writeModule(
            name = "bad-noalloc-scratch",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    ir { noAllocMode = "error" }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                import com.xalitoria.k2wasm.runtime.allocateScratchBuffer
                import kotlin.wasm.WasmExport

                @WasmNoAlloc
                @WasmExport("alloc_scratch")
                fun allocScratch(): Int = allocateScratchBuffer(16).capacityBytes
            """.trimIndent(),
        )

        // 3. Negative: forbidApi blocks configured API prefix.
        writeModule(
            name = "bad-forbid-api",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    ir { forbidApi("kotlin.io.println") }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import kotlin.wasm.WasmExport

                @WasmExport("noisy")
                fun noisy(): Int {
                    println(1)
                    return 0
                }
            """.trimIndent(),
        )

        // 4. Negative: duplicate @WasmExport name caught at compile time.
        writeModule(
            name = "bad-dup-export",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm { profile("tiny") }
            """.trimIndent(),
            sourceKt = """
                package bad
                import kotlin.wasm.WasmExport

                @WasmExport("same")
                fun first(): Int = 1

                @WasmExport("same")
                fun second(): Int = 2
            """.trimIndent(),
        )

        // 5. Negative: contract violation (missing export + raw size cap).
        writeModule(
            name = "bad-contract",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    strictReactor()
                    dropExports.add("memory")
                    contract {
                        requireExport("does_not_exist", signature = "() -> i32")
                        maxRawBytes = 16
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import kotlin.wasm.WasmExport

                @WasmExport("ok")
                fun ok(): Int = 1
            """.trimIndent(),
        )

        // 5b. Negative: wrong @WasmImport signature caught by contract.
        writeModule(
            name = "bad-import-sig",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    strictReactor()
                    contract {
                        allowImport("env", "ping", signature = "(i64) -> i32")
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import kotlin.wasm.WasmExport
                import kotlin.wasm.WasmImport

                @WasmImport("env", "ping")
                external fun ping(x: Int): Int

                @WasmExport("run")
                fun run(x: Int): Int = ping(x)
            """.trimIndent(),
        )

        // 5c. Negative: outbound host-call expectation mismatch fails k2wasmVerify.
        writeModule(
            name = "bad-outbound",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    strictReactor()
                    verify {
                        smokeCall("run", args = listOf(5), expectedI32 = 5) {
                            expectCall("env.ping", args = listOf(i32(99)), count = 1)
                        }
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import kotlin.wasm.WasmExport
                import kotlin.wasm.WasmImport

                @WasmImport("env", "ping")
                external fun ping(x: Int): Int

                @WasmExport("run")
                fun run(x: Int): Int {
                    ping(x)
                    return x
                }
            """.trimIndent(),
        )

        // 6. Negative: duplicate archive entry in bundle fails pack task.
        writeModule(
            name = "bad-dup-bundle",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    strictReactor()
                    bundle {
                        enabled = true
                        entryName = "dup.wasm"
                        include("dup.wasm")
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import kotlin.wasm.WasmExport

                @WasmExport("ok")
                fun ok(): Int = 1
            """.trimIndent(),
        )
        File(workspaceDir, "bad-dup-bundle/dup.wasm").writeText("collision")
    }

    private fun writeModule(name: String, buildKts: String, sourceKt: String) {
        val dir = File(workspaceDir, name)
        dir.mkdirs()
        File(dir, "build.gradle.kts").writeText(buildKts + "\n")
        val src = File(dir, "src/wasmWasiMain/kotlin/Main.kt")
        src.parentFile.mkdirs()
        src.writeText(sourceKt + "\n")
    }

    private fun runner(vararg args: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(workspaceDir)
            .withArguments(*args, "--console=plain", "--stacktrace")

    @Test
    fun `builds pure-MVP strict reactor, bundles abi json, and runs baseline diff`() {
        val result = runner(
            ":ok-reactor:k2wasmBuild",
            ":ok-reactor:k2wasmSaveBaseline",
            ":ok-reactor:k2wasmDiff",
            ":ok-outbound:k2wasmVerify",
            ":ok-component:k2wasmBuild",
        ).build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":ok-reactor:k2wasmVerify")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":ok-outbound:k2wasmVerify")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":ok-component:k2wasmComponentize")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":ok-component:k2wasmPack")?.outcome)
        val compReport = File(workspaceDir, "ok-component/build/k2wasm/ok-component-report.txt").readText()
        assertTrue(!compReport.contains("leave dropComponentModelExports = true"), compReport)
        val addonZip = File(workspaceDir, "ok-component/build/dist/ok.addon")
        assertTrue(addonZip.isFile)
        ZipFile(addonZip).use { archive ->
            val packedBytes = archive.getInputStream(archive.getEntry("addon.wasm")).readBytes()
            // Verify k2wasmPack packed the component binary (\0asm\x0d\x00\x01\x00), not the core module.
            assertEquals(0x0D.toByte(), packedBytes[4])
            assertEquals(0x01.toByte(), packedBytes[6])
        }
        assertTrue(result.output.contains("Features:  mvp"), "Expected pure MVP features:\n${result.output}")
        assertTrue(result.output.contains("Capabilities (used): rng-seed"), "Expected capability summary:\n${result.output}")
        assertTrue(result.output.contains("k2wasm diff: ok-reactor"), "Expected diff output:\n${result.output}")

        val zip = File(workspaceDir, "ok-reactor/build/dist/ok.zip")
        assertTrue(zip.isFile)
        ZipFile(zip).use { archive ->
            val names = archive.entries().toList().map { it.name }.toSet()
            assertEquals(setOf("ok-reactor.wasm", "abi.json"), names)
            val abi = archive.getInputStream(archive.getEntry("abi.json")).bufferedReader().readText()
            assertTrue(abi.contains("\"rng-seed\""))
            assertTrue(abi.contains("\"fuelBudget\": 10000"))
        }
    }

    @Test
    fun `fails cleanly on WasmNoAlloc, forbidApi, duplicate export, contract, and duplicate bundle entry`() {
        val noAlloc = runner(":bad-noalloc:compileKotlinWasmWasi").buildAndFail()
        assertTrue(noAlloc.output.contains("@WasmNoAlloc"), noAlloc.output)

        val noAllocScratch = runner(":bad-noalloc-scratch:compileKotlinWasmWasi").buildAndFail()
        assertTrue(noAllocScratch.output.contains("allocateScratchBuffer"), noAllocScratch.output)

        val forbid = runner(":bad-forbid-api:compileKotlinWasmWasi").buildAndFail()
        assertTrue(forbid.output.contains("Forbidden API call 'kotlin.io.println'"), forbid.output)

        val dupExport = runner(":bad-dup-export:compileKotlinWasmWasi").buildAndFail()
        assertTrue(dupExport.output.contains("Duplicate @WasmExport('same')"), dupExport.output)

        val contract = runner(":bad-contract:k2wasmVerify").buildAndFail()
        assertTrue(contract.output.contains("Missing required export 'does_not_exist'"), contract.output)
        assertTrue(contract.output.contains("exceeds budget of 16 bytes"), contract.output)

        val badImportSig = runner(":bad-import-sig:k2wasmVerify").buildAndFail()
        assertTrue(badImportSig.output.contains("Import 'env.ping' has signature '(i32) -> i32', expected '(i64) -> i32'"), badImportSig.output)
        assertTrue(badImportSig.output.contains("Chasm 2.5.0: skipped (contract verification failed)"), badImportSig.output)
        assertTrue(!badImportSig.output.contains("instantiate="), badImportSig.output)

        val badOutbound = runner(":bad-outbound:k2wasmVerify").buildAndFail()
        assertTrue(badOutbound.output.contains("expected env.ping(99) 1 time(s), observed 0"), badOutbound.output)

        val dupBundle = runner(":bad-dup-bundle:k2wasmPack").buildAndFail()
        assertTrue(dupBundle.output.contains("duplicate archive entry 'dup.wasm'"), dupBundle.output)
    }
}
