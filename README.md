# k2wasm

A general-purpose **Kotlin/Wasm (`wasmWasi`)** optimization, verification, and developer-experience toolchain built on top of official **Kotlin 2.5.0** and **Gradle 9.9.4**.

`k2wasm` keeps 100% Kotlin language, IDE, and Kotlin Multiplatform (`commonMain`) compatibility while bringing Rust-like ergonomics, build profiles, binary size discipline, static safety checks, deterministic ABI descriptors, and build-time WebAssembly verification to any `wasmWasi` project (plugins, mods, edge workers, embedded scripts, and standalone WASI reactors).

## Modules

| Module | Artifact | Role |
|---|---|---|
| [`runtime`](runtime) | `com.xalitoria.k2wasm:k2wasm-runtime` | KMP (`wasmWasi` + `jvm`) linear-memory helpers (`withScratchBuffer`, `ScratchBuffer`, `sliceAddress`, `withCursor`, `ScratchCursor` with little-endian primitives, unsigned reads, UTF-8, and LEB128 VarInt) and annotations (`@WasmNoAlloc`, repeatable `@WasmCapability`, `@WasmFuelBudget`). Uses Kotlin's public `withScopedMemoryAllocator` on Wasm (never overwriting offset `0`) and a `ByteArray` on JVM for native unit tests. |
| [`compiler-plugin`](compiler-plugin) | `com.xalitoria.k2wasm:k2wasm-compiler-plugin` | Kotlin 2.5.0 K2 IR plugin: rewrites `require`/`check`/`requireNotNull`/`checkNotNull`/`error` and standard single-string exception constructors to no-arg throws (eliminating lazy lambdas and stdlib default strings like `"Failed requirement."`), strips `assert`, enforces `@WasmNoAlloc` scopes (including non-inlined lambdas), blocks configurable forbidden API prefixes, validates duplicate `@WasmExport` / invalid `@WasmFuelBudget` / blank `@WasmCapability`, and emits deterministic source ABI metadata JSON. |
| [`core`](core) | `com.xalitoria.k2wasm:k2wasm-core` | Host-agnostic Wasm 3.0 inspector (with Binaryen `--symbolmap` and export-name fallback), deterministic binary rewriter (`WasmStripper`), `OptimizationProfile` / `WasmRuntimeTarget` / `BinaryenPipeline`, declarative `WasmContract` (with debug relaxation and capability auditing), `AbiMetadata` descriptor writer, `twiggy`-style `SizeReport` (with bloat hints and baseline diffing), `DeterministicZipPacker`, and embedded **Chasm 2.5.0** validator + fuel-metered smoke runner (supporting typed values and sequential linear-memory mocks). |
| [`gradle-plugin`](gradle-plugin) | `com.xalitoria.k2wasm:k2wasm-gradle-plugin` | Gradle plugin `id("com.xalitoria.k2wasm")` providing the zero-import `k2wasm { ... }` DSL and configuration-cache-safe `k2wasmOptimize`, `k2wasmReport`, `k2wasmVerify`, `k2wasmPack`, `k2wasmSaveBaseline`, `k2wasmDiff`, and `k2wasmBuild` tasks. |
| [`samples`](samples) | *(composite build)* | Runnable examples: [`hello-reactor`](samples/hello-reactor) (minimal pure-MVP general-purpose reactor) and [`minekmp-interceptor`](samples/minekmp-interceptor) (demonstrating MineKMP's `xali-server` ABI v2, 52-byte `mockBytes` verification, `@WasmCapability` auditing, and `.mkmp` packaging with `abi.json`). |

## Measured Benchmarks (Kotlin 2.5.0 + Binaryen 133 + Chasm 2.5.0)

### 1. `hello-reactor` (2 host imports, 2 exports, `@WasmNoAlloc`, `require(...)` with string interpolation)

| Build | Raw `.wasm` | DEFLATE | Functions | Imports | Tags | Features | `add_values` Chasm fuel (ok / trap) |
|---|---:|---:|---:|---:|---:|---|---|
| Official KGP 2.5.0 dev library | 698,267 B | — | — | — | — | — | — |
| Official KGP 2.5.0 prod (pre-Binaryen) | 54,524 B | 21,973 B | — | — | 1 | — | — |
| Official KGP 2.5.0 default Binaryen | 18,544 B | 8,599 B | — | 3 | 1 | — | — |
| `k2wasm` `balanced` (keeps Kotlin EH) | 6,691 B | 3,455 B | 11 | 2 | 1 | `gc`, `exception-handling` | 1 / 96 (`ThrownException`) |
| `k2wasm` `fast` (keeps Kotlin EH) | 6,589 B | 3,371 B | 6 | 2 | 1 | `gc`, `exception-handling` | 1 / 71 (`ThrownException`) |
| `k2wasm` `tiny` | **164 B** | **142 B** | **2** | **2 (0 WASI)** | **0** | **`mvp`** | **1 / 1 (`Unreachable`)** |
| `k2wasm` `ultra-tiny` | **164 B** | **142 B** | **2** | **2 (0 WASI)** | **0** | **`mvp`** | **1 / 1 (`Unreachable`)** |

### 2. `minekmp-interceptor` (5 host imports, `withScratchBuffer(256)`, 52-byte binary payload, `_initialize` reactor, `.mkmp` bundle)

| Build | Raw `.wasm` | DEFLATE | `.mkmp` (with `abi.json`) | Functions | Imports | Tags | `on_player_move` fuel (`PASS` / `CANCEL`) |
|---|---:|---:|---:|---:|---:|---:|---|
| Official KGP 2.5.0 dev library | 710,983 B | — | — | — | — | — | — |
| Official KGP 2.5.0 prod (pre-Binaryen) | 55,864 B | 22,568 B | — | — | — | 1 | — |
| Official KGP 2.5.0 default Binaryen | 18,770 B | 8,742 B | — | — | 6 | 1 | — |
| `k2wasm` `balanced` | 17,572 B | 8,444 B | 8,971 B *(2 entries)* | 102 | 6 | 1 | 155 / — |
| `k2wasm` `fast` | 16,617 B | 7,779 B | 8,306 B *(2 entries)* | 65 | 6 | 1 | **84** / — |
| `k2wasm` `tiny` | 14,530 B | 7,241 B | 8,460 B *(3 entries)* | 79 | 6 | 0 | 152 / 113 |
| `k2wasm` `ultra-tiny` | **11,293 B** | **5,804 B** | **6,999 B** *(3 entries)* | **62** | **5 (0 WASI)** | **0** | **135 / 98** |

`hello-reactor.wasm` (`164 B`) is pure WebAssembly MVP and AOT-compiles with **Wasmtime 49.0.1** using default flags (`13,968 B` `.cwasm`, no `-W gc` required). Enabling `-Pk2wasm.symbolMap=true` emits readable Kotlin function names in `k2wasmReport` while keeping the final `.wasm` **bit-for-bit identical** (same SHA-256).

## Developer-Experience Features

- **Zero-import DSL & auto opt-in**: Configure `profile("tiny")`, `runtimeTarget("chasm")`, `binaryKind("reactor")`, and `strictReactor(requireInitialize = true)` with no Kotlin imports. `wasmWasiMain` and `wasmWasiTest` automatically opt into `kotlin.wasm.ExperimentalWasmInterop` (disable via `autoOptInWasmInterop = false`).
- **Debug-friendly verification**: `k2wasmBuild -Pk2wasm.profile=debug` automatically relaxes `forbidCustomSections`, size budgets, fuel budgets, and un-DCE'd safe WASI imports (while logging every relaxed check and still enforcing required exports, `forbidStartSection`, and forbidden features). Set `contract.strictInDebug = true` to enforce everything in debug too.
- **Test-safe IR checks**: The compiler plugin runs on the `main` compilation only by default (`ir.applyToTests = false`) so `@WasmNoAlloc` and `forbidApi` never interfere with `wasmWasiTest`. Call `enableJvmTests()` inside `k2wasm { ... }` to register a JUnit 5 `jvm()` target for fast `commonTest` runs.
- **Capability auditing & fuel budgets**: Annotate host imports with `@WasmCapability("...")` (repeatable) and exports with `@WasmFuelBudget(maxInstructions)`. `k2wasmVerify` enforces declared fuel budgets automatically during Chasm smoke calls (`enforceFuelBudgets = true`) and optionally rejects undocumented non-WASI imports (`requireDocumentedCapabilities = true`). `k2wasmReport` writes a deterministic, host-agnostic `<module>-abi.json` (optionally embedded in bundles via `bundle.includeAbiDescriptor = true`).
- **Rich Chasm 2.5.0 smoke tests**: Use `mockBytes` / `mockBytesHex` to write sequential mock payloads into guest linear memory (exercising both branches of an event handler), `mockI32` / `mockI64`, `smokeCallTyped` (`i32`, `i64`, `f32`, `f64`), and `expectTrap = true` (verifying preconditions actually trap).
- **Named function bloat profiling & hints**: Pass `-Pk2wasm.symbolMap=true` (or set `emitSymbolMap = true`) to print real Kotlin function names in `k2wasmReport` with zero output-size impact. Even without a symbol map, exported functions display as `export:<name>` instead of `func[N]`, alongside automatic bloat hints (e.g., `FreeListAllocator` string pool, `random_get`, unused capabilities).
- **Size regression diffs**: Snapshot a baseline with `./gradlew k2wasmSaveBaseline` and compare future builds with `./gradlew k2wasmDiff` (optional caps via `maxRawRegressionBytes` / `maxCompressedRegressionBytes`, or override the file with `-Pk2wasm.baseline=...`).

## Key Optimizations & Soundness Safeguards

1. **Unused `cabi_realloc` export removal**: Kotlin 2.5.0 exports `cabi_realloc` on `wasmWasi` libraries for Wasm Component Model support, rooting `FreeListAllocator`, `ArrayList`, and `wasi_snapshot_preview1.random_get`. `k2wasm` drops it automatically in non-`DEBUG` profiles (set `dropComponentModelExports = false` for Component Model builds).
2. **True zero-string precondition stripping**: The K2 IR plugin rewrites `require`/`check`/`requireNotNull`/`checkNotNull`/`error` directly to `if (...) throw X()` with the no-argument constructor so lazy message lambdas and stdlib default strings (like `"Failed requirement."`) are never referenced.
3. **Runtime-target-aligned Binaryen flags**: Aligns `wasm-opt` feature flags strictly with `runtimeTarget` (`chasm`, `wasmtime`, `wasm3`, `conservative-gc`), omitting unsupported proposals such as `--enable-stack-switching` on Chasm 2.5.0.
4. **Trap-preserving Binaryen defaults**:
   - `--traps-never-happen` is **disabled automatically** when `useTrapsInsteadOfExceptions = true`, because Binaryen would otherwise treat explicit `unreachable` precondition branches as dead code.
   - `--ignore-implicit-traps` is **disabled by default** because Binaryen 133 can miscompile WasmGC null checks on `FreeListAllocator` (verified against Chasm 2.5.0).
   - Instead, `WasmStripper.pruneDeadInitStringTable` conservatively drops the leftover dead `start` loader (`array.new_data` + `drop`) when no other code/global references data segments, then runs a targeted `wasm-opt --remove-unused-module-elements --remove-unused-types` pass to eliminate the dead stub function and unused GC `rec` type.
5. **Strict WASI reactor `_initialize` conversion**: `strictReactor()` (or `convertStartToInitialize = true`) converts Kotlin's `start` section into a `_initialize() -> ()` export. Pass `strictReactor(requireInitialize = true)` to also guarantee an empty `_initialize() -> ()` export when no `start` section remains.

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
plugins {
    id("com.xalitoria.k2wasm")
}

k2wasm {
    moduleName = "my-plugin"
    outputFileName = "plugin.wasm"
    profile("tiny")            // debug | balanced | fast | tiny | ultra-tiny
    runtimeTarget("chasm")     // chasm | wasmtime | wasm3 | conservative-gc
    strictReactor()

    ir {
        noAllocMode = "error"  // off | warn | error
        forbidApi("kotlin.text.Regex")
    }

    contract {
        allowSafeWasiPreview1()
        allowImports("env", "host_version", "log_i32")
        requireDocumentedCapabilities = true
        requireExport("on_enable", signature = "() -> i32")
        maxRawBytes = 32 * 1024
        maxCompressedBytes = 12 * 1024
    }

    verify {
        mockI32("env.host_version", 778)
        smokeCall("on_enable", expectedI32 = 778)
    }

    bundle {
        enabled = true
        includeAbiDescriptor = true
        outputFile = layout.buildDirectory.file("dist/my-plugin-$version.mkmp")
        entryName = "plugin.wasm"
        include("manifest.toml")
        forbidPathPrefix("assets/minecraft/")
    }
}
```

Override profile, runtime target, or symbol-map naming from the CLI:

```bash
./gradlew k2wasmBuild -Pk2wasm.profile=ultra-tiny -Pk2wasm.target=chasm
./gradlew k2wasmBuild -Pk2wasm.symbolMap=true
./gradlew k2wasmSaveBaseline && ./gradlew k2wasmDiff
```

## Development

```bash
# Run all unit tests, Wasmtime runtime tests, GradleRunner functional tests, and plugin validation
./gradlew check

# Build, verify (Chasm 2.5.0), report, and pack all composite samples
./gradlew checkSamples

# Run everything (module checks + all samples)
./gradlew checkAll

# Publish all modules to Maven Local
./gradlew publishToMavenLocal
```
