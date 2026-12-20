# Configuration

Everything in `k2wasm` is configured inside the `k2wasm { ... }` block in `build.gradle.kts`. Most options accept simple strings (like `profile("tiny")`), so you do not need to import any Kotlin classes.

## Build Profiles

A **profile** controls how hard `k2wasm` shrinks or speeds up your `.wasm` file, and whether it keeps normal Kotlin `try`/`catch` exceptions or turns throws into instant **traps** (a safe, immediate stop inside the WebAssembly sandbox, like Rust's `panic = "abort"`).

The default profile is **`tiny`** *(note: the alias `default` selects `balanced`, not the default profile `tiny`)*.

| Profile | Aliases | Best For | Keeps Kotlin Exceptions? | Keeps Debug Info? | Runs `wasm-opt`? |
|---|---|---|---:|---:|---:|
| `debug` | `dev` | Fast local coding and readable stack traces | Yes | Yes | No |
| `balanced` | `default`, `s`, `os` | Production builds that still need `try`/`catch` | Yes | No | Yes (`-Os` main passes, final `-Oz` polish) |
| `fast` | `speed`, `o3` | Maximum runtime speed (keeps `try`/`catch`) | Yes | No | Yes (`-O3`) |
| `tiny` *(default)* | `size`, `small`, `z`, `oz` | Small plugins; throws become traps and `require`/`check` message text is stripped | No (traps) | No | Yes (closed-world `-Oz`) |
| `ultra-tiny` | `ultratiny`, `min`, `minimal` | Smallest possible file: `tiny` plus dropping Kotlin's extra array bounds wrappers (WebAssembly still traps safely on out-of-bounds access) and running `wasm-opt --converge` | No (traps) | No | Yes (`--converge`) |

```kotlin
k2wasm {
    profile("tiny")
}
```

## Runtime Targets

A **runtime target** tells `k2wasm` which WebAssembly features your host engine actually supports, so `wasm-opt` never emits an instruction your host cannot run.

The default runtime target is **`wasm3`**.

| Target | Best For | Tail Calls | SIMD | Memory64 | Threads | Multi-Memory and Extended-Const |
|---|---|---:|---:|---:|---:|---:|
| `chasm` | Chasm 2.5.0 | Yes | No | No | No | Yes |
| `wasmtime` | Wasmtime 47+ (tested on Wasmtime 49.0.1; stack-switching stays off by default, matching Wasmtime's defaults) | Yes | Yes | Yes | Yes | Yes |
| `wasm3` *(default)* | Portable WebAssembly 3.0 engines | Yes | No | No | No | Yes |
| `conservative-gc` | Older WasmGC engines or strict embedded hosts | No | No | No | No | No |

You can also flip `enableStackSwitching`, `enableSimd`, or `enableTailCalls` explicitly on top of a target.

> [!NOTE]
> Even with `tiny` or `ultra-tiny`, real Kotlin code that creates objects, strings, collections, or allocates linear memory uses **WasmGC** (WebAssembly garbage collection). On Wasmtime, enable the `gc` feature (with a collector such as `gc-copying`) and `wasm_exceptions` unless you built with traps (`tiny` / `ultra-tiny`).

### Custom Target Specs

If your host engine supports a different mix of features, start from any built-in preset and copy it with `customTargetSpec`:

**File:** `build.gradle.kts`
```kotlin
import com.xalitoria.k2wasm.core.WasmRuntimeTarget

k2wasm {
    customTargetSpec.set(
        WasmRuntimeTarget.WASMTIME.toSpec().copy(
            cliName = "custom-host",
            supportsMultiMemory = false,
            supportsExtendedConst = false,
            // For GC-free / MVP-only output after stripping (like hello-reactor), also disable:
            // supportsGc = false,
            // supportsFunctionReferences = false, // enforced by contract; Binaryen 133 folds typed refs into --enable-gc
        ),
    )
}
```

> [!IMPORTANT]
> Because WasmGC depends on both `reference-types` and `function-references`, setting `supportsGc = true` with either `supportsReferenceTypes = false` or `supportsFunctionReferences = false` fails immediately with an `IllegalArgumentException`. Set `supportsGc = false` too when turning those off.

You can also override a whole profile using `customProfileSpec.set(...)`.

## Reactor Mode and Custom Target Names

- **Strict reactors:** A **reactor** is a `.wasm` library that a host loads once and calls many times (instead of a command-line program that runs `main()` and exits). Call `strictReactor()` to turn Kotlin's `start` section into a `_initialize() -> ()` export. Pass `strictReactor(requireInitialize = true)` to guarantee an empty `_initialize` export even if no startup code is left.
- **Custom KMP target name (`targetName`):** By default, `k2wasm` waits until after your build script finishes configuring before creating a `"wasmWasi"` target. That way, if you write `kotlin { wasmWasi("server") }`, `k2wasm` adopts `"server"` instead of creating a stray `"wasmWasi"` target. You can also set `targetName = "server"` explicitly (or pass `-Pk2wasm.targetName=server`).
  - Do not mix up `-Pk2wasm.target` (the WebAssembly runtime engine, like `chasm` or `wasmtime`) with `-Pk2wasm.targetName` (the Kotlin Multiplatform target name, like `wasmWasi` or `server`).
  - If your build script touches `wasmWasiMain` or `wasmWasiTest` directly inside `kotlin { sourceSets { ... } }`, call `wasmWasi()` first (or use `matching { ... }.configureEach { ... }`).

## Command-Line Overrides (`-Pk2wasm.*`)

Every supported CLI flag follows one simple rule: **`-Pk2wasm.*` > `build.gradle.kts` > default** (even when `customProfileSpec` or `customTargetSpec` is set — `k2wasm` prints a warning when the CLI overrides a custom spec).

| CLI Flag | What It Overrides | Read in Build Scripts Via |
|---|---|---|
| `-Pk2wasm.profile=tiny` | Build profile | `k2wasm.effectiveProfile` |
| `-Pk2wasm.target=wasmtime` | Runtime engine target | `k2wasm.effectiveRuntimeTarget` |
| `-Pk2wasm.targetName=server` | KMP WASI target name | `k2wasm.effectiveTargetName` (read lazily) |
| `-Pk2wasm.symbolMap=true` | Emit readable Kotlin names in `k2wasmReport` | `k2wasm.effectiveSymbolMap` |
| `-Pk2wasm.baseline=path.json` | Baseline JSON file for save/diff | `k2wasm.effectiveBaselineReportFile` |
| `-Pk2wasm.wasmOpt=/path/to/wasm-opt` | Custom `wasm-opt` binary | `k2wasm.effectiveWasmOptExecutable` |
| `-Pk2wasm.wasmtime=false` | Auto-configure Wasmtime test runner | `k2wasm.effectiveConfigureWasmtimeTestRunner` |
| `-Pk2wasm.wasmTools=/path/to/wasm-tools` | Custom `wasm-tools` binary | `k2wasm.component.effectiveWasmToolsExecutable` |

```bash
./gradlew k2wasmBuild -Pk2wasm.profile=ultra-tiny -Pk2wasm.target=chasm
./gradlew k2wasmBuild -Pk2wasm.symbolMap=true
./gradlew k2wasmSaveBaseline && ./gradlew k2wasmDiff
```

## Bundling (`.zip` / `.mkmp`)

Use `bundle { ... }` to package your `.wasm` file, extra files (like a `manifest.toml`), and an optional `abi.json` description into a **deterministic** ZIP file (meaning the exact same code produces the exact same bytes every time, with no random timestamps):

**File:** `build.gradle.kts`
```kotlin
k2wasm {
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

## How `k2wasm` Shrinks Files Safely

`k2wasm` deletes unused code, error text, and extra runtime pieces while keeping your math and safety checks intact. Here is what happens under the hood:

1. **Drops unused `cabi_realloc`:** Kotlin 2.5.0 exports `cabi_realloc` for Component Model builds, which pulls in Kotlin's memory allocator (`FreeListAllocator`), `ArrayList`, and `random_get`. Non-`debug` builds remove it automatically unless you enable `wasmComponent()` or set `dropComponentModelExports = false`.
2. **True zero-string checks:** In `tiny` and `ultra-tiny`, the compiler plugin rewrites `require`, `check`, `requireNotNull`, `checkNotNull`, and `error` to throw a no-argument exception, so your message text and Kotlin's default messages (like `"Failed requirement."`) are completely gone from the binary.
3. **Prunes dead startup string loaders:** `WasmStripper.pruneDeadInitStringTable` removes leftover empty `start` string-table loaders only when nothing else reads data segments, then cleans up unused functions and types.
4. **Safe math and trap flags by default:**
   - `--fast-math` is **off** (`fastMath = false`) so `NaN`, `Infinity`, and `-0.0` follow strict IEEE-754 rules.
   - `--traps-never-happen` is turned **off** automatically when throws become traps, so Binaryen cannot delete your `require(...)` checks.
   - `--ignore-implicit-traps` is **off** by default because Binaryen 133 can miscompile WasmGC null checks inside `FreeListAllocator`.

## Benchmarks

Measured with **Kotlin 2.5.0**, **Binaryen 133**, and **Chasm 2.5.0**. **Raw** is the `.wasm` file size on disk, **DEFLATE** is the compressed size (like inside a ZIP), and **fuel** is roughly how many WebAssembly instructions Chasm ran.

### `hello-reactor`

2 host imports, 2 exports, `@WasmNoAlloc`, and `require(...)` with string interpolation:

| Build | Raw `.wasm` | DEFLATE | Functions | Imports | Tags | Features | `add_values` fuel (ok / trap) |
|---|---:|---:|---:|---:|---:|---|---|
| Official KGP 2.5.0 dev library | 698,267 B | — | — | — | — | — | — |
| Official KGP 2.5.0 prod (pre-Binaryen) | 54,524 B | 21,973 B | — | — | 1 | — | — |
| Official KGP 2.5.0 default Binaryen | 18,544 B | 8,599 B | — | 3 | 1 | — | — |
| `k2wasm` `balanced` (keeps Kotlin EH) | 6,691 B | 3,455 B | 11 | 2 | 1 | `gc`, `exception-handling` | 1 / 96 (`ThrownException`) |
| `k2wasm` `fast` (keeps Kotlin EH) | 6,589 B | 3,371 B | 6 | 2 | 1 | `gc`, `exception-handling` | 1 / 71 (`ThrownException`) |
| `k2wasm` `tiny` | **164 B** | **142 B** | **2** | **2 (0 WASI)** | **0** | **`mvp`** | **1 / 1 (`Unreachable`)** |
| `k2wasm` `ultra-tiny` | **164 B** | **142 B** | **2** | **2 (0 WASI)** | **0** | **`mvp`** | **1 / 1 (`Unreachable`)** |

The 164-byte `hello-reactor.wasm` is pure WebAssembly MVP and ahead-of-time compiles on Wasmtime 47+ (tested on **Wasmtime 49.0.1**) using default flags (13,968 B `.cwasm`, no `-W gc` needed).

### `minekmp-interceptor`

5 host imports, reusable `allocateScratchBuffer(256)` + `@WasmNoAlloc`, 52-byte binary payload, `_initialize` reactor, and `.mkmp` bundle:

| Build | Raw `.wasm` | DEFLATE | `.mkmp` (with `abi.json`) | Functions | Imports | Tags | `on_player_move` fuel (`PASS` / `CANCEL`) |
|---|---:|---:|---:|---:|---:|---:|---|
| Official KGP 2.5.0 dev library | 710,983 B | — | — | — | — | — | — |
| Official KGP 2.5.0 prod (pre-Binaryen) | 55,864 B | 22,568 B | — | — | — | 1 | — |
| Official KGP 2.5.0 default Binaryen | 18,770 B | 8,742 B | — | — | 6 | 1 | — |
| `k2wasm` `balanced` | 18,124 B | 8,727 B | 9,944 B | 108 | 6 | 1 | 19 / 19 |
| `k2wasm` `fast` | 17,193 B | 8,033 B | 9,247 B | 69 | 6 | 1 | **12 / 12** |
| `k2wasm` `tiny` | 14,945 B | 7,444 B | 8,696 B | 84 | 6 | 0 | 24 / 24 |
| `k2wasm` `ultra-tiny` | **11,495 B** | **5,924 B** | **7,102 B** | **67** | **5 (0 WASI)** | **0** | 19 / 19 |

## See Also

- Check imports, limits, mocks, and reports in [Safety and Testing](Safety-and-Testing).
- Build WASI Preview 2 components or add custom hooks in [Component Model and Extensions](Component-Model-and-Extensions).
