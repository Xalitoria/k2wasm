package com.xalitoria.k2wasm.core

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WitKotlinGeneratorTest {

    @Test
    fun `parses records variants enums flags options results tuples and lists`() {
        val wit = """
            /// Demo package.
            package acme:demo@1.2.3;

            interface types {
                /// A color.
                type color = u32;

                enum mode {
                    fast,
                    accurate,
                }

                flags perms {
                    read,
                    write,
                    exec,
                }

                record header {
                    name: string,
                    color: color,
                    tags: list<string>,
                    raw: list<u8>,
                    ratio: tuple<f32, f64>,
                    meta: option<option<u32>>,
                }

                variant event {
                    ping,
                    msg(string),
                    data(tuple<string, f64>),
                    %object(header),
                }
            }

            interface host {
                use types.{event, mode, perms};
                log: func(level: mode, text: string);
                check: func(p: perms) -> result<bool, string>;
            }

            interface handler {
                use types.{event, header};
                on-event: func(ev: event) -> result<header, string>;
            }

            world plugin {
                import host;
                export handler;
            }
        """.trimIndent()

        val doc = WitParser.parse(wit, "demo.wit")
        assertEquals("acme:demo@1.2.3", doc.packageName?.formatted)
        assertEquals(3, doc.interfaces.size)
        assertEquals(1, doc.worlds.size)

        val result = WitKotlinGenerator.generate(
            doc,
            WitBindingsConfig(
                packageName = "com.acme.demo.bindings",
                world = "plugin",
                exportImpls = mapOf("handler" to "com.acme.demo.MyHandler"),
            ),
        )

        assertEquals("plugin", result.worldName)
        assertTrue("com/acme/demo/bindings/Types.kt" in result.files)
        assertTrue("com/acme/demo/bindings/CabiRuntime.kt" in result.files)
        assertTrue("com/acme/demo/bindings/Imports.kt" in result.files)
        assertTrue("com/acme/demo/bindings/Exports.kt" in result.files)

        val typesKt = result.files.getValue("com/acme/demo/bindings/Types.kt")
        assertTrue("public typealias Color = UInt" in typesKt)
        assertTrue("public enum class Mode" in typesKt)
        assertTrue("public value class Perms(public val bits: UInt)" in typesKt)
        assertTrue("public data class Header(" in typesKt)
        assertTrue("public val raw: ByteArray," in typesKt)
        assertTrue("override fun equals(other: Any?): Boolean" in typesKt)
        assertTrue("WitOption<UInt?>" in typesKt)
        assertTrue("public sealed interface Event" in typesKt)
        assertTrue("public data class Object(public val value: com.acme.demo.bindings.Header) : Event" in typesKt)

        // Verify Canonical ABI variant flat-type joining for `event`:
        // ping=[], msg=[i32,i32], data=[i32,i32,f64], object=[i32,i32,i32,i32,i32,i32,i32,f32,f64,i32,i32,i32]
        // Joined payload slots have f64 at index 2 joined with i32 -> i64!
        assertEquals("(i32, i32, i32) -> ()", result.expectedImports["acme:demo/host@1.2.3.log"])
        assertEquals("(i32, i32) -> ()", result.expectedImports["acme:demo/host@1.2.3.check"])
        assertTrue("acme:demo/handler@1.2.3#on-event" in result.expectedExports)
        assertEquals("(i32) -> ()", result.expectedExports["cabi_post_acme:demo/handler@1.2.3#on-event"])

        val exportsKt = result.files.getValue("com/acme/demo/bindings/Exports.kt")
        assertTrue("com.acme.demo.MyHandler" in exportsKt)
        assertTrue("@WasmExport(\"acme:demo/handler@1.2.3#on-event\")" in exportsKt)
        assertTrue("@WasmExport(\"cabi_post_acme:demo/handler@1.2.3#on-event\")" in exportsKt)
    }

    @Test
    fun `rejects cyclic types unknown exports unsupported resources and invalid package names`() {
        val cyclic = """
            package test:bad@0.1.0;
            interface t {
                record a { b: b }
                record b { a: a }
            }
            world w {
                export t;
            }
        """.trimIndent()
        val cyclicDoc = WitParser.parse(cyclic)
        val cyclicErr = assertFailsWith<IllegalArgumentException> {
            WitKotlinGenerator.generate(cyclicDoc, WitBindingsConfig(packageName = "com.test"))
        }
        assertTrue("Cyclic" in cyclicErr.message.orEmpty())

        val resourceWit = """
            package test:res@0.1.0;
            interface i {
                resource handle {
                    id: func() -> u32;
                }
            }
        """.trimIndent()
        val resErr = assertFailsWith<IllegalArgumentException> {
            WitParser.parse(resourceWit)
        }
        assertTrue("resource" in resErr.message.orEmpty())

        val validDoc = WitParser.parse(
            """
            package test:ok@0.1.0;
            interface api { ping: func() -> u32; }
            world w { export api; }
            """.trimIndent(),
        )
        assertFailsWith<IllegalArgumentException> {
            WitKotlinGenerator.generate(
                validDoc,
                WitBindingsConfig(packageName = "com.test", exportImpls = mapOf("typo" to "com.test.Impl")),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            WitBindingsConfig(packageName = "not valid!")
        }
        assertFailsWith<IllegalArgumentException> {
            WitBindingsConfig(packageName = "com.test", encoding = "compact-utf16")
        }
    }

    @Test
    fun `handles multi-file WIT directory and cleans stale generated files`() {
        val tmp = Files.createTempDirectory("k2wasm-wit-dir").toFile()
        try {
            val witDir = File(tmp, "wit").apply { mkdirs() }
            File(witDir, "types.wit").writeText(
                """
                package multi:pkg@0.1.0;
                interface shared {
                    record point { x: f32, y: f32 }
                }
                """.trimIndent(),
            )
            File(witDir, "world.wit").writeText(
                """
                package multi:pkg@0.1.0;
                interface ops {
                    use shared.{point};
                    scale: func(p: point, factor: f32) -> point;
                }
                world app {
                    export ops;
                }
                """.trimIndent(),
            )
            val outDir = File(tmp, "gen").apply { mkdirs() }
            val stale = File(outDir, "com/multi/Stale.kt").apply {
                parentFile.mkdirs()
                writeText("// stale")
            }

            val result = WitKotlinGenerator.generateToDirectory(
                witPath = witDir,
                config = WitBindingsConfig(packageName = "com.multi"),
                outputDirectory = outDir,
            )

            assertEquals("(f32, f32, f32) -> i32", result.expectedExports["multi:pkg/ops@0.1.0#scale"])
            assertFalse(stale.exists(), "Stale .kt file should be deleted")
            assertTrue(File(outDir, "com/multi/Types.kt").isFile)
            assertTrue(File(outDir, "com/multi/Exports.kt").isFile)
            assertFalse(File(outDir, "com/multi/Imports.kt").exists())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `computes exact Canonical ABI layouts and indirect params above 16 flat slots`() {
        val wit = """
            package abi:test@0.1.0;
            interface wide {
                record big {
                    a: u64, b: u64, c: u64, d: u64,
                    e: u64, f: u64, g: u64, h: u64,
                    i: u64, j: u64, k: u64, l: u64,
                    m: u64, n: u64, o: u64, p: u64,
                    q: u64,
                }
                take-big: func(x: big) -> u64;
            }
            world w {
                import wide;
                export wide;
            }
        """.trimIndent()
        val doc = WitParser.parse(wit)
        val res = WitKotlinGenerator.generate(doc, WitBindingsConfig(packageName = "abi.test"))
        // 17 flat params > MAX_FLAT_PARAMS (16) -> indirect single i32 pointer, single i64 return
        assertEquals("(i32) -> i64", res.expectedImports["abi:test/wide@0.1.0.take-big"])
        assertEquals("(i32) -> i64", res.expectedExports["abi:test/wide@0.1.0#take-big"])
        assertFalse("cabi_post_abi:test/wide@0.1.0#take-big" in res.expectedExports)
    }

    @Test
    fun `handles UTF-16 encoding and single-element or 4-element tuples`() {
        val wit = """
            package enc:test@0.1.0;
            interface api {
                echo: func(s: string, quad: tuple<u8, u16, u32, u64>) -> string;
            }
            world w {
                export api;
            }
        """.trimIndent()
        val doc = WitParser.parse(wit)
        val res = WitKotlinGenerator.generate(doc, WitBindingsConfig(packageName = "enc.test", encoding = "utf16"))
        val runtime = res.files.getValue("enc/test/CabiRuntime.kt")
        assertTrue("CharArray(len)" in runtime)
        assertTrue("len * 2" in runtime)
        val types = res.files.getValue("enc/test/Types.kt")
        assertTrue("public data class WitTuple4<T0, T1, T2, T3>" in types)
    }

    @Test
    fun `emits expected type binding for world-level function exportImpls so lambdas infer parameter types`() {
        val wit = """
            package fn:test@0.1.0;
            world w {
                export ping: func(n: u32) -> u32;
            }
        """.trimIndent()
        val doc = WitParser.parse(wit)
        val res = WitKotlinGenerator.generate(
            doc,
            WitBindingsConfig(
                packageName = "fn.test",
                exportImpls = mapOf("ping" to "{ n -> n + 1u }"),
            ),
        )
        val exportsKt = res.files.getValue("fn/test/Exports.kt")
        assertTrue("val created: (UInt) -> UInt = { n -> n + 1u }" in exportsKt, exportsKt)
    }
}
