# k2wasm

**k2wasm** is a build tool and helper library for **Kotlin/Wasm** (`wasmWasi`), built for **Kotlin 2.5.0** and **Gradle 9.9.4**.

New to WebAssembly (`.wasm`)? Think of a `.wasm` file as a tiny, fast, locked-down mini-program that another app, game, or server can safely run as a plugin.

Out of the box, Kotlin/Wasm produces `.wasm` files that are much larger than hand-written plugins. `k2wasm` lets you keep writing normal Kotlin — with full IDE autocomplete and shared `commonMain` code — while automatically shrinking your output, catching mistakes at compile time, and smoke-testing your plugin right inside Gradle.

## What `k2wasm` Includes

| Module | Artifact (`com.xalitoria.k2wasm`) | What It Does |
|---|---|---|
| **Runtime** | `k2wasm-runtime` | Fast, reusable byte buffers (`ScratchBuffer`, `ScratchCursor`) and annotations (`@WasmNoAlloc`, `@WasmAllocates`, `@WasmCapability`, `@WasmFuelBudget`). Works on 10 Kotlin Multiplatform targets (`wasmWasi`, `wasmJs`, `jvm`, `linuxX64`, `linuxArm64`, `macosArm64`, `iosArm64`, `iosSimulatorArm64`, `iosX64`, `mingwX64`). |
| **Compiler Plugin** | `k2wasm-compiler-plugin` | A Kotlin 2.5.0 plugin that runs on your `wasmWasi` code. It removes bulky error-message text in tiny builds, checks `@WasmNoAlloc` and banned APIs, catches duplicate `@WasmExport` names, warns about misplaced annotations, and saves ABI metadata (a list of your imports and exports). |
| **Core** | `k2wasm-core` | A standalone library with no Gradle dependency. It inspects and trims `.wasm` files, checks contracts, reads symbol maps, creates size reports and diffs, builds repeatable ZIP bundles, runs `wasm-tools` for components, and tests modules using **Chasm 2.5.0** (a pure-Kotlin WebAssembly 3.0 runtime). |
| **Gradle Plugin** | `com.xalitoria.k2wasm` (`k2wasm-gradle-plugin`) | Adds the easy `k2wasm { ... }` block (no Kotlin imports needed) and 9 `k2wasm*` Gradle tasks with build-cache and configuration-cache support. |

## Requirements

| Tool | Version | Notes |
|---|---|---|
| **k2wasm** | `0.1.0` | Published on [`https://maven.xali.host/releases`](https://maven.xali.host/releases) (snapshots on `/snapshots`; also supports `includeBuild` and `publishToMavenLocal`). |
| **Gradle** | `9.9.4` | Run through the project's wrapper (`./gradlew` or `gradlew.bat`). |
| **Java (Gradle daemon)** | `25` | Pinned in `gradle/gradle-daemon-jvm.properties`. Compiled jars target **Java 21**. |
| **Kotlin** | `2.5.0` | Required because the compiler plugin hooks into Kotlin 2.5.0 internals. |
| **Binaryen (`wasm-opt`)** | *(auto)* | Downloaded automatically by Kotlin/Wasm (Binaryen version 133 in Kotlin 2.5.0). |
| **wasm-tools** | *(optional)* | Only needed if you build WebAssembly Components (`cargo install wasm-tools`). |

> [!NOTE]
> `k2wasm` targets **`wasmWasi`** (standalone/embedded WebAssembly, not browser `wasmJs`). Your project can still have a `wasmJs` target or other Kotlin Multiplatform targets alongside it without conflict.

## Quick Start

1. Add Xalitoria's Maven repository (`https://maven.xali.host/releases`) in `settings.gradle.kts`, scoped to `com.xalitoria.k2wasm`.

   **File:** `settings.gradle.kts`
   ```kotlin
   pluginManagement {
       repositories {
           maven("https://maven.xali.host/releases") {
               content { includeGroup("com.xalitoria.k2wasm") }
           }
           gradlePluginPortal()
           mavenCentral()
       }
   }

   dependencyResolutionManagement {
       @Suppress("UnstableApiUsage")
       repositories {
           maven("https://maven.xali.host/releases") {
               content { includeGroup("com.xalitoria.k2wasm") }
           }
           mavenCentral()
       }
   }
   ```

2. Apply `com.xalitoria.k2wasm` with an exact version and pick a build profile and target runtime.

   **File:** `build.gradle.kts`
   ```kotlin
   plugins {
       id("com.xalitoria.k2wasm") version "0.1.0"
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
   }
   ```

3. Build, shrink, inspect, and test your module:

   ```bash
   ./gradlew k2wasmBuild
   ```

> [!TIP]
> See [Installation](Installation#starter-project-layout) for the full folder layout and a working Kotlin file you can copy straight into a new project.

## Documentation

| Page | What It Covers |
|---|---|
| [Installation](Installation) | Requirements, installing from `maven.xali.host` (plus `includeBuild` and `publishToMavenLocal`), a complete starter project, `0.x.x` version pinning, and fast JVM tests. |
| [Configuration](Configuration) | Build profiles, target runtimes, custom specs, CLI flags (`-Pk2wasm.*`), full size benchmarks, how shrinking stays safe, and ZIP bundling. |
| [Safety and Testing](Safety-and-Testing) | `@WasmNoAlloc` and other annotations, `ScratchBuffer`, contracts, built-in Chasm smoke tests, mocks, symbol maps, and size diffs. |
| [Component Model and Extensions](Component-Model-and-Extensions) | Wrapping modules into WebAssembly Components (WIT / WASI Preview 2), custom Gradle DSL hooks, and using `k2wasm-core` without Gradle. |
| [Development and Troubleshooting](Development-and-Troubleshooting) | All 9 Gradle tasks, `0.x.x` versioning rules, ABI checks, the Kotlin upgrade checklist, and fixes for common errors. |

## See Also

- [README](https://github.com/Xalitoria/k2wasm/blob/main/README.md) — short project summary and size snapshot.
- [`samples/hello-reactor`](https://github.com/Xalitoria/k2wasm/tree/main/samples/hello-reactor) — tiny 164-byte pure-MVP example.
- [`samples/minekmp-interceptor`](https://github.com/Xalitoria/k2wasm/tree/main/samples/minekmp-interceptor) — fuller example with a 52-byte binary payload, outbound call checks, and `.mkmp` bundling.
- [CODE_STYLE.md](https://github.com/Xalitoria/k2wasm/blob/main/CODE_STYLE.md) — coding rules for contributors and agents.
- **GitHub:** [Xalitoria/k2wasm](https://github.com/Xalitoria/k2wasm) ([Issues](https://github.com/Xalitoria/k2wasm/issues), [License (MPL-2.0)](https://github.com/Xalitoria/k2wasm/blob/main/LICENSE))
