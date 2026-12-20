# Safety and Testing

One of the main goals of `k2wasm` is catching mistakes **during the build**, not after you drop a `.wasm` file into a live app or server.

## Compiler Checks (`ir { ... }`)

The compiler plugin runs while Kotlin compiles your `wasmWasi` code. By default it checks only your **main** code (`applyToTests = false`), so test helpers never trip your strict production rules.

**File:** `build.gradle.kts`
```kotlin
k2wasm {
    ir {
        noAllocMode = "error" // off | warn (default) | error
        forbidApi("kotlin.text.Regex")
        noAllocForbidApi("com.example.heavy.makeBuffer")
    }
}
```

What the plugin checks:

- **No-allocation zones (`@WasmNoAlloc`):** Inside a function, getter, setter, or class marked `@WasmNoAlloc`, the plugin flags code that creates new memory objects — like non-value-class constructors, string `+`, arrays, non-inlined lambdas, callable references, calls marked `@WasmAllocates`, common allocating stdlib helpers (`listOf`, `buildString`, `println`, `encodeToByteArray`, etc.), and `noAllocForbidApi` prefixes.
  - Lazy message lambdas passed to `require`, `check`, `requireNotNull`, and `checkNotNull` are allowed so checks work the same in `debug` and `tiny`.
  - `@WasmNoAlloc` is **intra-procedural** (it only checks the body of the function itself, not inside other helper functions you call unless those helpers are marked `@WasmAllocates` or listed in `noAllocForbidApi`).
- **Banned APIs (`forbidApi`):** Blocks calls, constructors, property accessors, and callable references matching a prefix. Matches on dot boundaries (so `com.example.Foo` does not accidentally match `com.example.FooBar`).
- **Duplicate `@WasmExport` names:** Fails compilation if two functions export the same WebAssembly name (including overloads and across files during incremental builds).
- **Misplaced annotations:** Warns if `@WasmCapability` is put on something other than a `@WasmImport`, or `@WasmFuelBudget` on something other than a `@WasmExport`.

## Runtime Annotations and Scratch Buffers

The `k2wasm-runtime` library gives you four annotations and a fast buffer API for reading and writing raw bytes:

| Helper / Annotation | What It Is For |
|---|---|
| `@WasmNoAlloc("reason")` | Marks hot code that should not allocate memory. |
| `@WasmAllocates("reason")` | Marks your own helper as allocating so `@WasmNoAlloc` flags calls to it. |
| `@WasmCapability("name")` | Documents what permission a `@WasmImport` needs (repeatable). |
| `@WasmFuelBudget(1_000)` | Sets a maximum instruction count for a `@WasmExport` (must be `> 0`). |
| `withScratchBuffer(size) { buf -> ... }` | Borrows a temporary **linear-memory** byte buffer (shared with the host) and releases it when the block ends (checks against use-after-release). |
| `allocateScratchBuffer(size)` | Reserves one persistent **linear-memory** byte buffer via `componentModelRealloc` for the lifetime of the loaded `.wasm` instance (not freed until unload — do not share across overlapping calls; pulls in Kotlin's `FreeListAllocator`). |
| `ScratchCursor` / `withCursor` | Reads and writes little-endian and big-endian numbers plus compact variable-length numbers (unsigned 32-bit LEB128) without creating extra objects. (`readUtf8` allocates a `String`, so it is flagged inside `@WasmNoAlloc`.) |

## Contracts (`contract { ... }`)

A **contract** is a checklist of rules your finished `.wasm` file must obey.

**File:** `build.gradle.kts`
```kotlin
k2wasm {
    contract {
        allowSafeWasiPreview1() // Pins the 18 safe WASI Preview 1 signatures (out of ~45 total WASI Preview 1 functions)
        allowImports(
            "env",
            mapOf(
                "host_version" to "() -> i32",
                "log_i32" to "(i32) -> ()",
            ),
        )
        requireDocumentedCapabilities = true
        requireExport("on_enable", signature = "() -> i32")
        maxRawBytes = 32 * 1024
        maxCompressedBytes = 12 * 1024
    }
}
```

You can also use `allowImport(module, name, signature)` and `expectImportSignature(...)` to lock down exact function parameter and return types.

### Important Safety Defaults

- **Capability auditing (`requireDocumentedCapabilities`):** Rejects any non-WASI import that is missing a `@WasmCapability(...)` annotation. This requires `ir.enabled = true`. Only imports declared in the **current** module are scanned (not transitive dependency `.klib` libraries).
- **Fail-closed feature scanning (`INCOMPLETE_FEATURE_SCAN`):** Whenever `contract.forbiddenFeatures` is not empty, if `k2wasm` sees an unrecognized opcode it cannot finish scanning, it treats that as an **error** so a forbidden feature cannot slip through unnoticed. Set `contract.allowIncompleteFeatureScan = true` to downgrade it to a warning.
- **Friendly `debug` mode:** Running `./gradlew k2wasmBuild -Pk2wasm.profile=debug` automatically relaxes `forbidCustomSections`, size budgets, fuel budgets, and extra safe WASI imports (and logs every check it relaxed). Required exports, import/export signatures, `forbidStartSection`, and forbidden features stay enforced. Set `contract.strictInDebug = true` to keep every rule strict in `debug`.
- **Single source of truth for export names:** `verify.memoryExportName` (default `"memory"`) and `verify.initializeExportName` (default `"_initialize"`) are shared by both Chasm verification and `contract.requireMemoryExport` / `contract.requireReactorInitialize`.

## Built-In Smoke Tests with Chasm (`verify { ... }`)

`k2wasmVerify` loads your finished `.wasm` file inside **Chasm 2.5.0** and calls your exported functions directly during the Gradle build — no external host app needed.

**File:** `build.gradle.kts`
```kotlin
k2wasm {
    verify {
        mockI32("env.host_version", 778)
        mockBytesHex("env.read_packet", "01 02 03 04")

        smokeCall("on_enable", expectedI32 = 778)
        smokeCall("add_values", args = listOf(19, 23), expectedI32 = 42)
        smokeCall("add_values", args = listOf(-2_000_000, 1), expectTrap = true)

        smokeCall("on_player_move", args = listOf(42), expectedI32 = 2) {
            expectNoCall("env.unused_fn")
            expectCall("env.log_i32", args = listOf(i32(42)), count = 1)
            expectCall("env.send_ping", args = listOf(i32(42), anyArg()), count = 1)
        }
    }
}
```

Key options:

- **Mocks:** `mockI32`, `mockI64`, `mockBytes`, and `mockBytesHex` (sequential payloads are written into guest linear memory on each call).
- **Calls:** `smokeCall` and `smokeCallTyped` (supports `i32`, `i64`, `f32`, `f64`).
- **Outbound call assertions:** Use `expectCall`, `expectCallHex`, and `expectNoCall` inside a single `smokeCall { ... }` block or across the whole run. Use `anyArg()` (or `null`) as a wildcard for any argument slot.
- **Expected traps (`expectTrap = true`):** Proves that invalid inputs actually fail. It accepts both real WebAssembly traps (used in `tiny`/`ultra-tiny`) and uncaught WebAssembly exceptions (used in `debug`/`balanced`/`fast`), so the same test passes across all 5 profiles. It still **fails** on fuel exhaustion, host failures, `proc_exit`, `GuestHeapOutOfMemory`, and wrong argument counts/types.
- **Fuel budgets (`enforceFuelBudgets = true`):** Checks `@WasmFuelBudget` on matching `smokeCall` / `smokeCallTyped` runs (and startup for `_initialize`). Exports without a matching smoke call are listed in `abi.json` with their `fuelBudget`, but are not run automatically.
- **Unused mocks (`failOnUnusedMocks = false`):** By default, a mock, memory capture, or `expectCall` whose import was removed by dead-code elimination prints a **warning** instead of failing the build (since imports can disappear between `debug` and `tiny`). Set `failOnUnusedMocks = true` if you want typos or unused entries to fail the build.

## Size Reports, Symbol Maps, and Diffs

- **Reports (`k2wasmReport`):** Prints total size, sections, imports/exports, the largest functions, and helpful bloat hints (like an unexpected `FreeListAllocator` string pool, `random_get`, or unused capabilities). It also writes a deterministic `<module>-abi.json` file (which you can pack into your ZIP with `bundle.includeAbiDescriptor = true`).
- **Readable function names (`symbolMap`):** Pass `-Pk2wasm.symbolMap=true` (or set `emitSymbolMap = true`) to see real Kotlin function names in `k2wasmReport`. The final `.wasm` file stays **bit-for-bit identical** (same SHA-256). Without a symbol map, exported functions still display as `export:<name>`.
- **Size regression diffs:** Save a snapshot before a refactor and compare after:

  ```bash
  ./gradlew k2wasmSaveBaseline
  ./gradlew k2wasmDiff
  ```

  You can set optional regression limits with `maxRawRegressionBytes` and `maxCompressedRegressionBytes`, or point at another file with `-Pk2wasm.baseline=path/to/baseline.json`.

## See Also

- Tune profiles and runtime targets in [Configuration](Configuration).
- Wrap components or write custom contract rules in [Component Model and Extensions](Component-Model-and-Extensions).
