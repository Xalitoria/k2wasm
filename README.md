# k2wasm

A general-purpose **Kotlin/Wasm (`wasmWasi`)** optimization, verification, and developer-experience toolchain built on top of official **Kotlin 2.5.0** and **Gradle 9.9.4**.

`k2wasm` keeps 100% Kotlin language, IDE, and Kotlin Multiplatform (`commonMain`) compatibility while bringing Rust-like ergonomics, build profiles, binary size discipline, static safety checks, deterministic ABI descriptors, and build-time WebAssembly verification to any `wasmWasi` project (plugins, mods, edge workers, embedded scripts, and standalone WASI reactors).

## Modules

| Module | Artifact | Role |
|---|---|---|
| [`runtime`](runtime) | `com.xalitoria.k2wasm:k2wasm-runtime` | KMP linear-memory helpers (`withScratchBuffer` with use-after-release checks, reusable `allocateScratchBuffer`, `ScratchBuffer`, `withCursor`, reusable LE+BE `ScratchCursor` with atomic unsigned 32-bit LEB128 VarInt) and annotations (`@WasmNoAlloc`, `@WasmAllocates`, `@WasmCapability`, `@WasmFuelBudget`). Published for `wasmWasi`, `wasmJs`, `jvm`, `linuxX64`, `linuxArm64`, `macosArm64`, `iosArm64`, `iosSimulatorArm64`, `iosX64`, and `mingwX64`. |
| [`compiler-plugin`](compiler-plugin) | `com.xalitoria.k2wasm:k2wasm-compiler-plugin` | Kotlin 2.5.0 K2 IR plugin scoped to the managed `wasmWasi` target: zero-string precondition/exception rewriting, `assert` stripping, intra-procedural `@WasmNoAlloc` checking (default `warn`), configurable `forbidApi` (calls, constructors, property accessors, callable refs), duplicate `@WasmExport` checks (including overloads), misplaced-annotation warnings, and incremental-safe `.k2wfrag` ABI metadata JSON (current module only; transitive `.klib` imports are not scanned). |
| [`core`](core) | `com.xalitoria.k2wasm:k2wasm-core` | Host-agnostic, Gradle-free Wasm 3.0 toolchain: bounds-checked `WasmSectionScanner` & `WasmBinaryInspector` (all 17 canonical proposal features, raw fallback + `decodeError`, Component Model inspection, `--symbolmap`), `WasmStripper` & `WasmBinaryPass`, open `OptimizationProfileSpec` / `WasmTargetSpec` / `ResolvedOptimizationSettings.resolve`, standalone `WasmOptimizationRunner` & `ComponentPipeline.execute` (`CommandExecutor`), `WasmContract` (`WasmContractRule`), component-aware `AbiMetadata`, `SizeReport` (`BloatHintRule`, signature-aware diff), atomic streaming `DeterministicZipPacker`, and **Chasm 2.5.0** validator/smoke runner (`CustomHostImport`). |
| [`gradle-plugin`](gradle-plugin) | `com.xalitoria.k2wasm:k2wasm-gradle-plugin` | Gradle plugin `id("com.xalitoria.k2wasm")` providing the zero-import `k2wasm { ... }` DSL (convention presets, lazy `Provider`/`FileCollection` overloads, uniform `CLI > DSL > default` via `effective*`, deferred `wasmWasi` target resolution, and `binaryPass` / `contract.rule` / `verify.hostImport` / `bloatHintRule` hooks) plus 8 eagerly registered, configuration-cache-safe `k2wasm*` tasks with relocatable tool-version cache fingerprinting. |
| [`samples`](samples) | *(composite build)* | Runnable examples: [`hello-reactor`](samples/hello-reactor) (minimal pure-MVP reactor) and [`minekmp-interceptor`](samples/minekmp-interceptor) (`xali-server` ABI v2, 52-byte `mockBytes`, `@WasmCapability` auditing, and `.mkmp` packaging with `abi.json`). |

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

### 2. `minekmp-interceptor` (5 host imports, reusable `allocateScratchBuffer(256)` + `@WasmNoAlloc`, 52-byte binary payload, `_initialize` reactor, `.mkmp` bundle)

| Build | Raw `.wasm` | DEFLATE | `.mkmp` (with `abi.json`) | Functions | Imports | Tags | `on_player_move` fuel (`PASS` / `CANCEL`) |
|---|---:|---:|---:|---:|---:|---:|---|
| Official KGP 2.5.0 dev library | 710,983 B | — | — | — | — | — | — |
| Official KGP 2.5.0 prod (pre-Binaryen) | 55,864 B | 22,568 B | — | — | — | 1 | — |
| Official KGP 2.5.0 default Binaryen | 18,770 B | 8,742 B | — | — | 6 | 1 | — |
| `k2wasm` `balanced` | 18,124 B | 8,727 B | 9,944 B | 108 | 6 | 1 | 19 / 19 |
| `k2wasm` `fast` | 17,193 B | 8,033 B | 9,247 B | 69 | 6 | 1 | **12 / 12** |
| `k2wasm` `tiny` | 14,945 B | 7,444 B | 8,696 B | 84 | 6 | 0 | 24 / 24 |
| `k2wasm` `ultra-tiny` | **11,495 B** | **5,924 B** | **7,102 B** | **67** | **5 (0 WASI)** | **0** | 19 / 19 |

`hello-reactor.wasm` (`164 B`) is pure WebAssembly MVP and AOT-compiles with **Wasmtime 49.0.1** using default flags (`13,968 B` `.cwasm`, no `-W gc` required). Enabling `-Pk2wasm.symbolMap=true` emits readable Kotlin function names in `k2wasmReport` while keeping the final `.wasm` **bit-for-bit identical** (same SHA-256).

## Developer-Experience Features

- **Zero-import DSL & auto opt-in**: Configure `profile("tiny")`, `runtimeTarget("chasm")`, `binaryKind("reactor")`, and `strictReactor(requireInitialize = true)` with no Kotlin imports. `wasmWasiMain` and `wasmWasiTest` automatically opt into `kotlin.wasm.ExperimentalWasmInterop` (disable via `autoOptInWasmInterop = false`).
- **Debug-friendly verification**: `k2wasmBuild -Pk2wasm.profile=debug` automatically relaxes `forbidCustomSections`, size budgets, fuel budgets, and un-DCE'd safe WASI imports (while logging every relaxed check and still enforcing required exports, `forbidStartSection`, and forbidden features). Set `contract.strictInDebug = true` to enforce everything in debug too.
- **Test-safe IR checks**: The compiler plugin runs on the `main` compilation only by default (`ir.applyToTests = false`) so `@WasmNoAlloc` and `forbidApi` never interfere with `wasmWasiTest`. Call `enableJvmTests()` inside `k2wasm { ... }` to register a JUnit 5 `jvm()` target for fast `commonTest` runs.
- **Capability auditing & fuel budgets**: Annotate `@WasmImport` declarations with `@WasmCapability("...")` (repeatable) and `@WasmExport` declarations with `@WasmFuelBudget(maxInstructions)`. `k2wasmVerify` enforces declared fuel budgets during matching Chasm `smokeCall` invocations (and startup for `_initialize`) when `enforceFuelBudgets = true`, and rejects undocumented non-WASI imports when `requireDocumentedCapabilities = true` (requiring `ir.enabled = true`; note only declarations in the current module are scanned, not transitive dependency `.klib`s). `k2wasmReport` writes a deterministic, host-agnostic `<module>-abi.json` (optionally embedded in bundles via `bundle.includeAbiDescriptor = true`).
- **Rich Chasm 2.5.0 smoke tests**: Use `mockBytes` / `mockBytesHex` to write sequential mock payloads into guest linear memory, `mockI32` / `mockI64`, `smokeCallTyped` (`i32`, `i64`, `f32`, `f64`), `expectTrap = true` (verifying preconditions actually trap — accepts real WebAssembly runtime traps and uncaught WebAssembly exceptions so Kotlin `require`/`check`/`throw` assertions stay consistent across `debug`/`balanced`/`fast` and `tiny`/`ultra-tiny`, while rejecting fuel exhaustion, host failures, `proc_exit`, `GuestHeapOutOfMemory`, and argument/export mismatches), and per-call or whole-run `expectCall` / `expectCallHex` / `expectNoCall` assertions (with per-argument `anyArg()` / `null` wildcards) to verify outbound host-import arguments and call-time guest linear-memory slices.
- **Verification safety defaults**:
  - `INCOMPLETE_FEATURE_SCAN` is an **error by default** whenever `contract.forbiddenFeatures` is non-empty (so an unrecognized opcode cannot hide a forbidden feature). Set `contract.allowIncompleteFeatureScan = true` to downgrade it to a warning.
  - `verify.failOnUnusedMocks` defaults to **`false`**: configured mocks, memory captures, and host-call expectations whose import is absent from the verified binary emit warnings listing their names rather than failing, so imports legitimately eliminated by DCE across profiles do not break builds. Set `verify.failOnUnusedMocks = true` to fail on unused/misspelled entries.
  - `verify.memoryExportName` (default `"memory"`) and `verify.initializeExportName` (default `"_initialize"`) are the single source of truth for both Chasm verification and `contract.requireMemoryExport` / `contract.requireReactorInitialize`.
- **Import & export signature contracts**: Pin exact formatted signatures on imports (`allowImport("env", "read", "(i32, i32) -> i32")`, `allowImports("env", mapOf(...))`, or `expectImportSignature(...)`) as well as exports (`requireExport(...)`). `allowSafeWasiPreview1()` automatically pins all 18 standard WASI Preview 1 signatures. Import/export signatures remain enforced in `debug` mode.
- **Named function bloat profiling & hints**: Pass `-Pk2wasm.symbolMap=true` (or set `emitSymbolMap = true`) to print real Kotlin function names in `k2wasmReport` with zero output-size impact. Even without a symbol map, exported functions display as `export:<name>` instead of `func[N]`, alongside automatic bloat hints (e.g., `FreeListAllocator` string pool, `random_get`, unused capabilities).
- **Size regression diffs**: Snapshot a baseline with `./gradlew k2wasmSaveBaseline` and compare future builds with `./gradlew k2wasmDiff` (optional caps via `maxRawRegressionBytes` / `maxCompressedRegressionBytes`, or override the file with `-Pk2wasm.baseline=...`).
- **Extensible Gradle hooks**: Attach custom `core` extension points directly from the DSL via `binaryPass { ... }` (`WasmBinaryPass`), `contract.rule { ... }` (`WasmContractRule`), `verify.hostImport("mod.fn") { args, mem -> ... }` (`CustomHostImport`), and `bloatHintRule { ... }` (`BloatHintRule`). When unused, `k2wasmOptimize` and `k2wasmVerify` remain fully build-cache and configuration-cache compatible (while `k2wasmReport` stays `@DisableCachingByDefault`); when populated, affected tasks automatically opt out of build-cache, incremental `UP-TO-DATE`, and configuration-cache reuse and track hook presence/keys as task inputs so adding, editing, or removing hooks never reuses stale outputs (prefer standalone `core` runners when you need custom logic inside a cached pipeline).

## Key Optimizations & Soundness Safeguards

1. **Unused `cabi_realloc` export removal**: Kotlin 2.5.0 exports `cabi_realloc` on `wasmWasi` libraries for Wasm Component Model support, rooting `FreeListAllocator`, `ArrayList`, and `wasi_snapshot_preview1.random_get`. `k2wasm` drops it automatically in non-`DEBUG` profiles (set `dropComponentModelExports = false` for Component Model builds).
2. **True zero-string precondition stripping**: The K2 IR plugin rewrites `require`/`check`/`requireNotNull`/`checkNotNull`/`error` directly to `if (...) throw X()` with the no-argument constructor so lazy message lambdas and stdlib default strings (like `"Failed requirement."`) are never referenced.
3. **Runtime-target-aligned Binaryen flags**: Aligns `wasm-opt` feature flags strictly with `runtimeTarget` (`chasm`, `wasmtime`, `wasm3`, `conservative-gc`) plus explicit `enableStackSwitching` / `enableSimd` / `enableTailCalls` overrides. `wasmtime` leaves stack-switching **off by default** (matching Wasmtime's own default embedder/CLI config); opt in via `enableStackSwitching = true` only when the host enables it. The Wasm 3.0 presets (`chasm`, `wasmtime`, `wasm3`) enable `supportsMultiMemory` and `supportsExtendedConst` (`true` by default on `WasmTargetSpec`), while `conservative-gc` disables both (`false`) for older engines. For custom feature subsets, derive from any preset via `customTargetSpec`:
   ```kotlin
   import com.xalitoria.k2wasm.core.WasmRuntimeTarget
   k2wasm {
       customTargetSpec.set(
           WasmRuntimeTarget.WASMTIME.toSpec().copy(
               cliName = "custom-host",
               supportsMultiMemory = false,
               supportsExtendedConst = false,
               // For GC-free/MVP-only output after stripping (e.g., hello-reactor), also disable:
               // supportsGc = false,
               // supportsFunctionReferences = false, // enforced by contract; Binaryen 133 folded typed refs into --enable-gc
           ),
       )
   }
   ```
   *(Note: setting `supportsFunctionReferences = true` with `supportsGc = false` leaves `--enable-gc` and the deprecated `--enable-typed-function-references` flag off in Binaryen; setting `supportsGc = true` with `supportsReferenceTypes = false` or `supportsFunctionReferences = false` fails fast with an `IllegalArgumentException` because WasmGC implies both — also set `supportsGc = false`.)*
4. **Trap-preserving & IEEE-754-safe Binaryen defaults**:
   - `--fast-math` is **disabled by default** across all profiles (`fastMath = false`) to preserve strict IEEE-754 `NaN`/`Infinity`/`-0.0` behavior and deterministic floating-point ordering (enable explicitly via `fastMath = true` when relaxation is safe).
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
        allowImports("env", mapOf("host_version" to "() -> i32", "log_i32" to "(i32) -> ()"))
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

Override any supported setting from the CLI (precedence is uniformly **`-Pk2wasm.*` > DSL > default**; read `k2wasm.effectiveTargetName`, `effectiveProfile`, `effectiveRuntimeTarget`, `effectiveSymbolMap`, `effectiveBaselineReportFile`, `effectiveWasmOptExecutable`, `effectiveConfigureWasmtimeTestRunner`, or `component.effectiveWasmToolsExecutable` in build scripts to observe CLI overrides):

- **Target properties (`target` vs. `targetName`)**: `-Pk2wasm.target` selects the WebAssembly runtime capability target (`chasm`, `wasmtime`, `wasm3`, `conservative-gc`), whereas `-Pk2wasm.targetName` (or `k2wasm.targetName`) selects the Kotlin Multiplatform WASI target name (default `"wasmWasi"`).
- **Deferred `wasmWasi` target creation**: `k2wasm` defers creating the default `"wasmWasi"` target until `afterEvaluate` so declaring `kotlin { wasmWasi("server") }` never spawns a stray `"wasmWasi"` target. If a build script references `wasmWasiMain` or `wasmWasiTest` eagerly inside `kotlin { sourceSets { ... } }`, declare `wasmWasi()` explicitly first (or use `matching { ... }.configureEach { ... }`). Likewise, read `k2wasm.effectiveTargetName` lazily (or after evaluation) to observe an adopted custom target name.

```bash
./gradlew k2wasmBuild -Pk2wasm.profile=ultra-tiny -Pk2wasm.target=chasm
./gradlew k2wasmBuild -Pk2wasm.symbolMap=true
./gradlew k2wasmSaveBaseline && ./gradlew k2wasmDiff
```

## WebAssembly Component Model (WIT / WASI Preview 2)

For hosts that load Wasm Components (such as Wasmtime 50+ embedders with WASI Preview 2), call `wasmComponent()` and configure `component { ... }`. This preserves `cabi_realloc` (`dropComponentModelExports = false`), enables `strictReactor(requireInitialize = true)`, preserves/allows `component-type:*` custom sections, suppresses the `cabi_realloc` bloat hint, runs `k2wasmComponentize` (`wasm-tools component embed` + `component new` + `validate`) after `k2wasmOptimize`, and packs the resulting component in `k2wasmPack` (`packComponent = true`):

```kotlin
k2wasm {
    moduleName = "my-addon"
    profile("balanced")       // keeps Kotlin EH; use "tiny" to lower throws to traps (0 EH tags)
    runtimeTarget("wasmtime") // stack-switching off by default; set enableStackSwitching = true if needed
    wasmComponent()

    component {
        wit("wit")            // directory or single .wit file (omit if component-type:* is already embedded)
        world = "my-world"    // optional when WIT has one world
        encoding = "utf8"     // utf8 | utf16 | compact-utf16
        adapt("wasi_snapshot_preview1", "adapters/wasi_snapshot_preview1.reactor.wasm")
        // Override wasm-tools location here or via -Pk2wasm.wasmTools=/path/to/wasm-tools
    }
}
```

- **External dependency**: `k2wasmComponentize` invokes `wasm-tools` from `PATH` or `-Pk2wasm.wasmTools=...` (install with `cargo install wasm-tools`).
- **Host runtime requirements**: Trivial scalar modules can strip down to pure MVP, but real Kotlin/Wasm components using objects, strings, collections, or `cabi_realloc` emit **WasmGC** (and **exception handling** in `balanced`/`fast`). Wasmtime hosts must enable `gc` with a collector (for example, `gc-copying` to collect cycles) and `wasm_exceptions` unless built with `useTrapsInsteadOfExceptions = true` (`tiny`/`ultra-tiny`).
- **Core vs. component verification**: `k2wasmVerify` (Chasm 2.5.0) validates the optimized core module before componentization; `k2wasmComponentize` validates the component header/sections and runs `wasm-tools validate`.

## Development

```bash
# Run all unit tests, Wasmtime runtime tests, GradleRunner functional tests, plugin validation, and checkKotlinAbi
./gradlew check

# Refresh reference ABI dumps after intentional public API changes (all modules use explicitApi())
./gradlew updateKotlinAbi

# Build, verify (Chasm 2.5.0), report, and pack all composite samples
./gradlew checkSamples

# Run everything (module checks + all samples)
./gradlew checkAll

# Publish all modules to Maven Local
./gradlew publishToMavenLocal
```

### Kotlin Upgrade Checklist

When bumping the Kotlin version (currently `2.5.0`), re-verify these lockstep APIs and flags:
- `compiler-plugin`: `@OptIn(ExperimentalCompilerApi::class, MessageCollectorAccess::class, UnsafeDuringIrConstructionAPI::class)` K2 IR lowering in `K2WasmIrTransformer` and `PreconditionRewriter`.
- `runtime`: `@OptIn(ComponentModelInternalApi::class)` call to `kotlin.wasm.unsafe.componentModelRealloc` inside `allocateScratchBuffer` (confirm it still delegates to the singleton allocator with 8-byte alignment and non-zero base addresses).
- `core`: unstable `-Xwasm-*` link flags in `BinaryenPipeline.kotlinLinkCompilerArgs` and Kotlin/Wasm's `cabi_realloc` / dead string-table loader shapes.
- `build.gradle.kts`: `@OptIn(ExperimentalAbiValidation::class)` `abiValidation()` configuration and reference dumps (`./gradlew updateKotlinAbi`).

## License

Copyright (C) 2026 Xalitoria.

This project is licensed under the **Mozilla Public License Version 2.0 (`MPL-2.0`)** — see [LICENSE](LICENSE) for the full text.

> This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

Exhibit B ("Incompatible With Secondary Licenses") is **not** applied, so `k2wasm` remains compatible with Secondary Licenses such as `GPL-3.0`. Modifications to `k2wasm`'s own source files remain under `MPL-2.0`, while larger works (including compiled `.wasm` plugins, mods, and addons) may be distributed under other licenses.

