# k2wasm

A general-purpose **Kotlin/Wasm (`wasmWasi`)** optimization, verification, and developer-experience toolchain built on top of official **Kotlin 2.5.0** and **Gradle 9.9.4**.

`k2wasm` keeps 100% Kotlin language, IDE, and Kotlin Multiplatform (`commonMain`) compatibility while bringing Rust-like ergonomics, build profiles, binary size discipline, static safety checks, and build-time WebAssembly verification to any `wasmWasi` project (plugins, mods, edge workers, embedded scripts, and standalone WASI reactors).

## Modules

| Module | Artifact | Role |
|---|---|---|
| [`runtime`](runtime) | `com.xalitoria.k2wasm:k2wasm-runtime` | KMP (`wasmWasi` + `jvm`) linear-memory helpers (`withScratchBuffer`, `ScratchBuffer`, `ScratchCursor`) and annotations (`@WasmNoAlloc`, `@WasmCapability`, `@WasmFuelBudget`). Uses Kotlin's public `withScopedMemoryAllocator` on Wasm (never overwriting offset `0`) and a `ByteArray` on JVM for native unit tests. |
| [`compiler-plugin`](compiler-plugin) | `com.xalitoria.k2wasm:k2wasm-compiler-plugin` | Kotlin 2.5.0 K2 IR plugin: rewrites `require`/`check`/`requireNotNull`/`checkNotNull`/`error` and standard single-string exception constructors to no-arg throws (eliminating lazy lambdas and stdlib default strings like `"Failed requirement."`), strips `assert`, enforces `@WasmNoAlloc` scopes, and blocks configurable forbidden API prefixes. |
| [`core`](core) | `com.xalitoria.k2wasm:k2wasm-core` | Host-agnostic Wasm 3.0 inspector, deterministic binary rewriter (`WasmStripper`), `OptimizationProfile` / `WasmRuntimeTarget` / `BinaryenPipeline`, declarative `WasmContract`, `twiggy`-style `SizeReport`, `DeterministicZipPacker`, and embedded **Chasm 2.5.0** validator + fuel-metered smoke runner. |
| [`gradle-plugin`](gradle-plugin) | `com.xalitoria.k2wasm:k2wasm-gradle-plugin` | Gradle plugin `id("com.xalitoria.k2wasm")` providing the `k2wasm { ... }` DSL and configuration-cache-safe `k2wasmOptimize`, `k2wasmReport`, `k2wasmVerify`, `k2wasmPack`, and `k2wasmBuild` tasks. |
| [`samples`](samples) | *(composite build)* | Runnable examples: [`hello-reactor`](samples/hello-reactor) (minimal general-purpose reactor) and [`minekmp-interceptor`](samples/minekmp-interceptor) (demonstrating MineKMP's `xali-server` ABI v2 + `.mkmp` packaging). |

## Measured Benchmarks (Kotlin 2.5.0 + Binaryen 133 + Chasm 2.5.0)

### 1. `hello-reactor` (2 host imports, 2 exports, `@WasmNoAlloc`, `require(...)` with string interpolation)

| Build | Raw `.wasm` | DEFLATE | Functions | Imports | Tags | `add_values` Chasm fuel (ok / trap) |
|---|---:|---:|---:|---:|---:|---|
| Official KGP 2.5.0 dev library | 698,267 B | — | — | — | — | — |
| Official KGP 2.5.0 prod (pre-Binaryen) | 54,524 B | 21,973 B | — | — | 1 | — |
| Official KGP 2.5.0 default Binaryen | 18,544 B | 8,599 B | — | 3 | 1 | — |
| `k2wasm` `balanced` (keeps Kotlin EH) | 6,691 B | 3,455 B | 11 | 2 | 1 | 1 / 96 (`ThrownException`) |
| `k2wasm` `fast` (keeps Kotlin EH) | 6,589 B | 3,371 B | 6 | 2 | 1 | 1 / 71 (`ThrownException`) |
| `k2wasm` `tiny` | **176 B** | **151 B** | **3** | **2 (0 WASI)** | **0** | **1 / 1 (`Unreachable`)** |
| `k2wasm` `ultra-tiny` | **176 B** | **151 B** | **3** | **2 (0 WASI)** | **0** | **1 / 1 (`Unreachable`)** |

### 2. `minekmp-interceptor` (5 host imports, `withScratchBuffer(256)`, 52-byte binary payload, `_initialize` reactor, `.mkmp` bundle)

| Build | Raw `.wasm` | DEFLATE | `.mkmp` ZIP | Functions | Imports | Tags | `on_player_move` Chasm fuel |
|---|---:|---:|---:|---:|---:|---:|---:|
| Official KGP 2.5.0 dev library | 710,983 B | — | — | — | — | — | — |
| Official KGP 2.5.0 prod (pre-Binaryen) | 55,864 B | 22,568 B | — | — | — | 1 | — |
| Official KGP 2.5.0 default Binaryen | 18,770 B | 8,742 B | — | — | 6 | 1 | — |
| `k2wasm` `balanced` | 17,572 B | 8,444 B | 8,971 B | 102 | 6 | 1 | 155 |
| `k2wasm` `fast` | 16,617 B | 7,779 B | 8,306 B | 65 | 6 | 1 | **84** |
| `k2wasm` `tiny` | 14,530 B | 7,241 B | 7,768 B | 79 | 6 | 0 | 152 |
| `k2wasm` `ultra-tiny` | **11,293 B** | **5,804 B** | **6,331 B** | **62** | **5 (0 WASI)** | **0** | **135** |

Both `ultra-tiny` outputs also AOT-compile cleanly with **Wasmtime 49.0.1** (`14,112 B` and `72,816 B` `.cwasm`).

## Key Optimizations & Soundness Safeguards

1. **Unused `cabi_realloc` export removal**: Kotlin 2.5.0 exports `cabi_realloc` on `wasmWasi` libraries for Wasm Component Model support, which roots `FreeListAllocator`, `ArrayList`, and `wasi_snapshot_preview1.random_get`. `k2wasm` drops it automatically in non-`DEBUG` profiles (set `dropComponentModelExports = false` for Component Model builds).
2. **True zero-string precondition stripping**: Instead of rewriting `require(cond) { "msg $x" }` to `kotlin.require(cond)` (which still pins Kotlin's entire `"Failed requirement."` string pool), the K2 IR plugin emits `if (!cond) throw IllegalArgumentException()` (no-arg constructor), lowering directly to `unreachable` under `-Xwasm-use-traps-instead-of-exceptions`.
3. **Runtime-target-aligned Binaryen flags**: Kotlin 2.5.0's default `BinaryenConfig` passes `--enable-stack-switching` (unsupported by Chasm 2.5.0) and enables `wasmDebug` and `wasmKClassFqn` by default. `k2wasm` aligns flags strictly with `runtimeTarget` (`CHASM`, `WASMTIME`, `PORTABLE_WASM_3`, `CONSERVATIVE_GC`).
4. **Trap-preserving Binaryen defaults**:
   - `--traps-never-happen` is **disabled automatically** when `useTrapsInsteadOfExceptions = true`, because Binaryen otherwise treats explicit `unreachable` branches (`require`/`check`) as UB and deletes them.
   - `--ignore-implicit-traps` is **disabled by default** because Binaryen 133 can drop/reorder WasmGC null checks (verified to trigger `StructReferenceExpected` in Chasm 2.5.0 on `FreeListAllocator`).
   - Instead, `WasmStripper.pruneDeadInitStringTable` conservatively drops the leftover dead `start` loader (`array.new_data` + `drop`) when all string literals were already eliminated.
5. **Strict WASI reactor `_initialize` conversion**: Kotlin 2.5.0 `binaries.library()` emits a Wasm `start` section. Set `convertStartToInitialize = true` to convert `start` into a standard `_initialize() -> ()` export for strict reactor hosts.

## Quick Start

Include `k2wasm` via Gradle composite build (or publish with `./gradlew publishToMavenLocal`):

```kotlin
// settings.gradle.kts
pluginManagement {
    includeBuild("../k2wasm")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
includeBuild("../k2wasm")
```

```kotlin
// build.gradle.kts
import com.xalitoria.k2wasm.core.OptimizationProfile
import com.xalitoria.k2wasm.core.WasmRuntimeTarget

plugins {
    id("com.xalitoria.k2wasm")
}

k2wasm {
    moduleName = "my-plugin"
    outputFileName = "plugin.wasm"
    profile = OptimizationProfile.TINY         // DEBUG | BALANCED | FAST | TINY | ULTRA_TINY
    runtimeTarget = WasmRuntimeTarget.CHASM    // CHASM | WASMTIME | PORTABLE_WASM_3 | CONSERVATIVE_GC
    convertStartToInitialize = true

    ir {
        noAllocMode = "error"                  // off | warn | error
        forbidApi("kotlin.text.Regex")
    }

    contract {
        allowSafeWasiPreview1()
        allowImports("env", "host_version", "log_i32")
        requireExport("on_enable", signature = "() -> i32")
        forbidStartSection = true
        forbidCustomSections = true
        maxRawBytes = 32 * 1024
        maxCompressedBytes = 12 * 1024
    }

    verify {
        mockI32("env.host_version", 778)
        smokeCall("on_enable", expectedI32 = 778, maxFuel = 50_000)
    }

    bundle {
        enabled = true
        outputFile = layout.buildDirectory.file("dist/my-plugin-$version.mkmp")
        entryName = "plugin.wasm"
        include("manifest.toml")
        forbidPathPrefix("assets/minecraft/")
    }
}
```

Override profile or runtime target from the CLI at any time:

```bash
./gradlew k2wasmBuild -Pk2wasm.profile=ultra-tiny -Pk2wasm.target=chasm
```

## Development

```bash
# Run all unit tests, Wasmtime runtime tests, and Gradle plugin validation
./gradlew check

# Build, verify (Chasm 2.5.0), report, and pack all samples
./gradlew -p samples :hello-reactor:k2wasmBuild :minekmp-interceptor:k2wasmBuild

# Publish all modules to Maven Local
./gradlew publishToMavenLocal
```
