# Development and Troubleshooting

This page lists all Gradle tasks, explains `k2wasm`'s `0.x.x` versioning rules, shows how to work on `k2wasm` itself, and covers fixes for common errors.

## Gradle Tasks

All 9 tasks are registered eagerly under the `k2wasm` group so `tasks.named("k2wasm*")` always works inside build scripts:

| Task | What It Does |
|---|---|
| `k2wasmBuild` | Runs the full pipeline: build, optimize, verify, report, and (if enabled) pack. |
| `k2wasmGenerateWitBindings` | Generates Kotlin/Wasm Canonical ABI bindings from the configured WIT world. |
| `k2wasmOptimize` | Produces the cleaned, stripped, deterministic `.wasm` binary (and `.sha256`). |
| `k2wasmComponentize` | Wraps the optimized core `.wasm` module into a WebAssembly Component using `wasm-tools`. |
| `k2wasmReport` | Prints size, section, import/export, and largest-function breakdowns, plus writes JSON and `<module>-abi.json`. |
| `k2wasmVerify` | Checks the compiled `.wasm` against your contract rules and runs Chasm 2.5.0 smoke tests. |
| `k2wasmPack` | Packages the verified `.wasm` (or component) and extra files into a deterministic ZIP archive. |
| `k2wasmSaveBaseline` | Saves the latest `k2wasmReport` JSON as the baseline snapshot for `k2wasmDiff`. |
| `k2wasmDiff` | Compares the current build size and ABI against the saved baseline report. |

## Versioning (`0.x.x` Convention)

`k2wasm` follows Xalitoria's Semantic Versioning convention:

- **Before `1.0.0` (`0.x.x`):** The project is in active early development (currently `0.1.0`).
  - **Minor bump** (`0.1.0` -> `0.2.0`): new features **or** breaking changes (renamed DSL options, changed task inputs, updated public APIs, or changed generated file formats). No backward compatibility shims are kept during `0.x.x`.
  - **Patch bump** (`0.1.0` -> `0.1.1`): bug fixes only.
- **At `1.0.0` and above:** Updates within the same major version stay backward compatible; a **major** bump is reserved for a rewrite or breaking release.
- **Pin exact versions:** Always write an exact version like `"0.1.0"` in `build.gradle.kts` — never `+` or `latest`.

## Developing `k2wasm`

```bash
# Run unit tests, Wasmtime runtime tests, GradleRunner functional tests, plugin checks, and checkKotlinAbi
./gradlew check

# Refresh the committed .api / .klib.api dumps after an intentional public API change
./gradlew updateKotlinAbi

# Build, verify (Chasm 2.5.0), report, and pack both sample projects
./gradlew checkSamples

# Run everything (all module checks + both samples)
./gradlew checkAll

# Install all four modules into your local ~/.m2 cache
./gradlew publishToMavenLocal

# Check that the current release version is not already on https://maven.xali.host/releases
./gradlew checkNotPublished

# Publish all four modules (15 Maven coordinates, including all 10 KMP runtime targets) to maven.xali.host
./gradlew publish
```

> [!IMPORTANT]
> Run `updateKotlinAbi` and `check` as **two separate commands** (`./gradlew updateKotlinAbi && ./gradlew check`), not in a single `./gradlew updateKotlinAbi check` call. Otherwise Gradle can run `checkKotlinAbi` before `updateKotlinAbi` finishes updating the dump files.

Every published module enables Kotlin's `explicitApi()` and built-in `abiValidation()`. That means public classes and functions must explicitly write `public`, and any intentional change to the public binary API updates the matching `.api` (or `.klib.api`) file.

### Publishing to `maven.xali.host`

`build.gradle.kts` configures the `xali` Maven publication repository for all four subprojects (`k2wasm-runtime`, `k2wasm-core`, `k2wasm-compiler-plugin`, and `k2wasm-gradle-plugin` plus its `com.xalitoria.k2wasm.gradle.plugin` marker), with sources jars, deterministic archives, `META-INF/LICENSE`, and full POM metadata:

- **Target repository:** versions ending in `-SNAPSHOT` publish to `https://maven.xali.host/snapshots`; all other versions publish to `https://maven.xali.host/releases`.
- **Credentials:** read from environment variables first, falling back to Gradle properties:

| Role | Environment Variable | Gradle Property |
|---|---|---|
| Username | `MAVEN_USER` | `maven.user` |
| Password / Token | `MAVEN_TOKEN` | `maven.token` |

- **Overwrite protection (`checkNotPublished`):** before uploading a non-`-SNAPSHOT` version to `xali`, Gradle checks every publication coordinate (`group:artifact:version`) with an uncached HTTP `HEAD` request against `https://maven.xali.host/releases`. All four subprojects complete their check before any module uploads. If any artifact already exists (HTTP `200`) or the check cannot confirm HTTP `404`, the build fails. Pass `-Pxali.overwrite=true` only when you intentionally want to replace an unpublished/unconsumed upload.
- **Version override (snapshots):** pass `-Pk2wasm.version=0.1.0-SNAPSHOT` to publish a snapshot build without editing `build.gradle.kts`.
- **Local-only release flow:** publishing is run locally (`./gradlew checkAll && ./gradlew publish`) so Maven credentials stay on your machine and are never stored in GitHub Actions. All 10 Kotlin Multiplatform `k2wasm-runtime` targets cross-compile and publish from Linux in one command.

### For `k2wasm` Contributors: Kotlin Upgrade Checklist

*(Normal plugin users can skip this section.)* When bumping `kotlin` in `gradle/libs.versions.toml` (currently `2.5.0`), contributors working on `k2wasm` itself should re-check these lockstep APIs and flags:

- `compiler-plugin`: `@OptIn(ExperimentalCompilerApi::class, MessageCollectorAccess::class, UnsafeDuringIrConstructionAPI::class)` K2 IR lowering in `K2WasmIrTransformer` and `PreconditionRewriter`.
- `runtime`: `@OptIn(ComponentModelInternalApi::class)` call to `kotlin.wasm.unsafe.componentModelRealloc` inside `allocateScratchBuffer` (confirm it still uses the singleton allocator with 8-byte alignment and non-zero addresses).
- `core`: unstable `-Xwasm-*` link flags in `BinaryenPipeline.kotlinLinkCompilerArgs`, plus Kotlin/Wasm's `cabi_realloc` and dead string-table loader shapes.
- `build.gradle.kts`: `@OptIn(ExperimentalAbiValidation::class)` `abiValidation()` setup and reference dumps (`./gradlew updateKotlinAbi`).

## Troubleshooting

### `wasm-tools` Not Found

**Why this happens:** `k2wasmComponentize` calls the external `wasm-tools` CLI, which is not downloaded automatically.

**How to fix it:** Install it with `cargo install wasm-tools` so it is on your `PATH`, or pass its exact path with `-Pk2wasm.wasmTools=/path/to/wasm-tools` (or `component { wasmToolsExecutable = "..." }`).

### `INCOMPLETE_FEATURE_SCAN` Fails the Build

**Why this happens:** When `contract.forbiddenFeatures` is not empty and `k2wasm` encounters an unrecognized WebAssembly opcode, it fails closed so a forbidden feature cannot hide behind it.

**How to fix it:** Check whether your build turned on a brand-new WebAssembly proposal (or custom `wasm-opt` flag). If you are intentionally targeting an experimental opcode not yet decoded by `k2wasm`, downgrade the error to a warning with `contract { allowIncompleteFeatureScan = true }`.

### `IllegalArgumentException` When Editing `customTargetSpec`

**Why this happens:** WasmGC requires both `reference-types` and `function-references`. Setting `supportsGc = true` with either `supportsReferenceTypes = false` or `supportsFunctionReferences = false` is rejected immediately when creating the spec.

**How to fix it:** Set `supportsGc = false` too when turning those off:

```kotlin
WasmRuntimeTarget.WASMTIME.toSpec().copy(
    cliName = "custom-host",
    supportsGc = false,
    supportsFunctionReferences = false,
)
```

### `wasmWasiMain` Not Found in `kotlin { sourceSets { ... } }`

**Why this happens:** `k2wasm` waits until after your build script finishes configuring before creating the default `"wasmWasi"` target so it can adopt custom names like `wasmWasi("server")` without leaving a stray target behind.

**How to fix it:** Declare `wasmWasi()` explicitly before referencing `wasmWasiMain` / `wasmWasiTest`, or configure them lazily with `sourceSets.matching { it.name == "wasmWasiMain" }.configureEach { ... }`.

### Warnings About Unused Mocks

**Why this happens:** Switching to `tiny` or `ultra-tiny` often deletes unused host imports (dead-code elimination). By default, `verify.failOnUnusedMocks` is `false`, so `k2wasm` warns instead of breaking your build.

**How to fix it:** If the warning is a typo in an import name, fix the name. Set `verify { failOnUnusedMocks = true }` if you want unused or misspelled mocks to fail the build instead.

### `debug` Profile Skips `wasm-opt` and `emitSymbolMap`

**Why this happens:** The `debug` profile skips Binaryen so local rebuilds stay fast, which means `extraBinaryenArgs`, `customBinaryenArgs`, and `emitSymbolMap = true` do not run in `debug`.

**How to fix it:** Pass a non-debug profile such as `-Pk2wasm.profile=balanced` or `-Pk2wasm.profile=tiny` when inspecting symbol maps or testing Binaryen flags.

### Chasm Warnings for `stack-switching`, `threads`, or `memory64`

**Why this happens:** Chasm 2.5.0 does not execute `stack-switching`, and rejects `threads` and `memory64` modules.

**How to fix it:** Keep those features off if you test with Chasm, or disable Chasm execution for that module with `verify { runChasm = false }` and test it against your target host runtime instead.

### Unexpected `FreeListAllocator` Bloat in `tiny`

**Why this happens:** Using objects, strings, `cabi_realloc` (Component Model), or `allocateScratchBuffer` pulls in Kotlin's `FreeListAllocator` and `random_get`. Note also that Kotlin/Wasm initializes top-level `val` properties lazily on the first export call into that file (not inside `_initialize()`), which adds a small one-time fuel cost (~100 fuel) on that first call.

**How to fix it:** Run `./gradlew k2wasmReport -Pk2wasm.symbolMap=true` to see which Kotlin function kept the allocator alive. For small temporary buffers inside pure-scalar functions, keep `dropComponentModelExports = true` (the default) and avoid strings or heap objects.

### Current Known Limits (`0.1.0`)

- **Compiler plugin:** Checks run during compilation (IR-only), so IDE squiggles are not shown live while typing; `@WasmNoAlloc` is intra-procedural; `@WasmCapability` scanning covers only the current module.
- **Single WASI target:** `com.xalitoria.k2wasm` manages one `wasmWasi` target per Gradle project. (You can still keep `wasmJs` or other KMP targets in the same project.)
- **Windows Component Model tests:** The functional and plugin tests for `k2wasmComponentize` use a small mock bash script and are skipped on Windows; run them on Linux/macOS or test directly against a real `wasm-tools` binary.
- **Apple KMP runtime targets:** Kotlin 2.5.0 cross-compiles and publishes `macosArm64` and `ios*` `.klib` artifacts of `k2wasm-runtime` on Linux, while linking and running Apple tests (`macosArm64Test`) requires macOS (Gradle skips unsupported host test tasks via `kotlin.native.ignoreDisabledTargets=true`).

## See Also

- Return to [Overview](Home).
- Check [Installation](Installation) for prerequisites and `publishToMavenLocal`.
- Review [CODE_STYLE.md](https://github.com/Xalitoria/k2wasm/blob/main/CODE_STYLE.md) before opening a pull request.
