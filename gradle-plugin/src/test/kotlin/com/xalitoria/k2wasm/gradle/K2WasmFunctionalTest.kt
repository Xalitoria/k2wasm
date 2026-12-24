package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.ComponentPipeline
import com.xalitoria.k2wasm.core.ProcessCommandExecutor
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
            buildCache {
                local {
                    directory = file("local-build-cache")
                }
            }
            rootProject.name = "k2wasm-functional"
            include(
                ":ok-reactor",
                ":ok-outbound",
                ":ok-component",
                ":ok-wit-bindings",
                ":ok-coexist-wasmjs",
                ":ok-custom-target",
                ":ok-cli-target",
                ":ok-dsl-hooks",
                ":ok-hook-cache",
                ":ok-noalloc-debug",
                ":ok-noalloc-tiny",
                ":bad-noalloc",
                ":bad-noalloc-scratch",
                ":bad-noalloc-cursor",
                ":bad-noalloc-allocates",
                ":bad-noalloc-inline-ctor-ref",
                ":bad-forbid-api",
                ":bad-forbid-ctor",
                ":bad-forbid-ref",
                ":bad-forbid-prop",
                ":bad-forbid-stripped-require",
                ":bad-dup-export",
                ":bad-dup-overload",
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
                $$"""
                #!/usr/bin/env bash
                set -euo pipefail
                out=""
                prev=""
                for arg in "$@"; do
                  if [ "$prev" = "-o" ]; then out="$arg"; fi
                  prev="$arg"
                done
                if [ "$1" = "component" ] && [ "$2" = "embed" ]; then
                  cp "${@: -3:1}" "$out"
                elif [ "$1" = "component" ] && [ "$2" = "new" ]; then
                  printf '\x00asm\x0d\x00\x01\x00\x01\x08\x00asm\x01\x00\x00\x00' > "$out"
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
                        includeAbiDescriptor = true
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

        // 1d. Generated Kotlin WIT bindings + Component Model build (exercises real wasm-tools
        //     component embed/new/validate when wasm-tools is available on PATH, with a minimal
        //     45-byte WASI Preview 1 random_get stub adapter; falls back to fake-wasm-tools.sh).
        val realWasmTools = ComponentPipeline.findExecutable("wasm-tools")
        val witToolsExe = (realWasmTools?.absolutePath ?: fakeWasmTools.absolutePath).replace("\\", "\\\\")
        val stubWasiP1Adapter = File(workspaceDir, "ok-wit-bindings/adapters/wasi_p1_stub.wasm").apply {
            parentFile.mkdirs()
            // (module (func (export "random_get") (param i32 i32) (result i32) (i32.const 0)))
            writeBytes(
                byteArrayOf(
                    0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00,
                    0x01, 0x07, 0x01, 0x60, 0x02, 0x7F, 0x7F, 0x01,
                    0x7F, 0x03, 0x02, 0x01, 0x00, 0x07, 0x0E, 0x01,
                    0x0A, 0x72, 0x61, 0x6E, 0x64, 0x6F, 0x6D, 0x5F,
                    0x67, 0x65, 0x74, 0x00, 0x00, 0x0A, 0x06, 0x01,
                    0x04, 0x00, 0x41, 0x00, 0x0B,
                ),
            )
        }
        writeModule(
            name = "ok-wit-bindings",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                version = "0.1.0"
                k2wasm {
                    profile("balanced")
                    runtimeTarget("wasmtime")
                    wasmComponent()
                    verify {
                        runChasm = false
                    }
                    component {
                        wasmToolsExecutable = "$witToolsExe"
                        wit("wit/demo.wit")
                        world = "plugin"
                        encoding("utf8")
                        adapt("wasi_snapshot_preview1", "adapters/${stubWasiP1Adapter.name}")
                        generateBindings(
                            packageName = "demo.bindings",
                            exportImpls = mapOf("api" to "demo.ApiImpl"),
                        )
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package demo
                import demo.bindings.Api
                import demo.bindings.Host
                import demo.bindings.Item
                import demo.bindings.Reply
                import demo.bindings.WitResult

                public object ApiImpl : Api {
                    override fun handle(item: Item, payload: ByteArray): WitResult<Reply, String> {
                        Host.log("handling " + item.name)
                        return if (payload.isEmpty()) {
                            WitResult.Err("empty")
                        } else {
                            WitResult.Ok(Reply.Accepted(item.name + ":" + payload.size))
                        }
                    }
                }
            """.trimIndent(),
        )
        File(workspaceDir, "ok-wit-bindings/wit/demo.wit").apply {
            parentFile.mkdirs()
            writeText(
                """
                package demo:wit@0.1.0;

                interface types {
                    record item {
                        name: string,
                        weight: f64,
                    }
                    variant reply {
                        ignored,
                        accepted(string),
                    }
                }

                interface host {
                    log: func(msg: string);
                }

                interface api {
                    use types.{item, reply};
                    handle: func(item: item, payload: list<u8>) -> result<reply, string>;
                }

                world plugin {
                    import host;
                    export api;
                }
                """.trimIndent() + "\n",
            )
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

        // 5b. Additional regression modules: wasmJs coexistence, CLI overrides, @WasmNoAlloc, forbidApi, overloads.
        writeModule(
            name = "ok-coexist-wasmjs",
            buildKts = $$"""
                plugins { id("com.xalitoria.k2wasm") }
                kotlin {
                    wasmJs { nodejs() }
                }
                k2wasm {
                    profile("tiny")
                    emitSymbolMap = false
                    contract { requireExport("hi", signature = "() -> i32") }
                    verify { smokeCall("hi", expectedI32 = 1) }
                }
                // Eager lookup before afterEvaluate must succeed.
                tasks.named("k2wasmVerify")
                tasks.register("printEffective") {
                    val sym = k2wasm.effectiveSymbolMap
                    val base = k2wasm.effectiveBaselineReportFile
                    val wt = k2wasm.effectiveConfigureWasmtimeTestRunner
                    val opt = k2wasm.effectiveWasmOptExecutable
                    val tools = k2wasm.component.effectiveWasmToolsExecutable
                    doLast {
                        println("EFF_SYM=${sym.get()}")
                        println("EFF_BASE=${base.get().asFile.name}")
                        println("EFF_WT=${wt.get()}")
                        println("EFF_OPT=${opt.orNull}")
                        println("EFF_TOOLS=${tools.get()}")
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package coexist
                import kotlin.wasm.WasmExport
                @WasmExport("hi")
                fun hi(): Int = 1
            """.trimIndent(),
        )
        File(workspaceDir, "ok-coexist-wasmjs/src/wasmJsMain/kotlin/JsOnly.kt").apply {
            parentFile.mkdirs()
            writeText("package coexist\nfun jsHelper(): Int = 2\n")
        }

        // Custom WASI targetName declared in kotlin { wasmWasi("server") } + k2wasm { targetName = "server" }.
        File(workspaceDir, "ok-custom-target/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText(
                $$"""
                plugins { id("com.xalitoria.k2wasm") }
                kotlin {
                    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
                    wasmWasi("server")
                }
                k2wasm {
                    targetName.set("server")
                    profile("tiny")
                    contract {
                        requireExport("serve", signature = "(i32) -> i32")
                        requireDocumentedCapabilities = true
                        allowImport("env", "bias", "() -> i32")
                    }
                    verify {
                        mockI32("env.bias", 10)
                        smokeCall("serve", args = listOf(5), expectedI32 = 15)
                    }
                }
                tasks.register("printTargets") {
                    val names = provider { kotlin.targets.map { it.name }.sorted() }
                    val effTarget = k2wasm.effectiveTargetName
                    doLast {
                        println("TARGETS=${names.get()}")
                        println("EFF_TARGET_NAME=${effTarget.get()}")
                    }
                }
                """.trimIndent() + "\n",
            )
        }
        File(workspaceDir, "ok-custom-target/src/serverMain/kotlin/Main.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package srv
                import com.xalitoria.k2wasm.runtime.WasmCapability
                import kotlin.wasm.WasmExport
                import kotlin.wasm.WasmImport

                @WasmCapability("bias")
                @WasmImport("env", "bias")
                external fun bias(): Int

                @WasmExport("serve")
                fun serve(x: Int): Int = x + bias()
                """.trimIndent() + "\n",
            )
        }

        File(workspaceDir, "ok-cli-target/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText(
                $$"""
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    targetName.set("dslTarget")
                }
                tasks.register("printTargets") {
                    val names = provider { kotlin.targets.map { it.name }.sorted() }
                    val effTarget = k2wasm.effectiveTargetName
                    doLast {
                        println("TARGETS=${names.get()}")
                        println("EFF_TARGET_NAME=${effTarget.get()}")
                    }
                }
                """.trimIndent() + "\n",
            )
        }

        // DSL extension seams (binaryPass, contract.rule, verify.hostImport, bloatHintRule) + customProfileSpec overridden by CLI.
        writeModule(
            name = "ok-dsl-hooks",
            buildKts = $$"""
                import com.xalitoria.k2wasm.core.OptimizationProfile
                import com.xalitoria.k2wasm.core.WasmValue
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    customProfileSpec.set(OptimizationProfile.TINY.toSpec().copy(cliName = "custom-tiny"))
                    binaryPass { bytes ->
                        println("BINARY_PASS_RAN=${bytes.size}")
                        bytes
                    }
                    bloatHintRule { _, _, _, _ -> listOf("DSL_CUSTOM_HINT") }
                    contract {
                        allowImport("env", "inc", signature = "(i32) -> i32")
                        requireExport("go", signature = "(i32) -> i32")
                        rule { emptyList() }
                    }
                    verify {
                        hostImport("env.inc") { args, _ ->
                            val v = (args[0] as WasmValue.I32).value
                            listOf(WasmValue.I32(v + 100))
                        }
                        smokeCall("go", args = listOf(7), expectedI32 = 107)
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package hooks
                import kotlin.wasm.WasmExport
                import kotlin.wasm.WasmImport

                @WasmImport("env", "inc")
                external fun inc(x: Int): Int

                @WasmExport("go")
                fun go(x: Int): Int = inc(x)
            """.trimIndent(),
        )

        writeModule(
            name = "ok-hook-cache",
            buildKts = hookCacheBuildKts(mode = "none"),
            sourceKt = """
                package hookcache
                import kotlin.wasm.WasmExport
                @WasmExport("id")
                fun id(x: Int): Int = x
            """.trimIndent(),
        )

        writeModule(
            name = "bad-noalloc-inline-ctor-ref",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    ir { noAllocMode("error") }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                import kotlin.wasm.WasmExport
                class Box(val v: Int)
                @WasmNoAlloc
                @WasmExport("mk")
                fun mk(x: Int): Int = x.let(::Box).v
            """.trimIndent(),
        )

        writeModule(
            name = "bad-forbid-prop",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    ir {
                        forbiddenApiMode("error")
                        forbidApi("bad.Holder.secret")
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import kotlin.wasm.WasmExport
                object Holder { val secret: Int = 9 }
                @WasmExport("readSecret")
                fun readSecret(): Int = Holder.secret
            """.trimIndent(),
        )

        writeModule(
            name = "bad-forbid-stripped-require",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    ir {
                        forbiddenApiMode("error")
                        forbidApi("kotlin.text.Regex")
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import kotlin.wasm.WasmExport
                @WasmExport("chk")
                fun chk(x: Int): Int {
                    require(x > 0) { Regex("a").pattern }
                    return x
                }
            """.trimIndent(),
        )

        // Lazy precondition message lambda must be allowed under @WasmNoAlloc in BOTH debug and tiny.
        for ([modName, prof] in listOf("ok-noalloc-debug" to "debug", "ok-noalloc-tiny" to "tiny")) {
            writeModule(
                name = modName,
                buildKts = """
                    plugins { id("com.xalitoria.k2wasm") }
                    k2wasm {
                        profile("$prof")
                        ir { noAllocMode("error") }
                    }
                """.trimIndent(),
                sourceKt = $$"""
                    package noallocok
                    import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                    import kotlin.wasm.WasmExport

                    @WasmNoAlloc
                    @WasmExport("checked")
                    fun checked(x: Int): Int {
                        require(x >= 0) { "negative value: $x" }
                        return x
                    }
                """.trimIndent(),
            )
        }

        writeModule(
            name = "bad-noalloc-cursor",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    ir { noAllocMode("error") }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import com.xalitoria.k2wasm.runtime.ScratchBuffer
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                import com.xalitoria.k2wasm.runtime.withCursor
                import kotlin.wasm.WasmExport

                @WasmNoAlloc
                fun badCursor(buf: ScratchBuffer): Int = buf.withCursor { it.readByte().toInt() }

                @WasmExport("stub")
                fun stub(): Int = 0
            """.trimIndent(),
        )

        writeModule(
            name = "bad-noalloc-allocates",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    ir { noAllocMode("error") }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import com.xalitoria.k2wasm.runtime.WasmAllocates
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                import kotlin.wasm.WasmExport

                @WasmAllocates
                fun helper(): Int = 1

                @WasmNoAlloc
                @WasmExport("caller")
                fun caller(): Int = helper()
            """.trimIndent(),
        )

        writeModule(
            name = "bad-forbid-ctor",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    ir {
                        forbiddenApiMode("error")
                        forbidApi("kotlin.text.Regex")
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import kotlin.wasm.WasmExport
                @WasmExport("useRegex")
                fun useRegex(): Int = Regex("a").pattern.length
            """.trimIndent(),
        )

        writeModule(
            name = "bad-forbid-ref",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    ir {
                        forbiddenApiMode("error")
                        forbidApi("kotlin.io.println")
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package bad
                import kotlin.wasm.WasmExport
                @WasmExport("useRef")
                fun useRef(): Int {
                    val fn: (Int) -> Unit = ::println
                    fn(1)
                    return 0
                }
            """.trimIndent(),
        )

        writeModule(
            name = "bad-dup-overload",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm { profile("tiny") }
            """.trimIndent(),
            sourceKt = """
                package bad
                import kotlin.wasm.WasmExport
                @WasmExport("ov")
                fun ov(a: Int): Int = a
                @WasmExport("ov")
                fun ov(a: Long): Long = a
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
        val isWindows = System.getProperty("os.name").lowercase().contains("windows")
        val tasks = buildList {
            add(":ok-reactor:k2wasmBuild")
            add(":ok-reactor:k2wasmSaveBaseline")
            add(":ok-reactor:k2wasmDiff")
            add(":ok-outbound:k2wasmVerify")
            if (!isWindows) {
                add(":ok-component:k2wasmBuild")
                add(":ok-wit-bindings:k2wasmBuild")
            }
        }
        val result = runner(*tasks.toTypedArray()).build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":ok-reactor:k2wasmVerify")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":ok-outbound:k2wasmVerify")?.outcome)
        if (!isWindows) {
            assertEquals(TaskOutcome.SUCCESS, result.task(":ok-component:k2wasmComponentize")?.outcome)
            assertEquals(TaskOutcome.SUCCESS, result.task(":ok-component:k2wasmPack")?.outcome)
            assertEquals(TaskOutcome.SUCCESS, result.task(":ok-wit-bindings:k2wasmGenerateWitBindings")?.outcome)
            assertEquals(TaskOutcome.SUCCESS, result.task(":ok-wit-bindings:k2wasmComponentize")?.outcome)
            val witCompFile = File(workspaceDir, "ok-wit-bindings/build/k2wasm/ok-wit-bindings.component.wasm")
            assertTrue(witCompFile.isFile, "Expected componentized WIT bindings output")
            val witCompBytes = witCompFile.readBytes()
            assertEquals(0x0D.toByte(), witCompBytes[4])
            assertEquals(0x01.toByte(), witCompBytes[6])
            val realWasmTools = ComponentPipeline.findExecutable("wasm-tools")
            if (realWasmTools != null) {
                val witExtract = ProcessCommandExecutor.execute(
                    command = listOf(realWasmTools.absolutePath, "component", "wit", witCompFile.absolutePath),
                    timeoutSeconds = ProcessCommandExecutor.DEFAULT_TIMEOUT_SECONDS,
                )
                assertEquals(0, witExtract.exitCode, "wasm-tools component wit failed:\n${witExtract.output}")
                assertTrue("import demo:wit/host@0.1.0;" in witExtract.output, witExtract.output)
                assertTrue("export demo:wit/api@0.1.0;" in witExtract.output, witExtract.output)
            }
            val compReport = File(workspaceDir, "ok-component/build/k2wasm/ok-component-report.txt").readText()
            assertTrue(!compReport.contains("leave dropComponentModelExports = true"), compReport)
            val addonZip = File(workspaceDir, "ok-component/build/dist/ok.addon")
            assertTrue(addonZip.isFile)
            ZipFile(addonZip).use { archive ->
                val packedBytes = archive.getInputStream(archive.getEntry("addon.wasm")).readBytes()
                // Verify k2wasmPack packed the component binary (\0asm\x0d\x00\x01\x00), not the core module.
                assertEquals(0x0D.toByte(), packedBytes[4])
                assertEquals(0x01.toByte(), packedBytes[6])
                val compAbi = archive.getInputStream(archive.getEntry("abi.json")).bufferedReader().readText()
                val expectedSha = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(packedBytes)
                    .toHexString()
                assertTrue(compAbi.contains("\"format\": \"component\""), compAbi)
                assertTrue(compAbi.contains("\"sha256\": \"$expectedSha\""), compAbi)
                assertTrue(compAbi.contains("\"coreModule\":"), compAbi)
            }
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

        val badCursor = runner(":bad-noalloc-cursor:compileKotlinWasmWasi").buildAndFail()
        assertTrue(badCursor.output.contains("@WasmNoAlloc"), badCursor.output)

        val badAllocates = runner(":bad-noalloc-allocates:compileKotlinWasmWasi").buildAndFail()
        assertTrue(badAllocates.output.contains("@WasmNoAlloc"), badAllocates.output)

        val badCtor = runner(":bad-forbid-ctor:compileKotlinWasmWasi").buildAndFail()
        assertTrue(badCtor.output.contains("kotlin.text.Regex"), badCtor.output)

        val badRef = runner(":bad-forbid-ref:compileKotlinWasmWasi").buildAndFail()
        assertTrue(badRef.output.contains("kotlin.io.println"), badRef.output)

        val badOverload = runner(":bad-dup-overload:compileKotlinWasmWasi").buildAndFail()
        assertTrue(badOverload.output.contains("Duplicate @WasmExport('ov')"), badOverload.output)

        val badInlineCtorRef = runner(":bad-noalloc-inline-ctor-ref:compileKotlinWasmWasi").buildAndFail()
        assertTrue(badInlineCtorRef.output.contains("@WasmNoAlloc"), badInlineCtorRef.output)

        val badProp = runner(":bad-forbid-prop:compileKotlinWasmWasi").buildAndFail()
        assertTrue(badProp.output.contains("bad.Holder.secret"), badProp.output)

        val badStripped = runner(":bad-forbid-stripped-require:compileKotlinWasmWasi").buildAndFail()
        assertTrue(badStripped.output.contains("kotlin.text.Regex"), badStripped.output)
    }

    @Test
    fun `supports wasmJs coexistence, CLI override precedence, and cross-profile lazy precondition noAlloc`() {
        val eff = runner(
            ":ok-coexist-wasmjs:printEffective",
            ":ok-coexist-wasmjs:compileKotlinWasmJs",
            ":ok-coexist-wasmjs:k2wasmVerify",
            ":ok-noalloc-debug:compileKotlinWasmWasi",
            ":ok-noalloc-tiny:compileKotlinWasmWasi",
            "-Pk2wasm.symbolMap=true",
            "-Pk2wasm.baseline=custom-base.json",
            "-Pk2wasm.wasmtime=false",
            "-Pk2wasm.wasmTools=/custom/wasm-tools",
        ).build()
        assertTrue(eff.output.contains("EFF_SYM=true"), eff.output)
        assertTrue(eff.output.contains("EFF_BASE=custom-base.json"), eff.output)
        assertTrue(eff.output.contains("EFF_WT=false"), eff.output)
        assertTrue(eff.output.contains("EFF_TOOLS=/custom/wasm-tools"), eff.output)

        val effOpt = runner(
            ":ok-coexist-wasmjs:printEffective",
            "-Pk2wasm.wasmOpt=/custom/wasm-opt",
        ).build()
        assertTrue(effOpt.output.contains("EFF_OPT=/custom/wasm-opt"), effOpt.output)

        val customTarget = runner(":ok-custom-target:printTargets", ":ok-custom-target:k2wasmVerify").build()
        assertTrue(customTarget.output.contains("TARGETS=[metadata, server]"), customTarget.output)
        assertTrue(customTarget.output.contains("EFF_TARGET_NAME=server"), customTarget.output)

        val cliTargetOverride = runner(":ok-cli-target:printTargets", "-Pk2wasm.targetName=cliWasi").build()
        assertTrue(cliTargetOverride.output.contains("EFF_TARGET_NAME=cliWasi"), cliTargetOverride.output)
        assertTrue(cliTargetOverride.output.contains("TARGETS=[cliWasi, metadata]"), cliTargetOverride.output)

        val hooks = runner(":ok-dsl-hooks:k2wasmBuild", "--no-configuration-cache").build()
        assertTrue(hooks.output.contains("BINARY_PASS_RAN="), hooks.output)
        assertTrue(hooks.output.contains("DSL_CUSTOM_HINT"), hooks.output)
        assertTrue(hooks.output.contains("go(7): ok, ret=107"), hooks.output)

        val hooksCliDebug = runner(":ok-dsl-hooks:k2wasmReport", "-Pk2wasm.profile=debug", "--no-configuration-cache").build()
        assertTrue(hooksCliDebug.output.contains("overrides DSL customProfileSpec"), hooksCliDebug.output)
        assertTrue(hooksCliDebug.output.contains("profile=debug"), hooksCliDebug.output)
    }

    private fun hookCacheBuildKts(mode: String): String = when (mode) {
        "none" -> """
            plugins { id("com.xalitoria.k2wasm") }
            k2wasm {
                profile("tiny")
                contract {
                    requireExport("id", signature = "(i32) -> i32")
                    allowedCustomSections.add("x")
                }
            }
        """.trimIndent() + "\n"
        "fail" -> """
            import com.xalitoria.k2wasm.core.ContractViolation
            plugins { id("com.xalitoria.k2wasm") }
            k2wasm {
                profile("tiny")
                binaryPass { bytes -> bytes + byteArrayOf(0, 3, 1, 'x'.code.toByte(), 42) }
                contract {
                    requireExport("id", signature = "(i32) -> i32")
                    allowedCustomSections.add("x")
                    rule { listOf(ContractViolation("HOOK_FAIL", "blocked by rule")) }
                }
            }
        """.trimIndent() + "\n"
        "pass-edited" -> """
            plugins { id("com.xalitoria.k2wasm") }
            k2wasm {
                profile("tiny")
                binaryPass { bytes -> bytes + byteArrayOf(0, 3, 1, 'x'.code.toByte(), 99) }
                bloatHintRule { _, _, _, _ -> listOf("HINT_V1") }
                contract {
                    requireExport("id", signature = "(i32) -> i32")
                    allowedCustomSections.add("x")
                    rule {
                        println("HOOK_RULE_EDITED")
                        emptyList()
                    }
                }
            }
        """.trimIndent() + "\n"
        else -> error("Unknown mode: $mode")
    }

    @Test
    fun `DSL hooks invalidate build cache and up-to-date checks across 0-1-1-0 transitions`() {
        val buildFile = File(workspaceDir, "ok-hook-cache/build.gradle.kts")
        val outWasm = File(workspaceDir, "ok-hook-cache/build/k2wasm/ok-hook-cache.wasm")

        // 0 hooks: populate local build cache cleanly with configuration cache enabled (verifies predicate serialization).
        buildFile.writeText(hookCacheBuildKts("none"))
        val r0 = runner(":ok-hook-cache:k2wasmBuild", "--build-cache", "--configuration-cache").build()
        assertEquals(TaskOutcome.SUCCESS, r0.task(":ok-hook-cache:k2wasmReport")?.outcome)
        val baselineBytes = outWasm.readBytes()

        // 0 -> 1: adding a mutating binaryPass and failing contract.rule must execute (not UP-TO-DATE / FROM-CACHE).
        buildFile.writeText(hookCacheBuildKts("fail"))
        val r1 = runner(":ok-hook-cache:k2wasmVerify", "--build-cache", "--no-configuration-cache").buildAndFail()
        assertEquals(TaskOutcome.SUCCESS, r1.task(":ok-hook-cache:k2wasmOptimize")?.outcome)
        assertEquals(baselineBytes.size + 5, outWasm.readBytes().size)
        assertEquals(42.toByte(), outWasm.readBytes().last())
        assertEquals(TaskOutcome.FAILED, r1.task(":ok-hook-cache:k2wasmVerify")?.outcome)
        assertTrue(r1.output.contains("blocked by rule"), r1.output)

        // 1 -> 1: editing hooks in place must re-execute optimize, verify, and report.
        buildFile.writeText(hookCacheBuildKts("pass-edited"))
        val r2 = runner(":ok-hook-cache:k2wasmBuild", "--build-cache", "--no-configuration-cache").build()
        assertEquals(TaskOutcome.SUCCESS, r2.task(":ok-hook-cache:k2wasmOptimize")?.outcome)
        assertEquals(99.toByte(), outWasm.readBytes().last())
        assertEquals(TaskOutcome.SUCCESS, r2.task(":ok-hook-cache:k2wasmVerify")?.outcome)
        assertTrue(r2.output.contains("HOOK_RULE_EDITED"), r2.output)
        assertEquals(TaskOutcome.SUCCESS, r2.task(":ok-hook-cache:k2wasmReport")?.outcome)
        assertTrue(r2.output.contains("HINT_V1"), r2.output)

        // 1 -> 0: removing hooks must invalidate stale outputs (restoring unmutated bytes) and keep report uncached.
        buildFile.writeText(hookCacheBuildKts("none"))
        val r3 = runner(":ok-hook-cache:k2wasmBuild", "--build-cache", "--no-configuration-cache").build()
        val optOutcome = r3.task(":ok-hook-cache:k2wasmOptimize")?.outcome
        assertTrue(optOutcome in setOf(TaskOutcome.SUCCESS, TaskOutcome.FROM_CACHE), "Unexpected opt outcome: $optOutcome")
        assertTrue(baselineBytes.contentEquals(outWasm.readBytes()), "Expected baseline .wasm bytes after removing binaryPass")
        val verifyOutcome = r3.task(":ok-hook-cache:k2wasmVerify")?.outcome
        assertTrue(verifyOutcome in setOf(TaskOutcome.SUCCESS, TaskOutcome.FROM_CACHE), "Unexpected verify outcome: $verifyOutcome")
        assertEquals(TaskOutcome.SUCCESS, r3.task(":ok-hook-cache:k2wasmReport")?.outcome)
        assertTrue(!r3.output.contains("HINT_V1"), r3.output)
    }
}
