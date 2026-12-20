# Installation

This page shows how to add `k2wasm` to a new or existing Kotlin project.

## Prerequisites

- **Gradle `9.9.4`** through the repository's wrapper (`./gradlew` on Linux/macOS, `gradlew.bat` on Windows).
- **Java `25`** to run the Gradle daemon (Gradle can download it for you if you enable Foojay). The jars `k2wasm` produces target **Java 21**.
- **Kotlin `2.5.0`** (`k2wasm-compiler-plugin` hooks into Kotlin 2.5.0 directly, so versions must match).
- **`wasm-tools` (optional):** only needed for [Component Model](Component-Model-and-Extensions) builds. Install it with `cargo install wasm-tools`.

You do **not** need to install `wasm-opt` (Binaryen) or Wasmtime yourself — Kotlin/Wasm downloads both automatically.

> [!NOTE]
> `k2wasm` automatically opts `wasmWasiMain` and `wasmWasiTest` into `kotlin.wasm.ExperimentalWasmInterop` and adds `k2wasm-runtime` for you. You can turn either off with `autoOptInWasmInterop = false` or `addRuntimeDependency = false`.

## Adding `k2wasm` to Your Project

Because `k2wasm` is still on `0.1.0`, it is not hosted on a public Maven repository yet. Pick one of two ways to load it:

### Option A: Composite Build (`includeBuild`)

Best if you have the `k2wasm` folder cloned right next to your project. Gradle compiles `k2wasm` automatically whenever you build your project.

**File:** `settings.gradle.kts`
```kotlin
pluginManagement {
    includeBuild("../k2wasm")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    @Suppress("UnstableApiUsage")
    repositories {
        mavenCentral()
    }
}

includeBuild("../k2wasm")

rootProject.name = "my-plugin"
```

### Option B: Local Maven Cache (`publishToMavenLocal`)

Best if you want your project to stay completely separate from the `k2wasm` checkout.

1. First, install `k2wasm` into your computer's local `~/.m2` folder (nothing is uploaded online):

   ```bash
   cd k2wasm
   ./gradlew publishToMavenLocal
   ```

2. Then tell your project to look in `mavenLocal()` **only** for `com.xalitoria.k2wasm` (so Gradle stays fast and never pulls unrelated local libraries), and pin the exact version `0.1.0`:

   **File:** `settings.gradle.kts`
   ```kotlin
   pluginManagement {
       repositories {
           mavenLocal { content { includeGroup("com.xalitoria.k2wasm") } }
           gradlePluginPortal()
           mavenCentral()
       }
   }

   dependencyResolutionManagement {
       @Suppress("UnstableApiUsage")
       repositories {
           mavenLocal { content { includeGroup("com.xalitoria.k2wasm") } }
           mavenCentral()
       }
   }

   rootProject.name = "my-plugin"
   ```

   **File:** `build.gradle.kts`
   ```kotlin
   plugins {
       id("com.xalitoria.k2wasm") version "0.1.0"
   }
   ```

> [!WARNING]
> **Always pin exact versions on `0.x.x`:** Never write `+` or `latest` as a version. Because `k2wasm` is in `0.x.x`, updates can rename settings or break APIs, and dynamic versions also break Gradle's configuration cache.

## Starter Project Layout

A minimal `k2wasm` project only needs four files:

```text
my-plugin/
├── gradle.properties
├── settings.gradle.kts
├── build.gradle.kts
└── src/
    └── wasmWasiMain/
        └── kotlin/
            └── HelloReactor.kt
```

1. **File:** `gradle.properties`
   ```properties
   kotlin.code.style=official
   kotlin.mpp.stability.nowarn=true
   org.gradle.configuration-cache=true
   org.gradle.parallel=true
   ```

2. **File:** `settings.gradle.kts` — copy Option A or Option B from above.

3. **File:** `build.gradle.kts`
   ```kotlin
   plugins {
       id("com.xalitoria.k2wasm")
   }

   version = "0.1.0"

   k2wasm {
       moduleName = "hello-reactor"
       profile("tiny")
       runtimeTarget("chasm")
       strictReactor()

       contract {
           allowImports("env", "host_version", "log_i32")
           requireDocumentedCapabilities = true
           requireExport("on_enable", signature = "() -> i32")
           requireExport("add_values", signature = "(i32, i32) -> i32")
       }

       verify {
           mockI32("env.host_version", 778)
           smokeCall("on_enable", expectedI32 = 778)
           smokeCall("add_values", args = listOf(19, 23), expectedI32 = 42)
           smokeCall("add_values", args = listOf(-2_000_000, 1), expectTrap = true)
       }
   }
   ```

4. Copy the starter file (matching [`samples/hello-reactor`](https://github.com/Xalitoria/k2wasm/blob/main/samples/hello-reactor/src/wasmWasiMain/kotlin/HelloReactor.kt)):

   **File:** `src/wasmWasiMain/kotlin/HelloReactor.kt`
   ```kotlin
   package sample.hello

   import com.xalitoria.k2wasm.runtime.WasmCapability
   import com.xalitoria.k2wasm.runtime.WasmFuelBudget
   import com.xalitoria.k2wasm.runtime.WasmNoAlloc
   import kotlin.wasm.WasmExport
   import kotlin.wasm.WasmImport

   @WasmCapability("host-info")
   @WasmImport("env", "host_version")
   external fun hostVersion(): Int

   @WasmCapability("log")
   @WasmImport("env", "log_i32")
   external fun logI32(code: Int)

   @WasmNoAlloc("Simple startup hook")
   @WasmFuelBudget(1_000)
   @WasmExport("on_enable")
   fun onEnable(): Int {
       val version = hostVersion()
       logI32(version)
       return version
   }

   @WasmExport("add_values")
   fun addValues(left: Int, right: Int): Int {
       require(left >= -1_000_000 && right >= -1_000_000) {
           "Inputs $left and $right are out of range for addValues"
       }
       return left + right
   }
   ```

5. Build and test:

   ```bash
   ./gradlew k2wasmBuild
   ```

   Your finished `.wasm` file, its `.sha256` checksum, and reports are written to `build/k2wasm/`.

## Fast Unit Tests on the JVM

Running tests inside Wasmtime works out of the box, but for pure logic in `commonTest`, running on the JVM is much faster. Add one line inside `k2wasm { ... }` to register a JUnit 5 `jvm()` target:

**File:** `build.gradle.kts`
```kotlin
k2wasm {
    enableJvmTests()
}
```

Then run:

```bash
./gradlew jvmTest
```

`ScratchBuffer` automatically uses a plain `ByteArray` on the JVM, `wasmJs`, and Kotlin/Native, so the exact same serialization tests can run on every platform.

## See Also

- Pick profiles, targets, and CLI overrides in [Configuration](Configuration).
- Set up contracts, mocks, and `@WasmNoAlloc` in [Safety and Testing](Safety-and-Testing).
- Fix common setup errors in [Development and Troubleshooting](Development-and-Troubleshooting#troubleshooting).
