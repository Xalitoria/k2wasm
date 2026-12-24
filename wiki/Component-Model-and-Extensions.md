# Component Model and Extensions

This page covers two advanced features: wrapping your module as a **WebAssembly Component** and plugging your own Kotlin code into `k2wasm`'s pipeline.

## WebAssembly Component Model (WIT / WASI Preview 2)

A **WebAssembly Component** is a newer wrapper format (used by WASI Preview 2 hosts like Wasmtime 47+, tested on Wasmtime 49.0.1) that lets different programming languages share typed interfaces described in `.wit` files.

Call `wasmComponent()` and add a `component { ... }` block:

**File:** `build.gradle.kts`
```kotlin
k2wasm {
    moduleName = "my-addon"
    profile("balanced")       // keeps Kotlin exceptions; use "tiny" for traps (0 exception tags)
    runtimeTarget("wasmtime") // stack-switching stays off by default; set enableStackSwitching = true if needed
    wasmComponent()

    component {
        wit("wit")            // folder or single .wit file (omit if component-type:* is already embedded)
        world = "my-world"    // optional when the WIT folder has only one world
        encoding = "utf8"     // utf8 | utf16 | compact-utf16
        adapt("wasi_snapshot_preview1", "adapters/wasi_snapshot_preview1.reactor.wasm")
        // Optional: generate Kotlin/Wasm Canonical ABI bindings directly from the WIT world
        generateBindings(
            packageName = "com.example.addon.bindings",
            exportImpls = mapOf("api" to "com.example.addon.MyApi"),
        )
        // Override wasm-tools here or pass -Pk2wasm.wasmTools=/path/to/wasm-tools
    }
}
```

### What `wasmComponent()` Changes Automatically

- Keeps `cabi_realloc` (`dropComponentModelExports = false`).
- Enables `strictReactor(requireInitialize = true)` (emitting a standalone `() -> ()` trampoline when Binaryen `--closed-world` places Kotlin's `start` function inside a WasmGC `rec` group).
- Keeps and allows `component-type:*` custom sections.
- Hides the `cabi_realloc` bloat hint in `k2wasmReport`.
- Runs `k2wasmComponentize` (`wasm-tools component embed` -> `component new` -> `validate`) right after `k2wasmOptimize`.
- Packs the finished component (not the inner core module) inside `k2wasmPack` (`packComponent = true`).

### Generating Kotlin WIT Bindings (`k2wasmGenerateWitBindings`)

Set `component.generateBindings(packageName, exportImpls)` to generate Kotlin/Wasm Canonical ABI source files (`Types.kt`, `CabiRuntime.kt`, `Imports.kt`, `Exports.kt`) from your `.wit` file or directory and wire them automatically into `<targetName>Main`:

- **Supported WIT types:** `bool`, `u8`/`u16`/`u32`/`u64`, `s8`/`s16`/`s32`/`s64`, `f32`/`f64`, `char`, `string` (`utf8` / `utf16`), `list<T>` (`ByteArray` for `list<u8>`, `List<T>` otherwise), `option<T>` (`T?` or `WitOption<T>` for nested options), `result<T, E>` (`WitResult<T, E>`), `tuple<...>`, `record`, `enum`, `flags`, `variant`, `type` aliases, `use`, and world `include`. (`resource`, `borrow`/`own`, `future`/`stream`, and `async` fail closed with clear diagnostics.)
- **Zero extra runtime dependency:** Generated files rely only on Kotlin's standard `kotlin.wasm` / `kotlin.wasm.unsafe` APIs and free incoming guest parameters and outgoing `cabi_post_*` buffers explicitly via `componentModelRealloc`.
- **Direct export wiring:** Passing `exportImpls = mapOf("views" to "com.example.MyViews")` (or `exportImpl("views", "com.example.MyViews")`) wires `@WasmExport` directly to your implementation so Binaryen `--closed-world` and IR DCE keep it reachable without manual registration.

### Requirements and Limits

- **Install `wasm-tools` yourself:** Unlike `wasm-opt`, `k2wasm` does not download `wasm-tools`. Install it with `cargo install wasm-tools` (or pass `-Pk2wasm.wasmTools=/path/to/wasm-tools`).
- **Host runtime flags:** Tiny scalar modules can shrink to pure MVP, but real Kotlin components using objects, strings, collections, or `cabi_realloc` emit **WasmGC** (and exception handling in `balanced`/`fast`). Enable `gc` (with a collector such as `gc-copying`) and `wasm_exceptions` on Wasmtime unless you built with `tiny`/`ultra-tiny`.
- **What gets verified:** `k2wasmVerify` (Chasm 2.5.0) validates and smoke-tests the inner **core** `.wasm` module before wrapping. `k2wasmComponentize` then checks the component header/section framing and runs `wasm-tools validate`. (The built-in `WasmBinaryInspector.inspectComponent` reads section headers and counts rather than decoding full WIT types.)

## Custom Gradle DSL Hooks

You can attach your own Kotlin callbacks directly inside `build.gradle.kts` to customize every stage of the pipeline:

| Hook | Backing `k2wasm-core` Type | Runs In |
|---|---|---|
| `binaryPass { ... }` | `WasmBinaryPass` | `k2wasmOptimize` (after built-in cleanup) |
| `contract.rule { ... }` | `WasmContractRule` | `k2wasmVerify` |
| `verify.hostImport("mod.fn") { args, mem -> ... }` | `CustomHostImport` | `k2wasmVerify` (Chasm runtime) |
| `bloatHintRule { ... }` | `BloatHintRule` | `k2wasmReport` |

> [!NOTE]
> **Caching with hooks:** In short, Gradle can cache tasks automatically until you pass custom Kotlin lambdas — once you add a hook, `k2wasm` turns off caching on that task so your edits always run fresh.
>
> Under the hood: without hooks, `k2wasmOptimize` and `k2wasmVerify` stay fully build-cache and configuration-cache friendly (`k2wasmReport` stays `@DisableCachingByDefault`). Because Gradle cannot safely fingerprint arbitrary lambda bytecode, adding any hook disables build-cache, `UP-TO-DATE`, and configuration-cache reuse on the affected task and tracks hook counts/keys as task inputs. That guarantees adding, editing, or removing a hook never reuses stale output.

If you need custom logic inside a **cached** build pipeline, write a custom Gradle task backed by `k2wasm-core` directly instead of an inline DSL lambda.

## Using `k2wasm-core` Without Gradle

`com.xalitoria.k2wasm:k2wasm-core` has **no** dependency on Gradle or Kotlin's compiler. You can embed it in your own CLI, server, or build tool to:

- Inspect core `.wasm` modules and component framing (`WasmBinaryInspector`, `WasmSectionScanner`).
- Run strip passes and custom `WasmBinaryPass` transforms (`WasmStripper`).
- Resolve profiles and targets programmatically (`OptimizationProfileSpec`, `WasmTargetSpec`, `ResolvedOptimizationSettings.resolve`).
- Parse WIT definitions and generate Kotlin/Wasm Canonical ABI bindings (`WitParser`, `WitKotlinGenerator`).
- Execute the full optimization or component pipeline with a custom `CommandExecutor` (`WasmOptimizationRunner`, `ComponentPipeline.execute`).
- Evaluate contracts, generate size reports/diffs, write deterministic ZIPs, and run Chasm smoke tests (`WasmContract`, `SizeReport`, `DeterministicZipPacker`, `ChasmVerifier`).

## See Also

- Review all 9 Gradle tasks and versioning rules in [Development and Troubleshooting](Development-and-Troubleshooting).
- Check contract and Chasm verification defaults in [Safety and Testing](Safety-and-Testing).
