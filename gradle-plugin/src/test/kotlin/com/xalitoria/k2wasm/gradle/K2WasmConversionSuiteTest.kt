package com.xalitoria.k2wasm.gradle

import com.xalitoria.k2wasm.core.WasmBinaryInspector
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end conversion test suite progressing from pure-MVP scalar arithmetic through control
 * flow, IR stripping, stateful reactors, WasmGC OOP/generics/collections, exceptions, linear-memory
 * `ScratchBuffer` ABI marshaling, UTF-8 string parsing, complex stateful KMP algorithms, multi-module
 * KMP dependencies, WASI command executables, runtime targets, configuration-cache reuse, and
 * negative compiler/contract/bundle diagnostics.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class K2WasmConversionSuiteTest {
    private lateinit var workspaceDir: File
    private val wasmtimeExecutable: File? by lazy { findCachedWasmtime() }

    private val k2wasmRoot: String by lazy {
        System.getProperty("k2wasm.rootDir") ?: File("..").canonicalPath
    }

    private val d: String = "$"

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
            rootProject.name = "k2wasm-conversion-suite"
            include(
                ":t01-scalars",
                ":t02-control-ir",
                ":t03-stateful-reactor",
                ":t04-gc-types",
                ":t05-exceptions",
                ":t06-scratch-abi",
                ":t07-strings-codec",
                ":t08-complex-kmp",
                ":t09-shared-lib",
                ":t09-consumer",
                ":t10-cli-exe",
                ":t11-conservative-gc",
                ":t12-no-binaryen",
                ":neg-noalloc-str",
                ":neg-noalloc-list",
                ":neg-noalloc-lambda",
                ":neg-noalloc-class",
                ":neg-bad-fuel-zero",
                ":neg-bad-cap-blank",
                ":neg-dup-export-implicit",
                ":neg-undoc-cap",
                ":neg-fuel-exceeded",
                ":neg-sig-mismatch",
                ":neg-unbound-import",
                ":neg-forbid-bundle",
            )
            """.trimIndent() + "\n",
        )
        File(workspaceDir, "gradle.properties").writeText(
            """
            kotlin.code.style=official
            kotlin.mpp.stability.nowarn=true
            org.gradle.parallel=true
            org.gradle.caching=true
            org.gradle.workers.max=4
            org.gradle.jvmargs=-Xmx4g -XX:MaxMetaspaceSize=1g
            kotlin.daemon.jvmargs=-Xmx3g
            """.trimIndent() + "\n",
        )
        File(workspaceDir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("multiplatform") version "2.5.0" apply false
                id("com.xalitoria.k2wasm") apply false
            }
            """.trimIndent() + "\n",
        )

        writeT01Scalars()
        writeT02ControlIr()
        writeT03StatefulReactor()
        writeT04GcTypes()
        writeT05Exceptions()
        writeT06ScratchAbi()
        writeT07StringsCodec()
        writeT08ComplexKmp()
        writeT09MultiModule()
        writeT10CliExe()
        writeT11ConservativeGc()
        writeT12NoBinaryen()
        writeNegativeModules()
    }

    private fun writeT01Scalars() {
        writeModule(
            name = "t01-scalars",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    runtimeTarget("chasm")
                    strictReactor()
                    dropExports.add("memory")
                    ir { noAllocMode = "error" }
                    contract {
                        requireExport("noop", signature = "() -> ()")
                        requireExport("add_i32", signature = "(i32, i32) -> i32")
                        requireExport("mix_i64", signature = "(i64, i64) -> i64")
                        requireExport("fma_f32", signature = "(f32, f32, f32) -> f32")
                        requireExport("fma_f64", signature = "(f64, f64, f64) -> f64")
                        requireExport("bool_xor", signature = "(i32, i32) -> i32")
                        requireExport("unsigned_mul", signature = "(i32, i32) -> i32")
                        requireExport("sat_i32", signature = "(f64) -> i32")
                        requireExport("neg_zero_bits", signature = "(f64) -> i64")
                        requireExport("is_nan_f64", signature = "(f64) -> i32")
                    }
                    verify {
                        smokeCall("noop")
                        smokeCall("add_i32", listOf(Int.MAX_VALUE, 1), expectedI32 = Int.MIN_VALUE)
                        smokeCall("bit_ops", listOf(0b10110), expectedI32 = (0b10110.countOneBits() shl 8) or (0b10110.rotateLeft(2) and 0xFF))
                        smokeCall("bool_xor", listOf(1, 0), expectedI32 = 1)
                        smokeCall("bool_xor", listOf(1, 1), expectedI32 = 0)
                        smokeCall("narrow_sum", listOf(-56, -1000, 65), expectedI32 = -991)
                        smokeCall("narrow_trunc", listOf(200), expectedI32 = -56)
                        smokeCall("unsigned_mul", listOf(0x10001, 0xFFFF), expectedI32 = (0x10001u * 0xFFFFu).toInt())
                        smokeCallTyped("mix_i64", listOf(i64(0x1_0000_0000L), i64(-1L)), expected = i64(0xFFFF_FFFFL))
                        smokeCallTyped("fma_f32", listOf(f32(1.5f), f32(4.0f), f32(-2.25f)), expected = f32(3.75f))
                        smokeCallTyped("fma_f64", listOf(f64(2.5), f64(-3.0), f64(10.25)), expected = f64(2.75))
                        smokeCallTyped("sat_i32", listOf(f64(Double.NaN)), expected = i32(0))
                        smokeCallTyped("sat_i32", listOf(f64(1e30)), expected = i32(Int.MAX_VALUE))
                        smokeCallTyped("sat_i32", listOf(f64(-1e30)), expected = i32(Int.MIN_VALUE))
                        smokeCallTyped("neg_zero_bits", listOf(f64(-0.0)), expected = i64((-0.0).toRawBits()))
                        smokeCallTyped("is_nan_f64", listOf(f64(Double.NaN)), expected = i32(1))
                        smokeCallTyped("is_nan_f64", listOf(f64(1.0)), expected = i32(0))
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package t01
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                import kotlin.wasm.WasmExport

                @WasmNoAlloc @WasmExport("noop") fun noop() {}
                @WasmNoAlloc @WasmExport("add_i32") fun addI32(a: Int, b: Int): Int = a + b
                @WasmNoAlloc @WasmExport("bit_ops") fun bitOps(x: Int): Int = (x.countOneBits() shl 8) or (x.rotateLeft(2) and 0xFF)
                @WasmNoAlloc @WasmExport("bool_xor") fun boolXor(a: Boolean, b: Boolean): Boolean = a xor b
                @WasmNoAlloc @WasmExport("narrow_sum") fun narrowSum(a: Byte, b: Short, c: Int): Int = a.toInt() + b.toInt() + c.toChar().code
                @WasmNoAlloc @WasmExport("narrow_trunc") fun narrowTrunc(x: Int): Int = x.toByte().toInt()
                @WasmNoAlloc @WasmExport("unsigned_mul") fun unsignedMul(a: Int, b: Int): Int = (a.toUInt() * b.toUInt()).toInt()
                @WasmNoAlloc @WasmExport("mix_i64") fun mixI64(a: Long, b: Long): Long = a + b
                @WasmNoAlloc @WasmExport("fma_f32") fun fmaF32(a: Float, b: Float, c: Float): Float = a * b + c
                @WasmNoAlloc @WasmExport("fma_f64") fun fmaF64(a: Double, b: Double, c: Double): Double = a * b + c
                @WasmNoAlloc @WasmExport("sat_i32") fun satI32(x: Double): Int = x.toInt()
                @WasmNoAlloc @WasmExport("neg_zero_bits") fun negZeroBits(x: Double): Long = x.toRawBits()
                @WasmNoAlloc @WasmExport("is_nan_f64") fun isNaNF64(x: Double): Int = if (x.isNaN()) 1 else 0
            """.trimIndent(),
        )
    }

    private fun writeT02ControlIr() {
        writeModule(
            name = "t02-control-ir",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    runtimeTarget("chasm")
                    strictReactor()
                    dropExports.add("memory")
                    ir { noAllocMode = "error" }
                    verify {
                        smokeCall("classify", listOf(0), expectedI32 = 10)
                        smokeCall("classify", listOf(2), expectedI32 = 30)
                        smokeCall("classify", listOf(50), expectedI32 = 100)
                        smokeCall("classify", listOf(-5), expectedI32 = -1)
                        smokeCall("sum_tail", listOf(10_000), expectedI32 = 50_005_000)
                        smokeCall("gcd", listOf(462, 1071), expectedI32 = 21)
                        smokeCall("div_i32", listOf(42, 6), expectedI32 = 7)
                        smokeCall("div_i32", listOf(Int.MIN_VALUE, -1), expectedI32 = Int.MIN_VALUE)
                        smokeCall("div_i32", listOf(42, 0), expectTrap = true)
                        smokeCall("unsigned_div", listOf(-2, 2), expectedI32 = Int.MAX_VALUE)
                        smokeCallTyped("div_i64", listOf(i64(Long.MIN_VALUE), i64(-1L)), expected = i64(Long.MIN_VALUE))
                        smokeCallTyped("div_i64", listOf(i64(42L), i64(0L)), expectTrap = true)
                        smokeCall("matrix_break", listOf(5), expectedI32 = 24)
                        smokeCall("noalloc_inline", listOf(10), expectedI32 = 65)
                        smokeCall("guard_req", listOf(7), expectedI32 = 14)
                        smokeCall("guard_req", listOf(-1), expectTrap = true)
                        smokeCall("guard_chk", listOf(3), expectedI32 = 9)
                        smokeCall("guard_chk", listOf(0), expectTrap = true)
                        smokeCall("unwrap_int", listOf(1, 41), expectedI32 = 42)
                        smokeCall("unwrap_int", listOf(0, 41), expectTrap = true)
                        smokeCall("unwrap_int_once", expectedI32 = 1077)
                        smokeCall("unwrap_vc", listOf(1, 99), expectedI32 = 99)
                        smokeCall("unwrap_vc", listOf(0, 99), expectTrap = true)
                        smokeCall("unwrap_box", listOf(1, 55), expectedI32 = 55)
                        smokeCall("unwrap_box", listOf(0, 55), expectTrap = true)
                        smokeCall("unwrap_gen", listOf(1, 33), expectedI32 = 33)
                        smokeCall("unwrap_gen", listOf(0, 33), expectTrap = true)
                        smokeCallTyped("unwrap_long", listOf(i32(1), i64(123_456_789_012L)), expected = i64(123_456_789_013L))
                        smokeCall("always_error", expectTrap = true)
                        smokeCall("always_throw", expectTrap = true)
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package t02
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                import kotlin.wasm.WasmExport

                value class EntityId(val raw: Int)
                class Holder(val value: Int)

                private var sideEffectCount: Int = 0
                private inline fun withStep(value: Int, block: (Int) -> Int): Int = block(value + 1)

                @WasmNoAlloc
                @WasmExport("classify")
                fun classify(n: Int): Int = when (n) {
                    0 -> 10
                    1 -> 20
                    2 -> 30
                    3 -> 40
                    in 10..99 -> 100
                    else -> -1
                }

                @WasmNoAlloc
                private tailrec fun sumTailAcc(n: Int, acc: Int): Int = if (n <= 0) acc else sumTailAcc(n - 1, acc + n)

                @WasmNoAlloc
                @WasmExport("sum_tail")
                fun sumTail(n: Int): Int = sumTailAcc(n, 0)

                @WasmNoAlloc
                @WasmExport("gcd")
                tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

                @WasmNoAlloc @WasmExport("div_i32") fun divI32(a: Int, b: Int): Int = a / b
                @WasmNoAlloc @WasmExport("unsigned_div") fun unsignedDiv(a: Int, b: Int): Int = (a.toUInt() / b.toUInt()).toInt()
                @WasmNoAlloc @WasmExport("div_i64") fun divI64(a: Long, b: Long): Long = a / b

                @WasmNoAlloc
                @WasmExport("matrix_break")
                fun matrixBreak(limit: Int): Int {
                    var sum = 0
                    outer@ for (i in 0 until limit) {
                        for (j in 0 until limit) {
                            if (i == 2 && j == 2) break@outer
                            if (j == 1) continue
                            sum += i + j
                        }
                    }
                    return sum
                }

                @WasmNoAlloc
                @WasmExport("noalloc_inline")
                fun noAllocInline(seed: Int): Int {
                    var acc = EntityId(seed).raw
                    repeat(5) { idx ->
                        acc += withStep(idx) { v -> v * 2 }.let { it - 1 }
                    }
                    // acc = 10 + (1 + 3 + 5 + 7 + 9) = 35; add 30 via do-while
                    var k = 10
                    do {
                        acc += k
                        k -= 2
                    } while (k > 0)
                    return acc
                }

                @WasmExport("guard_req")
                fun guardReq(x: Int): Int {
                    require(x >= 0) { "SECRET_REQ_MARKER_${d}x" }
                    return x * 2
                }

                @WasmExport("guard_chk")
                fun guardChk(x: Int): Int {
                    check(x > 0) { "SECRET_CHK_MARKER_${d}x" }
                    return x * 3
                }

                @WasmExport("unwrap_int")
                fun unwrapInt(flag: Int, value: Int): Int {
                    val opt: Int? = if (flag != 0) value else null
                    return requireNotNull(opt) { "SECRET_RNN_INT" } + 1
                }

                private fun nextNullable(): Int? {
                    sideEffectCount++
                    return 77
                }

                @WasmExport("unwrap_int_once")
                fun unwrapIntOnce(): Int {
                    sideEffectCount = 0
                    val v = requireNotNull(nextNullable()) { "SECRET_RNN_ONCE" }
                    return sideEffectCount * 1000 + v
                }

                @WasmExport("unwrap_vc")
                fun unwrapVc(flag: Int, value: Int): Int {
                    val opt: EntityId? = if (flag != 0) EntityId(value) else null
                    return requireNotNull(opt) { "SECRET_RNN_VC" }.raw
                }

                @WasmExport("unwrap_box")
                fun unwrapBox(flag: Int, value: Int): Int {
                    val opt: Holder? = if (flag != 0) Holder(value) else null
                    return checkNotNull(opt) { "SECRET_CNN_BOX" }.value
                }

                private fun <T : Any> unwrapGeneric(x: T?): T = requireNotNull(x) { "SECRET_RNN_GEN" }

                @WasmExport("unwrap_gen")
                fun unwrapGen(flag: Int, value: Int): Int {
                    val opt: Holder? = if (flag != 0) Holder(value) else null
                    return unwrapGeneric(opt).value
                }

                @WasmExport("unwrap_long")
                fun unwrapLong(flag: Int, value: Long): Long {
                    val opt: Long? = if (flag != 0) value else null
                    return requireNotNull(opt) { "SECRET_RNN_LONG" } + 1L
                }

                @WasmExport("always_error")
                fun alwaysError(): Int = error("SECRET_ERR_MARKER")

                @WasmExport("always_throw")
                fun alwaysThrow(): Int = throw IllegalArgumentException("SECRET_CTOR_MARKER")
            """.trimIndent(),
        )
    }

    private fun writeT03StatefulReactor() {
        // CRC32 of "123456789" (0x31..0x39) is 0xCBF43926 (-873187034 as signed i32).
        writeModule(
            name = "t03-stateful-reactor",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    runtimeTarget("chasm")
                    strictReactor(requireInitialize = true)
                    dropExports.add("memory")
                    verify {
                        smokeCall("get_total", expectedI32 = 100)
                        smokeCall("add_total", listOf(25), expectedI32 = 125)
                        smokeCall("add_total", listOf(-5), expectedI32 = 120)
                        smokeCall("crc32_digits", expectedI32 = 0xCBF43926u.toInt())
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package t03
                import kotlin.wasm.WasmExport

                private object State {
                    var total: Int = 100
                    val crcTable: IntArray = IntArray(256) { i ->
                        var c = i
                        repeat(8) {
                            c = if ((c and 1) != 0) -0x12477ce0 xor (c ushr 1) else c ushr 1
                        }
                        c
                    }
                }

                @WasmExport("get_total") fun getTotal(): Int = State.total

                @WasmExport("add_total")
                fun addTotal(delta: Int): Int {
                    State.total += delta
                    return State.total
                }

                @WasmExport("crc32_digits")
                fun crc32Digits(): Int {
                    var crc = -1
                    for (b in 0x31..0x39) {
                        crc = State.crcTable[(crc xor b) and 0xFF] xor (crc ushr 8)
                    }
                    return crc.inv()
                }
            """.trimIndent(),
        )
    }

    private fun writeT04GcTypes() {
        writeModule(
            name = "t04-gc-types",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    runtimeTarget("chasm")
                    strictReactor()
                    dropExports.add("memory")
                    verify {
                        smokeCall("eval_ast", listOf(5), expectedI32 = 27)
                        smokeCall("eval_ast", listOf(0), expectedI32 = -7)
                        smokeCall("eval_oop", listOf(10), expectedI32 = 147)
                        smokeCall("eval_collections", listOf(6), expectedI32 = 635)
                        smokeCall("eval_closures", listOf(4), expectedI32 = 85)
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package t04
                import kotlin.wasm.WasmExport

                interface Scorable {
                    fun score(): Int
                }

                value class TagScore(val raw: Int) : Scorable {
                    override fun score(): Int = raw * 2
                }

                sealed interface Expr {
                    data class Lit(val v: Int) : Expr
                    data object Input : Expr
                    data class Neg(val e: Expr) : Expr
                    data class Add(val a: Expr, val b: Expr) : Expr
                    data class Mul(val a: Expr, val b: Expr) : Expr
                    data class IfZero(val cond: Expr, val thenBranch: Expr, val elseBranch: Expr) : Expr
                }

                private fun eval(e: Expr, x: Int): Int = when (e) {
                    is Expr.Lit -> e.v
                    Expr.Input -> x
                    is Expr.Neg -> -eval(e.e, x)
                    is Expr.Add -> eval(e.a, x) + eval(e.b, x)
                    is Expr.Mul -> eval(e.a, x) * eval(e.b, x)
                    is Expr.IfZero -> if (eval(e.cond, x) == 0) eval(e.thenBranch, x) else eval(e.elseBranch, x)
                }

                @WasmExport("eval_ast")
                fun evalAst(x: Int): Int {
                    // if (x == 0) -7 else (x * 4) + 7
                    val tree = Expr.IfZero(
                        Expr.Input,
                        Expr.Neg(Expr.Lit(7)),
                        Expr.Add(Expr.Mul(Expr.Input, Expr.Lit(4)), Expr.Lit(7)),
                    )
                    return eval(tree, x)
                }

                abstract class BaseNode(val weight: Int) : Scorable
                class LeafNode(w: Int) : BaseNode(w) { override fun score(): Int = weight }
                class BoostNode(w: Int, val bonus: Int) : BaseNode(w) { override fun score(): Int = weight + bonus }

                private inline fun <reified T> countOf(items: List<Any>): Int {
                    var c = 0
                    for (item in items) if (item is T) c++
                    return c
                }

                enum class Op(val factor: Int) {
                    PLUS(1) { override fun apply(a: Int, b: Int) = a + b },
                    TIMES(2) { override fun apply(a: Int, b: Int) = a * b },
                    ;
                    abstract fun apply(a: Int, b: Int): Int
                }

                data class Point(val x: Int, val y: Int)

                @WasmExport("eval_oop")
                fun evalOop(n: Int): Int {
                    val items: List<Scorable> = listOf(
                        TagScore(n),          // 20 (boxed value class implementing interface)
                        LeafNode(15),         // 15
                        BoostNode(10, 5),     // 15
                        object : Scorable { override fun score(): Int = 30 },
                    )
                    val total = items.sumOf { it.score() } // 80
                    val boosts = countOf<BoostNode>(items) // 1
                    val p1 = Point(3, 4)
                    val p2 = p1.copy(y = 9)
                    val (px, py) = p2
                    val eq = if (p1 == Point(3, 4) && p1 != p2 && p1.hashCode() == Point(3, 4).hashCode()) 10 else 0
                    val enumSum = Op.entries.sumOf { it.apply(n, it.factor) } // (10+1) + (10*2) = 31
                    val castBonus = (items[2] as? BoostNode)?.bonus ?: 0 // 5
                    val extra = px + py + 8 // 3+9+8 = 20? Wait: 80+1+10+31+5+(3+9+8)=147
                    return total + boosts + eq + enumSum + castBonus + extra
                }

                class RingBuffer<T>(private val capacity: Int) {
                    private val items = ArrayDeque<T>(capacity)
                    fun push(v: T) {
                        if (items.size == capacity) items.removeFirst()
                        items.addLast(v)
                    }
                    fun toList(): List<T> = items.toList()
                }

                @WasmExport("eval_collections")
                fun evalCollections(n: Int): Int {
                    val map = HashMap<Int, Int>()
                    val list = ArrayList<Int>()
                    val set = LinkedHashSet<Int>()
                    for (i in 1..n) {
                        val v = (i * 17) % 13
                        map[i] = v
                        list.add(v)
                        set.add(v)
                    }
                    list.sortWith(compareByDescending<Int> { it })
                    val ring = RingBuffer<Int>(3)
                    for (i in 1..n) ring.push(i * 10) // keeps 40, 50, 60 -> sum 150
                    val mapSum = map.values.sum()
                    val topTwo = list[0] * 10 + list[1]
                    val uniqueCount = set.size
                    val ringSum = ring.toList().sum()
                    // For n=6: (i*17)%13 -> i=1:4, i=2:8, i=3:12, i=4:3, i=5:7, i=6:11
                    // mapSum = 45, sorted = [12,11,8,7,4,3], topTwo = 131, uniqueCount = 6, ringSum = 150
                    return ringSum * 3 + topTwo + mapSum + uniqueCount + 3 // 450 + 131 + 45 + 6 + 3 = 635
                }

                fun interface IntTransform {
                    fun apply(x: Int): Int
                }

                private fun triple(x: Int): Int = x * 3

                @WasmExport("eval_closures")
                fun evalClosures(base: Int): Int {
                    val addBase: (Int) -> Int = { it + base }
                    val fnRef: (Int) -> Int = ::triple
                    val sam = IntTransform { addBase(fnRef(it)) }
                    val pipeline: List<(Int) -> Int> = listOf(addBase, fnRef, sam::apply)
                    var cur = 2
                    for (step in pipeline) cur = step(cur)
                    // 2 -> 6 -> 18 -> 58
                    var captured = 0
                    val bump: () -> Unit = { captured += base }
                    repeat(5) { bump() } // 20
                    return cur + captured + 7 // 85
                }
            """.trimIndent(),
        )
    }

    private fun writeT05Exceptions() {
        writeModule(
            name = "t05-exceptions",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("balanced")
                    runtimeTarget("chasm")
                    strictReactor()
                    dropExports.add("memory")
                    verify {
                        smokeCall("catch_custom", listOf(0), expectedI32 = 101)
                        smokeCall("catch_custom", listOf(1), expectedI32 = 202)
                        smokeCall("catch_custom", listOf(2), expectedI32 = 303)
                        smokeCall("finally_on_return", expectedI32 = 42)
                        smokeCall("get_finally_count", expectedI32 = 1)
                        smokeCall("nested_rethrow", expectedI32 = 111)
                        smokeCall("catch_div_zero", listOf(10, 2), expectedI32 = 5)
                        smokeCall("catch_div_zero", listOf(10, 0), expectedI32 = -99)
                        smokeCall("catch_oob", listOf(2), expectedI32 = 30)
                        smokeCall("catch_oob", listOf(9), expectedI32 = -77)
                        smokeCall("run_catching", listOf(1), expectedI32 = 50)
                        smokeCall("run_catching", listOf(0), expectedI32 = -50)
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package t05
                import kotlin.wasm.WasmExport

                sealed class ParseError : Exception() {
                    class BadToken(val code: Int) : ParseError()
                    class Eof : ParseError()
                }

                private var finallyCount: Int = 0

                @WasmExport("catch_custom")
                fun catchCustom(mode: Int): Int {
                    var ranFinally = 0
                    val value = try {
                        when (mode) {
                            0 -> 1
                            1 -> throw ParseError.BadToken(102)
                            else -> throw ParseError.Eof()
                        }
                    } catch (e: ParseError.BadToken) {
                        e.code
                    } catch (_: ParseError.Eof) {
                        203
                    } finally {
                        ranFinally = 100
                    }
                    return value + ranFinally
                }

                @WasmExport("finally_on_return")
                fun finallyOnReturn(): Int {
                    finallyCount = 0
                    try {
                        return 42
                    } finally {
                        finallyCount++
                    }
                }

                @WasmExport("get_finally_count")
                fun getFinallyCount(): Int = finallyCount

                @WasmExport("nested_rethrow")
                fun nestedRethrow(): Int {
                    var trace = 0
                    try {
                        try {
                            throw IllegalStateException("boom")
                        } catch (e: IllegalStateException) {
                            trace += 1
                            throw e
                        } finally {
                            trace += 10
                        }
                    } catch (_: IllegalStateException) {
                        trace += 100
                    }
                    return trace
                }

                @WasmExport("catch_div_zero")
                fun catchDivZero(a: Int, b: Int): Int = try {
                    a / b
                } catch (_: ArithmeticException) {
                    -99
                }

                @WasmExport("catch_oob")
                fun catchOob(index: Int): Int {
                    val arr = intArrayOf(10, 20, 30)
                    return try {
                        arr[index]
                    } catch (_: IndexOutOfBoundsException) {
                        -77
                    }
                }

                @WasmExport("run_catching")
                fun runCatchingTest(ok: Int): Int = runCatching {
                    if (ok == 0) throw RuntimeException("nope")
                    50
                }.getOrElse { -50 }
            """.trimIndent(),
        )
    }

    private fun writeT06ScratchAbi() {
        // 16-byte LE packet: u8=250, bool=1, u16=0x1234, i32=-42, f64=12.5
        val pkt = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .put(250.toByte())
            .put(1.toByte())
            .putShort(0x1234)
            .putInt(-42)
            .putDouble(12.5)
            .array()
        val pktHex = pkt.joinToString("") { String.format(Locale.US, "%02x", it) }

        // 2nd packet: 6 bytes of VarInt(300) = AC 02, VarInt(-1) = FF FF FF FF 0F
        val varIntHex = "ac02 ffffffff0f"

        writeModule(
            name = "t06-scratch-abi",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    runtimeTarget("chasm")
                    strictReactor()
                    contract {
                        requireMemoryExport = true
                        allowImports("host", "read_packet", "write_out")
                        allowImports("wasi_snapshot_preview1", "random_get", "proc_exit", "fd_write")
                        requireDocumentedCapabilities = true
                    }
                    verify {
                        mockBytesHex("host.read_packet", "$pktHex", ptrParamIndex = 1, capParamIndex = 2)
                        mockBytesHex("host.read_packet", "$varIntHex", ptrParamIndex = 1, capParamIndex = 2)
                        mockBytesHex("host.read_packet", "808080808080", ptrParamIndex = 1, capParamIndex = 2)
                        smokeCall("decode_packet", expectedI32 = 250 + 1 + 0x1234 - 42 + 125)
                        smokeCall("decode_varints", expectedI32 = 299)
                        smokeCall("decode_bad_varint", expectTrap = true)
                        smokeCall("test_utf8_and_nested", expectedI32 = 1)
                        smokeCall("test_large_and_zero", expectedI32 = 1)
                        smokeCall("test_slice_trap", expectTrap = true)
                        smokeCall("test_unaligned", expectedI32 = 1)
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package t06
                import com.xalitoria.k2wasm.runtime.WasmCapability
                import com.xalitoria.k2wasm.runtime.WasmFuelBudget
                import com.xalitoria.k2wasm.runtime.sliceAddress
                import com.xalitoria.k2wasm.runtime.withCursor
                import com.xalitoria.k2wasm.runtime.withScratchBuffer
                import kotlin.wasm.WasmExport
                import kotlin.wasm.WasmImport

                @WasmCapability("net-read")
                @WasmCapability("abi-v2")
                @WasmImport("host", "read_packet")
                external fun readPacket(channel: Int, ptr: Int, cap: Int): Int

                @WasmCapability("unused-dead-cap")
                @WasmImport("host", "write_out")
                external fun writeOut(ptr: Int, len: Int): Int

                @WasmFuelBudget(500_000)
                @WasmExport("decode_packet")
                fun decodePacket(): Int = withScratchBuffer(64) { buf ->
                    val n = readPacket(1, buf.sliceAddress(4, 32), 32)
                    require(n == 16)
                    buf.withCursor(4, 4 + n) { c ->
                        val u8 = c.readUByte()
                        val b = if (c.readBoolean()) 1 else 0
                        val u16 = c.readUShortLe()
                        val i32 = c.readIntLe()
                        val f64 = (c.readDoubleLe() * 10.0).toInt()
                        require(c.remaining == 0)
                        u8 + b + u16 + i32 + f64
                    }
                }

                @WasmExport("decode_varints")
                fun decodeVarints(): Int = withScratchBuffer(32) { buf ->
                    val n = readPacket(1, buf.sliceAddress(0, 16), 16)
                    require(n == 7)
                    buf.withCursor(0, n) { c ->
                        val a = c.readVarInt()
                        val b = c.readVarInt()
                        a + b
                    }
                }

                @WasmExport("decode_bad_varint")
                fun decodeBadVarint(): Int = withScratchBuffer(16) { buf ->
                    val n = readPacket(1, buf.sliceAddress(0, 16), 16)
                    buf.withCursor(0, n) { c -> c.readVarInt() }
                }

                @WasmExport("test_utf8_and_nested")
                fun testUtf8AndNested(): Int = withScratchBuffer(128) { outer ->
                    val sample = "k2\u00E9\u20AC\u65E5\uD83D\uDE80"
                    val len = outer.writeUtf8(8, sample)
                    withScratchBuffer(64) { inner ->
                        inner.putLongLe(0, 0x1122_3344_5566_7788L)
                        require(inner.getLongLe(0) == 0x1122_3344_5566_7788L)
                        inner.clear()
                        require(inner.getLongLe(0) == 0L)
                    }
                    require(outer.readUtf8(8, len) == sample)
                    1
                }

                @WasmExport("test_large_and_zero")
                fun testLargeAndZero(): Int {
                    withScratchBuffer(0) { z ->
                        require(z.capacityBytes == 0)
                        require(z.writeUtf8(0, "") == 0)
                    }
                    withScratchBuffer(131_072) { big ->
                        big.putIntLe(0, 0x1357_2468)
                        big.putIntLe(131_068, 0x2468_1357)
                        require(big.getIntLe(0) == 0x1357_2468)
                        require(big.getIntLe(131_068) == 0x2468_1357)
                    }
                    return 1
                }

                @WasmExport("test_slice_trap")
                fun testSliceTrap(): Int = withScratchBuffer(64) { buf ->
                    buf.withCursor(startOffset = 8, limitOffset = 10) { c ->
                        c.readIntLe() // exceeds sub-slice limit 10!
                    }
                }

                @WasmExport("test_unaligned")
                fun testUnaligned(): Int = withScratchBuffer(32) { buf ->
                    buf.putShortLe(1, -12345)
                    buf.putIntLe(3, -123456789)
                    buf.putLongLe(7, 0x0123_4567_89AB_CDEFL)
                    buf.putFloatLe(15, -3.25f)
                    buf.putDoubleLe(19, 98.125)
                    require(buf.getShortLe(1) == (-12345).toShort())
                    require(buf.getIntLe(3) == -123456789)
                    require(buf.getLongLe(7) == 0x0123_4567_89AB_CDEFL)
                    require(buf.getFloatLe(15) == -3.25f)
                    require(buf.getDoubleLe(19) == 98.125)
                    1
                }
            """.trimIndent(),
        )
    }

    private fun fnv1a64(text: String): Long {
        var h = -3750763034362895579L // 0xcbf29ce484222325
        for (b in text.encodeToByteArray()) {
            h = h xor (b.toLong() and 0xFFL)
            h *= 1099511628211L // 0x100000001b3
        }
        return h
    }

    private fun writeT07StringsCodec() {
        val configText = " # comment\nname = alpha \ncount = 42\nenabled = true\nratio = 3.5\n"
        val configHex = configText.encodeToByteArray().joinToString("") { String.format(Locale.US, "%02x", it) }
        val canonical = "count=42;enabled=1;name=ALPHA;ratio=35"
        val expectedHash = fnv1a64(canonical) xor 0x1122_3344_5566_7788L

        writeModule(
            name = "t07-strings-codec",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    runtimeTarget("chasm")
                    strictReactor(requireInitialize = true)
                    verify {
                        mockBytesHex("host.read_cfg", "$configHex")
                        mockI64("host.salt", 0x1122_3344_5566_7788L)
                        smokeCallTyped("parse_and_hash", expected = i64(${expectedHash}L))
                        smokeCall("hex_len", listOf(0xDEAD), expectedI32 = 4)
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package t07
                import com.xalitoria.k2wasm.runtime.sliceAddress
                import com.xalitoria.k2wasm.runtime.withScratchBuffer
                import kotlin.wasm.WasmExport
                import kotlin.wasm.WasmImport

                @WasmImport("host", "read_cfg") external fun readCfg(ptr: Int, cap: Int): Int
                @WasmImport("host", "salt") external fun salt(): Long

                private fun fnv1a64(text: String): Long {
                    var h = -3750763034362895579L
                    for (b in text.encodeToByteArray()) {
                        h = h xor (b.toLong() and 0xFFL)
                        h *= 1099511628211L
                    }
                    return h
                }

                @WasmExport("parse_and_hash")
                fun parseAndHash(): Long = withScratchBuffer(1024) { buf ->
                    val len = readCfg(buf.sliceAddress(0, 1024), 1024)
                    val raw = buf.readUtf8(0, len)
                    val kv = LinkedHashMap<String, String>()
                    for (line in raw.split('\n')) {
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                        val eq = trimmed.indexOf('=')
                        if (eq <= 0) continue
                        kv[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim()
                    }
                    val count = kv["count"]?.toIntOrNull() ?: -1
                    val enabled = if (kv["enabled"] == "true") 1 else 0
                    val name = kv["name"]?.uppercase() ?: ""
                    val ratio = ((kv["ratio"]?.toDoubleOrNull() ?: 0.0) * 10.0).toInt()
                    val canonical = buildString {
                        append("count=").append(count)
                        append(";enabled=").append(enabled)
                        append(";name=").append(name)
                        append(";ratio=").append(ratio)
                    }
                    fnv1a64(canonical) xor salt()
                }

                @WasmExport("hex_len")
                fun hexLen(v: Int): Int = v.toString(16).length
            """.trimIndent(),
        )
    }

    private fun writeT08ComplexKmp() {
        // Tiny bytecode VM computing fib(n) iteratively; program encoded as bytes:
        // Opcodes: 1=PUSH i8, 2=ADD, 3=SUB, 4=LOAD slot, 5=STORE slot, 6=JZ addr, 7=JMP addr, 8=HALT
        // slots: 0=n (initialized from arg0), 1=a=0, 2=b=1, 3=tmp
        val fib = mutableListOf<Byte>()
        fun emit(vararg xs: Int) { for (x in xs) fib.add(x.toByte()) }
        emit(1, 0, 5, 1) // 0..3
        emit(1, 1, 5, 2) // 4..7
        val loopAddr = fib.size // 8
        emit(4, 0)       // 8..9
        emit(6, 0)       // 10..11 (patch)
        val jzPatch = fib.size - 1
        emit(4, 1, 4, 2, 2) // 12..16
        emit(5, 3)          // 17..18
        emit(4, 2, 5, 1)    // 19..22
        emit(4, 3, 5, 2)    // 23..26
        emit(4, 0, 1, 1, 3) // 27..31
        emit(5, 0)          // 32..33
        emit(7, loopAddr)   // 34..35
        fib[jzPatch] = fib.size.toByte() // 36
        emit(4, 1, 8)       // 36..38: push a; halt
        val fibHex = fib.joinToString("") { String.format(Locale.US, "%02x", it) }

        val dir = File(workspaceDir, "t08-complex-kmp")
        dir.mkdirs()
        File(dir, "assets/data").mkdirs()
        File(dir, "assets/data/info.txt").writeText("complex-kmp-asset\n")

        File(dir, "build.gradle.kts").writeText(
            """
            plugins { id("com.xalitoria.k2wasm") }
            version = "2.1.0"
            k2wasm {
                profile("tiny")
                runtimeTarget("chasm")
                strictReactor()
                enableJvmTests()
                contract {
                    requireMemoryExport = true
                    allowImports("host", "read_prog")
                    allowImports("wasi_snapshot_preview1", "random_get", "proc_exit", "fd_write")
                    requireDocumentedCapabilities = true
                }
                verify {
                    mockBytesHex("host.read_prog", "$fibHex")
                    smokeCall("astar_open", expectedI32 = 14)
                    smokeCall("astar_walled", expectedI32 = 18)
                    smokeCall("astar_blocked", expectedI32 = -1)
                    smokeCall("vm_fib", listOf(15), expectedI32 = 610)
                    smokeCall("vm_fib", listOf(20), expectedI32 = 6765)
                    smokeCall("rle_roundtrip", listOf(256), expectedI32 = 1)
                    smokeCall("spatial_hits", expectedI32 = 2)
                }
                bundle {
                    enabled = true
                    includeAbiDescriptor = true
                    include("assets/data", into = "assets/data")
                    forbidPathPrefix("assets/forbidden/")
                    outputFile = layout.buildDirectory.file("dist/complex.zip")
                }
            }
            kotlin {
                sourceSets {
                    commonTest.dependencies {
                        implementation(kotlin("test"))
                    }
                }
            }
            """.trimIndent() + "\n",
        )

        val commonDir = File(dir, "src/commonMain/kotlin/t08").apply { mkdirs() }
        File(commonDir, "Algorithms.kt").writeText(
            """
            package t08

            import kotlin.math.abs

            object PathFinder {
                fun shortestPath(width: Int, height: Int, blocked: BooleanArray, sx: Int, sy: Int, gx: Int, gy: Int): Int {
                    val total = width * height
                    val start = sy * width + sx
                    val goal = gy * width + gx
                    if (blocked[start] || blocked[goal]) return -1
                    val gScore = IntArray(total) { Int.MAX_VALUE / 4 }
                    val closed = BooleanArray(total)
                    val heapNode = IntArray(total * 4)
                    val heapF = IntArray(total * 4)
                    var heapSize = 0

                    fun push(node: Int, f: Int) {
                        var i = heapSize++
                        heapNode[i] = node
                        heapF[i] = f
                        while (i > 0) {
                            val p = (i - 1) ushr 1
                            if (heapF[p] <= heapF[i]) break
                            val tn = heapNode[p]; heapNode[p] = heapNode[i]; heapNode[i] = tn
                            val tf = heapF[p]; heapF[p] = heapF[i]; heapF[i] = tf
                            i = p
                        }
                    }

                    fun pop(): Int {
                        val top = heapNode[0]
                        heapSize--
                        heapNode[0] = heapNode[heapSize]
                        heapF[0] = heapF[heapSize]
                        var i = 0
                        while (true) {
                            val l = (i shl 1) + 1
                            val r = l + 1
                            var smallest = i
                            if (l < heapSize && heapF[l] < heapF[smallest]) smallest = l
                            if (r < heapSize && heapF[r] < heapF[smallest]) smallest = r
                            if (smallest == i) break
                            val tn = heapNode[i]; heapNode[i] = heapNode[smallest]; heapNode[smallest] = tn
                            val tf = heapF[i]; heapF[i] = heapF[smallest]; heapF[smallest] = tf
                            i = smallest
                        }
                        return top
                    }

                    gScore[start] = 0
                    push(start, abs(gx - sx) + abs(gy - sy))
                    val dx = intArrayOf(1, -1, 0, 0)
                    val dy = intArrayOf(0, 0, 1, -1)
                    while (heapSize > 0) {
                        val cur = pop()
                        if (cur == goal) return gScore[cur]
                        if (closed[cur]) continue
                        closed[cur] = true
                        val cx = cur % width
                        val cy = cur / width
                        val nextG = gScore[cur] + 1
                        for (d in 0 until 4) {
                            val nx = cx + dx[d]
                            val ny = cy + dy[d]
                            if (nx !in 0 until width || ny !in 0 until height) continue
                            val next = ny * width + nx
                            if (closed[next] || blocked[next]) continue
                            if (nextG < gScore[next]) {
                                gScore[next] = nextG
                                push(next, nextG + abs(gx - nx) + abs(gy - ny))
                            }
                        }
                    }
                    return -1
                }
            }

            object MiniVm {
                fun run(code: ByteArray, arg0: Int): Int {
                    val stack = IntArray(64)
                    val slots = IntArray(16)
                    slots[0] = arg0
                    var sp = 0
                    var ip = 0
                    var steps = 0
                    while (ip < code.size && steps++ < 10_000) {
                        when (code[ip++].toInt() and 0xFF) {
                            1 -> stack[sp++] = code[ip++].toInt()
                            2 -> { val b = stack[--sp]; stack[sp - 1] += b }
                            3 -> { val b = stack[--sp]; stack[sp - 1] -= b }
                            4 -> stack[sp++] = slots[code[ip++].toInt() and 0xFF]
                            5 -> slots[code[ip++].toInt() and 0xFF] = stack[--sp]
                            6 -> { val addr = code[ip++].toInt() and 0xFF; if (stack[--sp] == 0) ip = addr }
                            7 -> ip = code[ip++].toInt() and 0xFF
                            8 -> return if (sp > 0) stack[sp - 1] else 0
                            else -> return -1
                        }
                    }
                    return -2
                }
            }

            object RleCodec {
                fun encode(input: ByteArray): ByteArray {
                    val out = ArrayList<Byte>()
                    var i = 0
                    while (i < input.size) {
                        val v = input[i]
                        var run = 1
                        while (i + run < input.size && input[i + run] == v && run < 127) run++
                        out.add(run.toByte())
                        out.add(v)
                        i += run
                    }
                    return ByteArray(out.size) { out[it] }
                }

                fun decode(encoded: ByteArray): ByteArray {
                    var total = 0
                    var i = 0
                    while (i + 1 < encoded.size) {
                        total += encoded[i].toInt() and 0xFF
                        i += 2
                    }
                    val out = ByteArray(total)
                    var pos = 0
                    i = 0
                    while (i + 1 < encoded.size) {
                        val run = encoded[i].toInt() and 0xFF
                        val v = encoded[i + 1]
                        repeat(run) { out[pos++] = v }
                        i += 2
                    }
                    return out
                }
            }

            data class Aabb(val id: Int, val minX: Int, val minZ: Int, val maxX: Int, val maxZ: Int) {
                fun overlaps(other: Aabb): Boolean =
                    minX < other.maxX && maxX > other.minX && minZ < other.maxZ && maxZ > other.minZ
            }

            class SpatialGrid(private val cellShift: Int = 4) {
                private val buckets = HashMap<Long, MutableList<Aabb>>()
                private fun key(cx: Int, cz: Int): Long = (cx.toLong() shl 32) or (cz.toLong() and 0xFFFF_FFFFL)

                fun insert(box: Aabb) {
                    for (cx in (box.minX shr cellShift)..(box.maxX shr cellShift)) {
                        for (cz in (box.minZ shr cellShift)..(box.maxZ shr cellShift)) {
                            buckets.getOrPut(key(cx, cz)) { ArrayList() }.add(box)
                        }
                    }
                }

                fun countOverlaps(query: Aabb): Int {
                    val seen = HashSet<Int>()
                    for (cx in (query.minX shr cellShift)..(query.maxX shr cellShift)) {
                        for (cz in (query.minZ shr cellShift)..(query.maxZ shr cellShift)) {
                            val list = buckets[key(cx, cz)] ?: continue
                            for (box in list) {
                                if (box.overlaps(query)) seen.add(box.id)
                            }
                        }
                    }
                    return seen.size
                }
            }
            """.trimIndent() + "\n",
        )

        val wasmDir = File(dir, "src/wasmWasiMain/kotlin/t08").apply { mkdirs() }
        File(wasmDir, "Exports.kt").writeText(
            """
            package t08
            import com.xalitoria.k2wasm.runtime.WasmCapability
            import com.xalitoria.k2wasm.runtime.sliceAddress
            import com.xalitoria.k2wasm.runtime.withScratchBuffer
            import kotlin.wasm.WasmExport
            import kotlin.wasm.WasmImport

            @WasmCapability("vm-load")
            @WasmImport("host", "read_prog")
            external fun readProg(ptr: Int, cap: Int): Int

            @WasmExport("astar_open")
            fun astarOpen(): Int = PathFinder.shortestPath(8, 8, BooleanArray(64), 0, 0, 7, 7)

            @WasmExport("astar_walled")
            fun astarWalled(): Int {
                // Vertical wall at x=3, y=0..6 (gap at y=7). Start (0,0) -> Goal (7,0):
                // Must go down to y=7 (7), right 7 (14), up 7 (21)? Wait: start (0,0) -> (7,5):
                // Let's do wall at x=3, y=0..6, start (0,2), goal (7,2):
                // down 5 -> right 7 -> up 5 = 17. Or start (0,0) -> (7,0) with wall x=3, y=0..6 = 21.
                // Wall x=3, y=0..5 (gap at y=6), start (0,0) -> (7,4): down 6 + right 7 + up 2 = 15.
                // Wall x=2, y=0..6 (gap at y=7), start (0,3) -> (7,0): down 4 + right 7 + up 7 = 18!
                val blocked = BooleanArray(64)
                for (y in 0..6) blocked[y * 8 + 2] = true
                return PathFinder.shortestPath(8, 8, blocked, 0, 3, 7, 0)
            }

            @WasmExport("astar_blocked")
            fun astarBlocked(): Int {
                val blocked = BooleanArray(64)
                for (y in 0..7) blocked[y * 8 + 4] = true
                return PathFinder.shortestPath(8, 8, blocked, 0, 0, 7, 7)
            }

            @WasmExport("vm_fib")
            fun vmFib(n: Int): Int = withScratchBuffer(256) { buf ->
                val len = readProg(buf.sliceAddress(0, 256), 256)
                val code = ByteArray(len)
                buf.readBytes(0, code)
                MiniVm.run(code, n)
            }

            @WasmExport("rle_roundtrip")
            fun rleRoundtrip(size: Int): Int {
                val data = ByteArray(size) { i -> ((i / 5) * 13).toByte() }
                val enc = RleCodec.encode(data)
                if (enc.size >= data.size) return 0
                val dec = RleCodec.decode(enc)
                return if (dec.contentEquals(data)) 1 else 0
            }

            @WasmExport("spatial_hits")
            fun spatialHits(): Int {
                val grid = SpatialGrid(cellShift = 4)
                grid.insert(Aabb(1, 0, 0, 20, 20))
                grid.insert(Aabb(2, 15, 15, 35, 35))
                grid.insert(Aabb(3, 100, 100, 120, 120))
                return grid.countOverlaps(Aabb(0, 10, 10, 25, 25))
            }
            """.trimIndent() + "\n",
        )

        val testDir = File(dir, "src/commonTest/kotlin/t08").apply { mkdirs() }
        File(testDir, "AlgorithmsTest.kt").writeText(
            """
            package t08
            import kotlin.test.Test
            import kotlin.test.assertContentEquals
            import kotlin.test.assertEquals

            class AlgorithmsTest {
                @Test
                fun `algorithms behave identically on JVM and Wasmtime`() {
                    assertEquals(14, PathFinder.shortestPath(8, 8, BooleanArray(64), 0, 0, 7, 7))
                    val raw = ByteArray(100) { (it / 7).toByte() }
                    assertContentEquals(raw, RleCodec.decode(RleCodec.encode(raw)))
                    val grid = SpatialGrid()
                    grid.insert(Aabb(1, 0, 0, 10, 10))
                    grid.insert(Aabb(2, 50, 50, 60, 60))
                    assertEquals(1, grid.countOverlaps(Aabb(0, 5, 5, 12, 12)))
                }
            }
            """.trimIndent() + "\n",
        )
    }

    private fun writeT09MultiModule() {
        val libDir = File(workspaceDir, "t09-shared-lib").apply { mkdirs() }
        File(libDir, "build.gradle.kts").writeText(
            """
            import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
            plugins {
                kotlin("multiplatform")
            }
            kotlin {
                jvm()
                @OptIn(ExperimentalWasmDsl::class)
                wasmWasi { wasmtime() }
            }
            """.trimIndent() + "\n",
        )
        val libSrc = File(libDir, "src/commonMain/kotlin/shared/SharedMath.kt").apply { parentFile.mkdirs() }
        libSrc.writeText(
            """
            package shared
            object SharedMath {
                fun clampLerp(a: Int, b: Int, tPercent: Int): Int {
                    val t = tPercent.coerceIn(0, 100)
                    return a + ((b - a) * t) / 100
                }
                fun deadHelperNeverLinked(s: String): String = "DEAD_SHARED_${d}s"
            }
            """.trimIndent() + "\n",
        )

        val consumerDir = File(workspaceDir, "t09-consumer").apply { mkdirs() }
        File(consumerDir, "build.gradle.kts").writeText(
            """
            plugins { id("com.xalitoria.k2wasm") }
            k2wasm {
                profile("tiny")
                runtimeTarget("chasm")
                strictReactor()
                dropExports.add("memory")
                verify {
                    smokeCall("lerp", listOf(10, 110, 25), expectedI32 = 35)
                    smokeCall("lerp", listOf(10, 110, 200), expectedI32 = 110)
                    smokeCall("lerp", listOf(10, 110, -5), expectedI32 = 10)
                }
            }
            kotlin {
                sourceSets {
                    commonMain.dependencies {
                        implementation(project(":t09-shared-lib"))
                    }
                }
            }
            """.trimIndent() + "\n",
        )
        val conSrc = File(consumerDir, "src/wasmWasiMain/kotlin/consumer/Main.kt").apply { parentFile.mkdirs() }
        conSrc.writeText(
            """
            package consumer
            import shared.SharedMath
            import kotlin.wasm.WasmExport

            @WasmExport("lerp")
            fun lerp(a: Int, b: Int, t: Int): Int = SharedMath.clampLerp(a, b, t)
            """.trimIndent() + "\n",
        )
    }

    private fun writeT10CliExe() {
        writeModule(
            name = "t10-cli-exe",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    runtimeTarget("chasm")
                    binaryKind("executable")
                    contract {
                        requireExport("_start", signature = "() -> ()")
                        forbidCustomSections = true
                    }
                    verify {
                        smokeCall("_start")
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package t10
                fun main() {
                    println("hello from k2wasm cli")
                }
            """.trimIndent(),
        )
    }

    private fun writeT11ConservativeGc() {
        writeModule(
            name = "t11-conservative-gc",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    runtimeTarget("conservative-gc")
                    strictReactor()
                    dropExports.add("memory")
                    verify {
                        smokeCall("fact", listOf(10), expectedI32 = 3_628_800)
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package t11
                import kotlin.wasm.WasmExport

                private tailrec fun factAcc(n: Int, acc: Int): Int = if (n <= 1) acc else factAcc(n - 1, acc * n)

                @WasmExport("fact")
                fun fact(n: Int): Int = factAcc(n, 1)
            """.trimIndent(),
        )
    }

    private fun writeT12NoBinaryen() {
        writeModule(
            name = "t12-no-binaryen",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    runtimeTarget("chasm")
                    runBinaryen = false
                    strictReactor()
                    dropExports.add("memory")
                    contract {
                        requireExport("double_it", signature = "(i32) -> i32")
                    }
                    verify {
                        smokeCall("double_it", listOf(21), expectedI32 = 42)
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package t12
                import kotlin.wasm.WasmExport

                @WasmExport("double_it")
                fun doubleIt(x: Int): Int = x * 2
            """.trimIndent(),
        )
    }

    private fun writeNegativeModules() {
        writeModule(
            name = "neg-noalloc-str",
            buildKts = """plugins { id("com.xalitoria.k2wasm") }; k2wasm { profile("tiny"); ir { noAllocMode = "error" } }""",
            sourceKt = """
                package neg
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                import kotlin.wasm.WasmExport
                @WasmNoAlloc @WasmExport("f") fun f(x: Int): Int = "v=${d}x".length
            """.trimIndent(),
        )
        writeModule(
            name = "neg-noalloc-list",
            buildKts = """plugins { id("com.xalitoria.k2wasm") }; k2wasm { profile("tiny"); ir { noAllocMode = "error" } }""",
            sourceKt = """
                package neg
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                import kotlin.wasm.WasmExport
                @WasmNoAlloc @WasmExport("f") fun f(x: Int): Int = listOf(x, 1).size
            """.trimIndent(),
        )
        writeModule(
            name = "neg-noalloc-lambda",
            buildKts = """plugins { id("com.xalitoria.k2wasm") }; k2wasm { profile("tiny"); ir { noAllocMode = "error" } }""",
            sourceKt = """
                package neg
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                import kotlin.wasm.WasmExport
                private fun applyFn(x: Int, fn: (Int) -> Int): Int = fn(x)
                @WasmNoAlloc @WasmExport("f") fun f(x: Int): Int = applyFn(x) { it + 1 }
            """.trimIndent(),
        )
        writeModule(
            name = "neg-noalloc-class",
            buildKts = """plugins { id("com.xalitoria.k2wasm") }; k2wasm { profile("tiny"); ir { noAllocMode = "error" } }""",
            sourceKt = """
                package neg
                import com.xalitoria.k2wasm.runtime.WasmNoAlloc
                class Box(val v: Int)
                @WasmNoAlloc class Hot { fun make(x: Int): Int = Box(x).v }
            """.trimIndent(),
        )
        writeModule(
            name = "neg-bad-fuel-zero",
            buildKts = """plugins { id("com.xalitoria.k2wasm") }; k2wasm { profile("tiny") }""",
            sourceKt = """
                package neg
                import com.xalitoria.k2wasm.runtime.WasmFuelBudget
                import kotlin.wasm.WasmExport
                @WasmFuelBudget(0) @WasmExport("f") fun f(): Int = 1
            """.trimIndent(),
        )
        writeModule(
            name = "neg-bad-cap-blank",
            buildKts = """plugins { id("com.xalitoria.k2wasm") }; k2wasm { profile("tiny") }""",
            sourceKt = """
                package neg
                import com.xalitoria.k2wasm.runtime.WasmCapability
                import kotlin.wasm.WasmImport
                @WasmCapability("   ") @WasmImport("env", "x") external fun x(): Int
            """.trimIndent(),
        )
        writeModule(
            name = "neg-dup-export-implicit",
            buildKts = """plugins { id("com.xalitoria.k2wasm") }; k2wasm { profile("tiny") }""",
            sourceKt = """
                package neg
                import kotlin.wasm.WasmExport
                @WasmExport fun dup(): Int = 1
                @WasmExport("dup") fun other(): Int = 2
            """.trimIndent(),
        )
        writeModule(
            name = "neg-undoc-cap",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    strictReactor()
                    dropExports.add("memory")
                    contract { requireDocumentedCapabilities = true }
                }
            """.trimIndent(),
            sourceKt = """
                package neg
                import kotlin.wasm.WasmExport
                import kotlin.wasm.WasmImport
                @WasmImport("env", "secret") external fun secret(): Int
                @WasmExport("f") fun f(): Int = secret()
            """.trimIndent(),
        )
        writeModule(
            name = "neg-fuel-exceeded",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    strictReactor()
                    dropExports.add("memory")
                    verify { smokeCall("spin", listOf(50)) }
                }
            """.trimIndent(),
            sourceKt = """
                package neg
                import com.xalitoria.k2wasm.runtime.WasmFuelBudget
                import kotlin.wasm.WasmExport
                @WasmFuelBudget(5)
                @WasmExport("spin")
                fun spin(n: Int): Int {
                    var s = 0
                    for (i in 0 until n) s += i
                    return s
                }
            """.trimIndent(),
        )
        writeModule(
            name = "neg-sig-mismatch",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    strictReactor()
                    dropExports.add("memory")
                    contract { requireExport("f", signature = "(i64) -> i64") }
                }
            """.trimIndent(),
            sourceKt = """
                package neg
                import kotlin.wasm.WasmExport
                @WasmExport("f") fun f(x: Int): Int = x
            """.trimIndent(),
        )
        writeModule(
            name = "neg-unbound-import",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    strictReactor()
                    dropExports.add("memory")
                    verify { autoStubHostImports = false }
                }
            """.trimIndent(),
            sourceKt = """
                package neg
                import kotlin.wasm.WasmExport
                import kotlin.wasm.WasmImport
                @WasmImport("env", "missing") external fun missing(): Int
                @WasmExport("f") fun f(): Int = missing()
            """.trimIndent(),
        )
        val bundleDir = File(workspaceDir, "neg-forbid-bundle")
        writeModule(
            name = "neg-forbid-bundle",
            buildKts = """
                plugins { id("com.xalitoria.k2wasm") }
                k2wasm {
                    profile("tiny")
                    strictReactor()
                    dropExports.add("memory")
                    bundle {
                        enabled = true
                        include("assets", into = "assets")
                        forbidPathPrefix("assets/forbidden/")
                    }
                }
            """.trimIndent(),
            sourceKt = """
                package neg
                import kotlin.wasm.WasmExport
                @WasmExport("f") fun f(): Int = 1
            """.trimIndent(),
        )
        File(bundleDir, "assets/forbidden").mkdirs()
        File(bundleDir, "assets/forbidden/nope.txt").writeText("blocked")
    }

    private fun writeModule(name: String, buildKts: String, sourceKt: String) {
        val dir = File(workspaceDir, name).apply { mkdirs() }
        File(dir, "build.gradle.kts").writeText(buildKts + "\n")
        File(dir, "src/wasmWasiMain/kotlin/Main.kt").apply {
            parentFile.mkdirs()
            writeText(sourceKt + "\n")
        }
    }

    private fun runner(vararg args: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(workspaceDir)
            .withArguments(*args, "--console=plain", "--stacktrace")

    @Test
    fun `builds and verifies tiers t01 through t12, runs JVM and Wasmtime tests, and cross-validates`() {
        runner(
            ":t01-scalars:k2wasmBuild",
            ":t02-control-ir:k2wasmBuild",
            ":t03-stateful-reactor:k2wasmBuild",
            ":t04-gc-types:k2wasmBuild",
            ":t05-exceptions:k2wasmBuild",
            ":t06-scratch-abi:k2wasmBuild",
            ":t07-strings-codec:k2wasmBuild",
            ":t08-complex-kmp:k2wasmBuild",
            ":t08-complex-kmp:jvmTest",
            ":t08-complex-kmp:wasmWasiWasmtimeTest",
            ":t09-consumer:k2wasmBuild",
            ":t10-cli-exe:k2wasmBuild",
            ":t11-conservative-gc:k2wasmBuild",
            ":t12-no-binaryen:k2wasmBuild",
            "--configuration-cache",
        ).build()

        // t01 must stay compact and scalar-only (only sign-ext / nontrapping-fptoint from narrow_sum / sat_i32; no GC/EH/bulk-memory).
        val t01Bytes = File(workspaceDir, "t01-scalars/build/k2wasm/t01-scalars.wasm").readBytes()
        val t01Stats = WasmBinaryInspector.inspect(t01Bytes)
        assertTrue(
            t01Stats.detectedFeatures().all { it in setOf("sign-ext", "nontrapping-fptoint") },
            "Expected t01 scalar-only features, got ${t01Stats.detectedFeatures()}",
        )
        assertTrue(t01Stats.rawBytes <= 1024, "Expected t01 tiny <= 1024 B, got ${t01Stats.rawBytes}")
        val t03Size = File(workspaceDir, "t03-stateful-reactor/build/k2wasm/t03-stateful-reactor.wasm").length()
        assertTrue(t03Size <= 1024, "Expected t03 tiny <= 1024 B, got $t03Size")

        // t02 must strip every SECRET_*_MARKER string literal in tiny profile.
        val t02Text = File(workspaceDir, "t02-control-ir/build/k2wasm/t02-control-ir.wasm").readBytes().decodeToString()
        for (marker in listOf(
            "SECRET_REQ_MARKER",
            "SECRET_CHK_MARKER",
            "SECRET_RNN_INT",
            "SECRET_RNN_ONCE",
            "SECRET_RNN_VC",
            "SECRET_CNN_BOX",
            "SECRET_RNN_GEN",
            "SECRET_RNN_LONG",
            "SECRET_ERR_MARKER",
            "SECRET_CTOR_MARKER",
        )) {
            assertFalse(t02Text.contains(marker), "Precondition/exception marker '$marker' leaked into t02 .wasm!")
        }

        // t06 ABI descriptor lists only used capabilities (not DCE'd unused-dead-cap).
        val t06Abi = File(workspaceDir, "t06-scratch-abi/build/k2wasm/t06-scratch-abi-abi.json").readText()
        assertTrue(t06Abi.contains("\"capabilities\": [\"abi-v2\", \"net-read\"]"), "Unexpected t06 ABI:\n$t06Abi")
        assertTrue(t06Abi.contains("\"unused-dead-cap\""), "Expected unused-dead-cap in declaredCapabilities:\n$t06Abi")

        // t08 bytecode VM computes fib(15) = 610, fib(20) = 6765.
        val t08Zip = File(workspaceDir, "t08-complex-kmp/build/dist/complex.zip")
        ZipFile(t08Zip).use { zf ->
            val names = zf.entries().toList().map { it.name }.toSet()
            assertEquals(setOf("t08-complex-kmp.wasm", "abi.json", "assets/data/info.txt"), names)
        }
        val t08Wasm = File(workspaceDir, "t08-complex-kmp/build/k2wasm/t08-complex-kmp.wasm")
        val t08Sha = File(workspaceDir, "t08-complex-kmp/build/k2wasm/t08-complex-kmp.wasm.sha256").readText().trim()
        assertEquals("${WasmBinaryInspector.sha256Hex(t08Wasm.readBytes())}  t08-complex-kmp.wasm", t08Sha)

        // t09 must DCE the unused shared helper string.
        val t09Text = File(workspaceDir, "t09-consumer/build/k2wasm/t09-consumer.wasm").readBytes().decodeToString()
        assertFalse(t09Text.contains("DEAD_SHARED_"), "Unused shared-lib helper leaked into t09-consumer.wasm!")

        // t10 CLI stdout captured by Chasm (read the persisted verify file so FROM-CACHE runs pass too).
        val t10VerifyText = File(workspaceDir, "t10-cli-exe/build/k2wasm/t10-cli-exe-verify.txt").readText()
        assertTrue(t10VerifyText.contains("[stdout] hello from k2wasm cli"), "Missing CLI stdout:\n$t10VerifyText")

        // t12 (runBinaryen = false) dropped cabi_realloc and stripped custom sections via pure-Kotlin WasmStripper.
        val t12Stats = WasmBinaryInspector.inspect(File(workspaceDir, "t12-no-binaryen/build/k2wasm/t12-no-binaryen.wasm").readBytes())
        assertFalse(t12Stats.exports.any { it.name == "cabi_realloc" })
        assertTrue(t12Stats.customSections.isEmpty())
        assertFalse(t12Stats.hasStartSection)

        // Configuration-cache reuse check (Gradle keys entries by requested task list, so invoke twice).
        val ccFirst = runner(":t01-scalars:k2wasmBuild", "--configuration-cache").build()
        assertTrue(ccFirst.output.contains("Configuration cache entry stored"), ccFirst.output)
        val ccReuse = runner(":t01-scalars:k2wasmBuild", "--configuration-cache").build()
        assertTrue(
            ccReuse.output.contains("Configuration cache entry reused"),
            "Expected configuration cache reuse:\n${ccReuse.output}",
        )

        // Symbol-map build must remain bit-for-bit identical for t08 and emit readable Kotlin names.
        val t08BaselineBytes = t08Wasm.readBytes()
        val symResult = runner(":t08-complex-kmp:k2wasmBuild", "-Pk2wasm.symbolMap=true").build()
        val reportOutcome = symResult.task(":t08-complex-kmp:k2wasmReport")?.outcome
        assertTrue(
            reportOutcome in setOf(TaskOutcome.SUCCESS, TaskOutcome.FROM_CACHE, TaskOutcome.UP_TO_DATE),
            "Unexpected k2wasmReport outcome: $reportOutcome",
        )
        assertTrue(
            t08BaselineBytes.contentEquals(t08Wasm.readBytes()),
            "Enabling -Pk2wasm.symbolMap=true changed final t08-complex-kmp.wasm bytes!",
        )
        val symFile = File(workspaceDir, "t08-complex-kmp/build/k2wasm/t08-complex-kmp.sym")
        assertTrue(symFile.isFile && symFile.length() > 0)

        // Cross-validate every built .wasm in Wasmtime 49 when cached locally.
        val wasmtime = wasmtimeExecutable
        if (wasmtime != null) {
            val modules = listOf(
                "t01-scalars" to emptyList(),
                "t02-control-ir" to listOf("-W", "gc,exceptions,function-references,tail-call"),
                "t03-stateful-reactor" to listOf("-W", "gc,exceptions,function-references,tail-call"),
                "t04-gc-types" to listOf("-W", "gc,exceptions,function-references,tail-call"),
                "t05-exceptions" to listOf("-W", "gc,exceptions,function-references,tail-call"),
                "t06-scratch-abi" to listOf("-W", "gc,exceptions,function-references,tail-call"),
                "t07-strings-codec" to listOf("-W", "gc,exceptions,function-references,tail-call"),
                "t08-complex-kmp" to listOf("-W", "gc,exceptions,function-references,tail-call"),
                "t09-consumer" to listOf("-W", "gc,exceptions,function-references,tail-call"),
                "t10-cli-exe" to listOf("-W", "gc,exceptions,function-references,tail-call"),
                "t11-conservative-gc" to listOf("-W", "gc,exceptions,function-references"),
                "t12-no-binaryen" to listOf("-W", "gc,exceptions,function-references,tail-call"),
            )
            for ((mod, flags) in modules) {
                val wasm = File(workspaceDir, "$mod/build/k2wasm/$mod.wasm")
                assertWasmtimeCompiles(wasmtime, wasm, flags)
            }
            val cliOut = runProcess(
                listOf(wasmtime.absolutePath, "run", "-W", "gc,exceptions,function-references,tail-call") +
                    File(workspaceDir, "t10-cli-exe/build/k2wasm/t10-cli-exe.wasm").absolutePath,
            )
            assertEquals(0, cliOut.first, "wasmtime run t10 failed:\n${cliOut.second}")
            assertTrue(cliOut.second.contains("hello from k2wasm cli"), "Unexpected wasmtime stdout:\n${cliOut.second}")
        }
    }

    @Test
    fun `verifies core conversion tiers across all 5 optimization profiles`() {
        val coreModules = listOf(
            "t01-scalars",
            "t02-control-ir",
            "t03-stateful-reactor",
            "t04-gc-types",
            "t06-scratch-abi",
            "t07-strings-codec",
            "t08-complex-kmp",
        )
        val profiles = listOf("debug", "balanced", "fast", "tiny", "ultra-tiny")
        val rawSizes = mutableMapOf<Pair<String, String>, Int>()
        val deflateSizes = mutableMapOf<Pair<String, String>, Int>()

        for (profile in profiles) {
            val targets = buildList {
                for (m in coreModules) add(":$m:k2wasmBuild")
                if (profile in listOf("debug", "balanced", "fast")) add(":t05-exceptions:k2wasmBuild")
            }
            runner(*targets.toTypedArray(), "-Pk2wasm.profile=$profile").build()
            for (m in coreModules) {
                val bytes = File(workspaceDir, "$m/build/k2wasm/$m.wasm").readBytes()
                val stats = WasmBinaryInspector.inspect(bytes)
                rawSizes[m to profile] = stats.rawBytes
                deflateSizes[m to profile] = stats.deflateBytes
            }
            if (profile == "ultra-tiny") {
                val t02Text = File(workspaceDir, "t02-control-ir/build/k2wasm/t02-control-ir.wasm").readBytes().decodeToString()
                assertFalse(t02Text.contains("SECRET_REQ_MARKER"))
                assertFalse(t02Text.contains("SECRET_RNN_INT"))
                val wasmtime = wasmtimeExecutable
                if (wasmtime != null) {
                    for (m in coreModules) {
                        val wasm = File(workspaceDir, "$m/build/k2wasm/$m.wasm")
                        assertWasmtimeCompiles(wasmtime, wasm, listOf("-W", "gc,exceptions,function-references,tail-call"))
                    }
                }
            }
        }

        val table = buildString {
            appendLine("=== k2wasm 5-profile size matrix (raw B / deflate B) ===")
            appendLine(String.format(Locale.US, "%-22s %17s %17s %17s %17s %17s", "module", *profiles.toTypedArray()))
            for (m in coreModules) {
                val cells = profiles.map { p -> "${rawSizes[m to p]}/${deflateSizes[m to p]}" }
                appendLine(String.format(Locale.US, "%-22s %17s %17s %17s %17s %17s", m, *cells.toTypedArray()))
            }
        }
        println(table)
        val matrixOut = File(k2wasmRoot, "gradle-plugin/build/k2wasm-conversion-matrix.txt")
        matrixOut.parentFile.mkdirs()
        matrixOut.writeText(table)

        for (m in coreModules) {
            val debugRaw = rawSizes.getValue(m to "debug")
            val tinyRaw = rawSizes.getValue(m to "tiny")
            val ultraRaw = rawSizes.getValue(m to "ultra-tiny")
            assertTrue(tinyRaw < debugRaw, "$m: expected tiny ($tinyRaw) < debug ($debugRaw)")
            assertTrue(ultraRaw <= tinyRaw, "$m: expected ultra-tiny ($ultraRaw) <= tiny ($tinyRaw)")
        }
    }

    @Test
    fun `rejects all negative compiler, contract, verifier, and bundle diagnostics cleanly`() {
        val result = runner(
            ":neg-noalloc-str:compileKotlinWasmWasi",
            ":neg-noalloc-list:compileKotlinWasmWasi",
            ":neg-noalloc-lambda:compileKotlinWasmWasi",
            ":neg-noalloc-class:compileKotlinWasmWasi",
            ":neg-bad-fuel-zero:compileKotlinWasmWasi",
            ":neg-bad-cap-blank:compileKotlinWasmWasi",
            ":neg-dup-export-implicit:compileKotlinWasmWasi",
            ":neg-undoc-cap:k2wasmVerify",
            ":neg-fuel-exceeded:k2wasmVerify",
            ":neg-sig-mismatch:k2wasmVerify",
            ":neg-unbound-import:k2wasmVerify",
            ":neg-forbid-bundle:k2wasmPack",
            "--continue",
        ).buildAndFail()

        val expectedTasks = listOf(
            ":neg-noalloc-str:compileKotlinWasmWasi" to "String concatenation allocates on the WasmGC heap",
            ":neg-noalloc-list:compileKotlinWasmWasi" to "Allocation via 'kotlin.collections.listOf'",
            ":neg-noalloc-lambda:compileKotlinWasmWasi" to "Non-inlined lambda expression may allocate a closure",
            ":neg-noalloc-class:compileKotlinWasmWasi" to "Heap allocation 'new neg.Box(...)'",
            ":neg-bad-fuel-zero:compileKotlinWasmWasi" to "@WasmFuelBudget on 'neg.f' must be > 0 (got 0)",
            ":neg-bad-cap-blank:compileKotlinWasmWasi" to "@WasmCapability on 'neg.x' must not be blank",
            ":neg-dup-export-implicit:compileKotlinWasmWasi" to "Duplicate @WasmExport('dup')",
            ":neg-undoc-cap:k2wasmVerify" to "Import 'env.secret' is missing a @WasmCapability annotation",
            ":neg-fuel-exceeded:k2wasmVerify" to "exceeding budget of 5",
            ":neg-sig-mismatch:k2wasmVerify" to "Export 'f' has signature '(i32) -> i32', expected '(i64) -> i64'",
            ":neg-unbound-import:k2wasmVerify" to "Unbound host import 'env.missing'",
            ":neg-forbid-bundle:k2wasmPack" to "assets/forbidden/nope.txt",
        )
        for ((taskPath, expectedMessage) in expectedTasks) {
            val task = assertNotNull(result.task(taskPath), "Missing task $taskPath in output:\n${result.output}")
            assertEquals(TaskOutcome.FAILED, task.outcome, "Expected $taskPath to fail")
            assertTrue(
                result.output.contains(expectedMessage),
                "Expected '$expectedMessage' for $taskPath in output:\n${result.output}",
            )
        }
    }

    private fun assertWasmtimeCompiles(wasmtime: File, wasmFile: File, extraFlags: List<String>) {
        val out = Files.createTempFile("k2wasm-wt-", ".cwasm").toFile()
        try {
            val (code, text) = runProcess(
                listOf(wasmtime.absolutePath, "compile") + extraFlags + listOf(wasmFile.absolutePath, "-o", out.absolutePath),
            )
            assertEquals(0, code, "Wasmtime compile failed for ${wasmFile.name} (flags=$extraFlags):\n$text")
        } finally {
            out.delete()
        }
    }

    private fun runProcess(command: List<String>): Pair<Int, String> {
        val proc = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        return proc.waitFor() to output
    }

    private fun findCachedWasmtime(): File? {
        val dir = File(System.getProperty("user.home"), ".gradle/wasmtime")
        if (!dir.isDirectory) return null
        return dir.walkTopDown()
            .filter { it.isFile && it.name == "wasmtime" && it.canExecute() }
            .sortedByDescending { it.parentFile.name }
            .firstOrNull()
    }
}
