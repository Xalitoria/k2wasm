# k2wasm

**k2wasm** is a build tool and helper library for **Kotlin/Wasm (`wasmWasi`)**, built on top of **Kotlin 2.5.0** and **Gradle 9.9.4**.

WebAssembly (`.wasm`) is a small, fast, sandboxed file format that runs safely inside other apps, games, or servers. Normally, Kotlin/Wasm produces fairly big `.wasm` files. `k2wasm` lets you keep writing normal Kotlin code while automatically shrinking those files, catching common mistakes at compile time, and running quick built-in tests before you ship.

**AI assistance:** We use AI to help write code, tests, and docs. A human carefully reviews and tests everything before release.

> [!WARNING]
> **0.x.x versions can break things:** `k2wasm` is still on a `0.x.x` version (`0.1.0`) and in active development. Settings, tasks, APIs, and generated files can change or break between updates (with no backward-compatibility shims before `1.0.0`). Always pin an exact version — never `+` or `latest` — and check the release notes or commit log before updating. Once `k2wasm` reaches `1.0.0`, updates stay backward compatible.

## Contents

- [Documentation](#documentation)
- [What You Get](#what-you-get)
- [Size Snapshot](#size-snapshot)
- [Prerequisites](#prerequisites)
- [Quick Start](#quick-start)
- [Modules](#modules)
- [Development](#development)
- [License](#license)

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
- **Clean, repeatable bundles:** Zip your `.wasm` file, extra assets, and a machine-readable `abi.json` description (the module's list of exported and imported functions) so identical code produces the exact same file every time.
- **Component Model ready:** Optionally wrap your output into a WebAssembly Component (`WIT` interface format / `WASI Preview 2` standard API) using `wasm-tools`.

## Size Snapshot

Measured with Kotlin 2.5.0, Binaryen 133, and Chasm 2.5.0 (see the [full benchmark tables](wiki/Configuration.md#benchmarks)):

| Sample | Official Kotlin (default) | `k2wasm` `tiny` | `k2wasm` `ultra-tiny` |
|---|---:|---:|---:|
| [`hello-reactor`](samples/hello-reactor) | 18,544 B | **164 B** | **164 B** |
| [`minekmp-interceptor`](samples/minekmp-interceptor) | 18,770 B | **14,945 B** | **11,495 B** |

## Prerequisites

- **Java 25+** to run Gradle (Gradle can download it automatically via Foojay). The jars `k2wasm` publishes target **Java 21**.
- **Kotlin 2.5.0** (`k2wasm-compiler-plugin` hooks directly into Kotlin 2.5.0, so versions must match).
- **Gradle 9.9.4** through the included wrapper (`./gradlew` on Linux/macOS, `gradlew.bat` on Windows).
- **`wasm-tools` (optional):** only needed for Component Model builds (`cargo install wasm-tools`). You do not need to install `wasm-opt` (Binaryen) or Wasmtime yourself — Kotlin/Wasm downloads both automatically.

## Quick Start

`k2wasm` is not published to a public Maven repository yet. Use it through Gradle `includeBuild` (if `k2wasm` is cloned right next to your project) or through your local Maven cache (`publishToMavenLocal`).

**File:** `settings.gradle.kts` (using `includeBuild`)

```kotlin
pluginManagement {
    includeBuild("../k2wasm")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
includeBuild("../k2wasm")

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}
```

To use `publishToMavenLocal` instead, run `./gradlew publishToMavenLocal` inside `k2wasm`, point `pluginManagement` and `dependencyResolutionManagement` at `mavenLocal { content { includeGroup("com.xalitoria.k2wasm") } }`, and add `version "0.1.0"` to the plugin block below (see [wiki/Installation.md](wiki/Installation.md) for the full snippet).

**File:** `build.gradle.kts`

```kotlin
plugins {
    id("com.xalitoria.k2wasm") // add `version "0.1.0"` when loading from mavenLocal()
}

k2wasm {
    moduleName = "my-plugin"
    profile("tiny")        // debug | balanced | fast | tiny | ultra-tiny
    runtimeTarget("chasm") // chasm | wasmtime | wasm3 | conservative-gc
    strictReactor()        // reusable library mode (loaded once and called many times)

    contract {
        allowSafeWasiPreview1()                            // allow safe standard system calls
        requireExport("on_enable", signature = "() -> i32") // i32 = 32-bit Int
    }

    verify {
        smokeCall("on_enable", expectedI32 = 1)
    }
}
```

**File:** `src/wasmWasiMain/kotlin/HelloReactor.kt`

```kotlin
import kotlin.wasm.WasmExport

@WasmExport("on_enable")
fun onEnable(): Int = 1
```

If you are starting in a fresh folder, copy the Gradle 9.9.4 wrapper from `../k2wasm` (`cp -r ../k2wasm/gradlew* ../k2wasm/gradle .`), then build, shrink, and test your module:

```console
user $ ./gradlew k2wasmBuild
```

Override the profile or target from the command line without editing `build.gradle.kts`:

```console
user $ ./gradlew k2wasmBuild -Pk2wasm.profile=debug
user $ ./gradlew k2wasmBuild -Pk2wasm.profile=ultra-tiny -Pk2wasm.target=wasmtime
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

```console
user $ ./gradlew check                 # Unit tests, Wasmtime runtime tests, functional tests, and ABI checks
user $ ./gradlew checkSamples          # Build, verify, report, and pack both sample projects
user $ ./gradlew checkAll              # Run both check and checkSamples
user $ ./gradlew publishToMavenLocal   # Install all modules into your local ~/.m2 folder
```

See [`CODE_STYLE.md`](CODE_STYLE.md) for coding standards and [Development and Troubleshooting](wiki/Development-and-Troubleshooting.md) for versioning rules, ABI updates (`updateKotlinAbi`), and the Kotlin upgrade checklist.

## License

Copyright (C) 2026 Xalitoria. Licensed under the **Mozilla Public License Version 2.0 (`MPL-2.0`)** — see [`LICENSE`](LICENSE).

In short: if you modify `k2wasm`'s own source files and share them, those changes stay under `MPL-2.0`. Under `MPL-2.0` §§3.2–3.3, the `.wasm` plugins, mods, or larger projects you build with `k2wasm` can use another license (including `GPL-3.0`), as long as any `k2wasm` source files bundled in what you distribute remain available under `MPL-2.0` — see the [Mozilla MPL-2.0 FAQ](https://www.mozilla.org/en-US/MPL/2.0/FAQ/).
