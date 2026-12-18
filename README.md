# k2wasm

**k2wasm** is a build tool and helper library for **Kotlin/Wasm (`wasmWasi`)**, built on top of **Kotlin 2.5.0** and **Gradle 9.9.4**.

WebAssembly (`.wasm`) is a small, fast, sandboxed file format that runs safely inside other apps, games, or servers. Normally, Kotlin/Wasm produces fairly big `.wasm` files. `k2wasm` lets you keep writing normal Kotlin code while automatically shrinking those files, checking them for common mistakes at compile time, and running quick built-in tests before you ship.

> [!NOTE]
> **AI assistance:** We use AI to help write code, tests, and docs. A human carefully reviews and tests everything before release.

> [!WARNING]
> **0.x.x versions can break things:** `k2wasm` is still on a `0.x.x` version (`0.1.0`) and in active development. Settings, tasks, APIs, and generated files can change or break between updates (with no backwards-compatibility shims before `1.0.0`). Always pin an exact version — never `+` or `latest` — and check the release notes or commit log before updating. Once `k2wasm` reaches `1.0.0`, updates stay backward compatible.

## Documentation

Full guides, examples, and troubleshooting live on the **Xalitoria Wiki**:

- **Online:** [wiki.xalitoria.com/k2wasm](https://wiki.xalitoria.com/k2wasm/)
- **In this repo:** [`wiki/`](wiki/Home.md)
  - [Overview](wiki/Home.md) — what `k2wasm` does and what you need
  - [Installation](wiki/Installation.md) — adding `k2wasm` and creating a starter project
  - [Configuration](wiki/Configuration.md) — profiles, targets, benchmarks, bundling, and CLI flags
  - [Safety and Testing](wiki/Safety-and-Testing.md) — compiler checks, contracts, built-in tests, and size diffs
  - [Component Model and Extensions](wiki/Component-Model-and-Extensions.md) — building WASI Preview 2 components and adding custom hooks
  - [Development and Troubleshooting](wiki/Development-and-Troubleshooting.md) — Gradle tasks, versioning rules, upgrading Kotlin, and common fixes

## What You Get

- **Much smaller `.wasm` files:** Pick a preset like `debug`, `balanced`, `fast`, `tiny`, or `ultra-tiny` (similar to Rust build profiles).
- **Early safety checks:** Catch accidental memory allocations (`@WasmNoAlloc`), banned APIs, duplicate export names, and oversized files during the build instead of after release.
- **Built-in tests (no host app needed):** Mock host functions and test your exported functions right inside Gradle using the embedded Chasm 2.5.0 WebAssembly runtime.
- **Clean, repeatable bundles:** Zip your `.wasm` file, extra assets, and a machine-readable `abi.json` description so identical code produces the exact same file every time.
- **Component Model ready:** Optionally wrap your output into a WebAssembly Component (WIT / WASI Preview 2) using `wasm-tools`.

## Size Snapshot

Measured with Kotlin 2.5.0, Binaryen 133, and Chasm 2.5.0 (see the [full benchmark tables](wiki/Configuration.md#benchmarks)):

| Sample | Official Kotlin (default) | `k2wasm` `tiny` | `k2wasm` `ultra-tiny` |
|---|---:|---:|---:|
| [`hello-reactor`](samples/hello-reactor) | 18,544 B | **164 B** | **164 B** |
| [`minekmp-interceptor`](samples/minekmp-interceptor) | 18,770 B | **14,945 B** | **11,495 B** |

## Quick Start

`k2wasm` is not published to a public Maven repository yet. Use it via Gradle `includeBuild` (or run `./gradlew publishToMavenLocal` first):

**File:** `settings.gradle.kts`
```kotlin
pluginManagement {
    includeBuild("../k2wasm")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
includeBuild("../k2wasm")
```

**File:** `build.gradle.kts`
```kotlin
plugins {
    id("com.xalitoria.k2wasm")
}

k2wasm {
    moduleName = "my-plugin"
    profile("tiny")        // debug | balanced | fast | tiny | ultra-tiny
    runtimeTarget("chasm") // chasm | wasmtime | wasm3 | conservative-gc
    strictReactor()

    contract {
        allowSafeWasiPreview1()
        requireExport("on_enable", signature = "() -> i32")
    }

    verify {
        smokeCall("on_enable", expectedI32 = 1)
    }
}
```

Then build, shrink, and test your module:

```bash
./gradlew k2wasmBuild
```

Override the profile or target from the command line without editing `build.gradle.kts`:

```bash
./gradlew k2wasmBuild -Pk2wasm.profile=debug
./gradlew k2wasmBuild -Pk2wasm.profile=ultra-tiny -Pk2wasm.target=wasmtime
```

## Modules

| Module | Artifact (`com.xalitoria.k2wasm`) | What It Does |
|---|---|---|
| [`runtime`](runtime) | `k2wasm-runtime` | Fast temporary byte buffers (`ScratchBuffer`, `ScratchCursor`) and annotations (`@WasmNoAlloc`, `@WasmAllocates`, `@WasmCapability`, `@WasmFuelBudget`) across 10 Kotlin Multiplatform targets. |
| [`compiler-plugin`](compiler-plugin) | `k2wasm-compiler-plugin` | Kotlin 2.5.0 compiler plugin that shrinks error-message strings, checks `@WasmNoAlloc` and banned APIs, catches duplicate exports, and collects ABI metadata. |
| [`core`](core) | `k2wasm-core` | Standalone, Gradle-free library for inspecting, shrinking, checking, zipping, and testing WebAssembly files with Chasm 2.5.0. |
| [`gradle-plugin`](gradle-plugin) | `k2wasm-gradle-plugin` | Gradle plugin (`id("com.xalitoria.k2wasm")`) that adds the `k2wasm { ... }` block and the 8 `k2wasm*` tasks. |
| [`samples`](samples) | *(composite build)* | Two runnable example projects: `hello-reactor` and `minekmp-interceptor`. |

## Development

```bash
./gradlew check                 # Unit tests, Wasmtime runtime tests, functional tests, and ABI checks
./gradlew checkSamples          # Build, verify, report, and pack both sample projects
./gradlew checkAll              # Run both check and checkSamples
./gradlew publishToMavenLocal   # Install all modules into your local ~/.m2 folder
```

See [CODE_STYLE.md](CODE_STYLE.md) for coding standards and [Development and Troubleshooting](wiki/Development-and-Troubleshooting.md) for versioning rules, ABI updates (`updateKotlinAbi`), and the Kotlin upgrade checklist.

## License

Copyright (C) 2026 Xalitoria. Licensed under the **Mozilla Public License Version 2.0 (`MPL-2.0`)** — see [LICENSE](LICENSE).

In short: if you change `k2wasm`'s own source files and share them, those changes stay under `MPL-2.0`. The `.wasm` plugins, mods, or apps you build *with* `k2wasm` (and larger projects that include it) can use any license you like, including `GPL-3.0`.
