# Code Style & Design Guide

Engineering standard for `k2wasm` (Kotlin 2.5+, JVM 21+, Kotlin Multiplatform, and Gradle 9+). Written in plain language for both human contributors and coding agents.

## Contents

- [1. Core Quality Axes](#1-core-quality-axes)
- [2. Formatting & Layout](#2-formatting--layout)
- [3. Kotlin 2.5+ Style & Idioms](#3-kotlin-25-style--idioms)
- [4. Public API & Binary Compatibility](#4-public-api--binary-compatibility)
- [5. Defensive Parsing & Fail-Closed Design](#5-defensive-parsing--fail-closed-design)
- [6. Configuration & Extension Seams](#6-configuration--extension-seams)
- [7. Gradle Plugin & Build Hygiene](#7-gradle-plugin--build-hygiene)
- [8. Kotlin Multiplatform & Runtime Hygiene](#8-kotlin-multiplatform--runtime-hygiene)
- [9. Documentation, Comments & Diagnostics](#9-documentation-comments--diagnostics)
- [10. Testing & Inspection Hygiene](#10-testing--inspection-hygiene)
- [11. Change & Verification Workflow](#11-change--verification-workflow)

## 1. Core Quality Axes

Check every non-trivial change against four goals:

- **Intuitiveness:** Give users one clear way to do things. Keep override precedence uniform, error messages actionable, docs copy-paste-safe, and avoid silent no-ops (such as misspelled names or ignored options).
- **Robustness:** Fail closed by default. Check untrusted input sizes before allocating memory, validate rules early, classify errors with allowlists, and never swallow exceptions or leave half-written files behind.
- **Extensibility:** Expose small, clean hooks (`*Spec`, `*Rule`, `fun interface` / SAM callbacks, `CommandExecutor`) without leaking internal helpers or third-party types into the public ABI (binary interface).
- **Flexibility:** Build presets on top of open specs and lazy `Provider`s instead of rigid enums or eager evaluation. Keep defaults strict and overrides easy to combine.

---

## 2. Formatting & Layout

- Follow `kotlin.code.style=official` and `.editorconfig` (UTF-8, LF line endings, trailing newline, trim trailing whitespace except in Markdown).
- **Indentation:** 4 spaces for Kotlin and Gradle `.kts`; 2 spaces for YAML, JSON, and TOML.
- **Trailing commas:** Always use trailing commas on multi-line parameter lists, argument lists, and collection literals.
- **Imports:** Use explicit, sorted imports only — no wildcard (`.*`) imports. Import types instead of writing inline full package names (unless needed to resolve a real name collision). Remove unused imports right away.
- **Markdown tables:** Use compact `|---|---|` separators instead of wide space-padded columns when cells hold prose or long values.

---

## 3. Kotlin 2.5+ Style & Idioms

- **Destructuring:**
  - Use positional brackets `[a, b]` for `Pair`, `IndexedValue`, and `Map.Entry` when your variable names differ from `first`/`second`, `index`/`value`, or `key`/`value`.
  - Use `(propA, propB)` on `data class`es only when every name matches its property and **no `_` placeholder is needed** (short-form `(...)` with `_` triggers `DestructingShortFormNameMismatch` and is easy to break when fields move).
  - Keep `for (item in list)` when reading only a few fields from a large `data class` or looping over a third-party type.
  - Prefer `.values`, `.keys`, `it.key`, or `it.value` over `(_, v)` when you only need one side of a map entry.
- **`when` expressions:** Prefer `when (subject)` and `when (val x = ...)` with guard conditions (`pattern if cond ->`) over `when { x == ... && cond -> }`. Merge narrower branches already covered by a wider range with the same behavior.
- **Strings:**
  - Use multi-dollar interpolation (`$$"""..."""`) for multi-line embedded scripts or code containing literal `$` instead of `${'$'}`.
  - For short single-line strings like `"\$$id"`, keep `\$` when `"$$id"` would be harder to read at a glance.
- **Ranges & operators:** Use `x in 0..limit` and `x !in 0..limit` for primitive bounds checks (compiled without allocating an `IntRange` on JVM, Wasm, or Native), `+=` for updates, and `maxByOrNull` / `minByOrNull` instead of `sortedByDescending(...).firstOrNull()`.
- **Stdlib over boilerplate:**
  - Use `ByteArray.toHexString()` instead of hand-written hex loops.
  - Use `nullable?.let`, `isNullOrEmpty()`, and `Any?.hashCode()` (returns `0` for `null` on non-array types; still use `contentEquals` / `contentHashCode` for arrays).
  - Use `StringBuilder.appendRange(buf, 0, count)` when `startIndex == 0`.
- **Nullability & platform types:** Add explicit types to top-level and build-script `val`s initialized from Java or Gradle calls (for example, `val path: String = ...`).
- **Opt-ins & suppressions:**
  - Remove `@OptIn(...)` as soon as an API becomes stable or is no longer used.
  - Wrap repeated `@Incubating` calls behind one file-private helper with a single `@Suppress("UnstableApiUsage")` and a one-line comment explaining why.
- **Deduplication with restraint:** Extract a small local or `private` helper for exact duplicates or repeated non-trivial loops. Do **not** invent wrappers for flat, obvious boilerplate (such as Gradle `task.prop.set(ext.prop)` wiring).

---

## 4. Public API & Binary Compatibility

- Enable `explicitApi()` and Kotlin's built-in `abiValidation()` (via `KotlinProjectExtension`) on every published module. Commit and verify reference `.api` / `.klib.api` dumps.
- Default new declarations to `private` or `internal`. Never leave an empty `public companion object` — mark it `private` or `internal`.
- Apply `@PublishedApi` **strictly** to symbols referenced directly by `public inline fun` bodies.
- Never widen a module's public ABI just to share a trivial 5-line helper across modules; use the stdlib or a small internal helper instead.
- Hide constructors on resolved or derived `data class`es with `@ConsistentCopyVisibility` and `private constructor` so callers cannot bypass `resolve()` via `copy()`. Before `1.0`, consider private constructors or builders on any public `data class` likely to gain fields.
- Validate contradictory settings early in `init { require(...) { ... } }` with an actionable message naming the field and exact fix (for example, `"set supportsGc = false"`). Reject impossible combinations at construction time instead of logging downstream warnings. Note that Java `Serializable` deserialization bypasses `init`.
- Never expose `forbid*`, feature, or mode names that are not actually checked and enforced; validate names against one canonical registry.
- **Tests:** Omit redundant `: Unit` return types, redundant SAM constructors, and redundant package qualifiers.

---

## 5. Defensive Parsing & Fail-Closed Design

- Share one internal reader or scanner with explicit bounds (`0 <= position <= limit <= bytes.size`).
- **Prevent out-of-memory crashes before allocating:** Reject negative or overflowing lengths, confirm declared counts fit in `remaining * minElementBytes`, cap per-function and per-record totals plus nesting depth (for example, `128` for JSON), and pre-size buffers and lists with `minOf(count, remaining)`.
- **Overflow-safe bounds:** Compare with subtraction (`offset > capacity - length`) rather than addition (`offset + length > capacity`).
- **Isolate third-party failures:** Catch `RuntimeException`s from external decoders or validators at the module boundary and return structured error fields (with safe fallback data where helpful) instead of leaking raw exceptions.
- **Fail closed by default:** Decode errors, incomplete scans, and missing required metadata must fail by default. Expose opt-out flags only when justified and documented.
- **Allowlist error classification:** Classify traps, host errors, and failures via typed enums/reasons and exact allowlists — never loose substring checks. Check export kind, arity, and argument types *before* running a call so setup mistakes cannot pass `expectTrap`.
- **Validate custom transforms:** Immediately re-check framing and invariants after each user-supplied pass, and report the failing pass index and type.
- **Atomic, deterministic writes:** Write archives and files to a sibling temp file, delete it in `finally` if not moved, then rename it into place. Normalize paths, reject post-normalization collisions, fix timestamps, and sort entries so outputs and hashes are repeatable.

---

## 6. Configuration & Extension Seams

- **Single source of truth:** Resolve all settings through one `resolve()` function using one documented precedence order (for example, `CLI > custom spec DSL > enum preset DSL > default`). Never re-compute defaults separately in tasks or validators.
- **Lazy inspection:** Expose `effective*` `Provider`s for resolved values so callers can read them lazily without triggering early configuration.
- **Blank overrides & finalized properties:** Treat blank CLI/DSL strings as unset (`trimmedNonEmpty()`). Never call `.set(...)` or `.convention(...)` on a user-owned `Property` during evaluation if it may already be finalized; store derived values in a separate `internal val` property.
- **Path resolution:** Resolve relative `File` and executable paths against `layout.projectDirectory`, never the JVM working directory.
- **Testable side effects:** Put external process execution behind a `fun interface` (`CommandExecutor`) with bounded output capture and explicit timeouts.

---

## 7. Gradle Plugin & Build Hygiene

- Use `gradle/libs.versions.toml` for all plugin and library coordinates; remove unused entries.
- Set `group` and `description` on every custom registered task (including internal codegen tasks).
- Never name a `Property<Boolean>` on a Gradle task starting with `is*` (rejected by `validatePlugins`).
- Prefer `outputs.doNotCacheIf(...)` over `outputs.cacheIf(...)` so `@DisableCachingByDefault` stays intact when conditions do not trigger.
- For every `@Internal` hook or callback property (`ListProperty` / `MapProperty` of rules, passes, or lambdas):
  1. Pair it with an `@Input @Optional` count or key-set fingerprint so removing all hooks (`1 -> 0`) invalidates stale cached outputs.
  2. Attach `outputs.doNotCacheIf` and `outputs.upToDateWhen` checks that inspect `(it as MyTask)` only — **never** capture `Project`, `Plugin`, or `Extension` (this keeps the configuration cache working when hooks are empty).
  3. Call `notCompatibleWithConfigurationCache(...)` only when hooks are non-empty.
- Fingerprint external CLI tool versions and binaries with a Gradle `ValueSource` rather than spawning processes during configuration.
- Defer creating or adopting companion targets (such as KMP targets) until `afterEvaluate` so user-declared custom targets are adopted without creating stray defaults.
- With Kotlin 2.5 `abiValidation` on Gradle 9+, run `updateKotlinAbi` and `check` / `checkKotlinAbi` sequentially (`&&`) unless `mustRunAfter` is explicitly wired.

---

## 8. Kotlin Multiplatform & Runtime Hygiene

- On size-sensitive targets (such as `wasmWasi`), drop exception message strings via `internal expect fun throw...` so the runtime never pulls extra strings into the `.wasm` file, while keeping clear messages on JVM, Native, and JS.
- Guard scoped buffers and handles against use-after-release, and make multi-byte reads and writes atomic (check bounds and overflow before moving the cursor).
- Keep shared `commonTest` assertions portable across all enabled targets.

---

## 9. Documentation, Comments & Diagnostics

- Write short, clear KDoc on public APIs covering contract, defaults, precedence, and edge cases. Use single-line `/** ... */` when one sentence is enough.
- Write inline comments for *why* (invariants, protocol rules, intentional trade-offs), never *what*.
- Keep `README.md` snippets copy-paste-safe for default output modes, and update docs whenever defaults, precedence, or diagnostics change.
- Include the offending name, actual value, expected value or format, and a fix hint in user-facing error messages.

---

## 10. Testing & Inspection Hygiene

- Test happy paths, boundary and overflow inputs, malformed binaries and payloads, contradictory settings, unused mocks or typos, and Gradle `0 -> 1 -> 1 -> 0` `--build-cache` + configuration-cache transitions.
- Include deterministic seeded mutation fuzz tests for binary parsers and verifiers, checking that every seed parses cleanly before mutation.
- Pin cross-module FQN string constants (for example, compiler plugin -> runtime annotations) in a test referencing the real declarations.
- **Static checks & bytecode inspection:**
  - Verify plugin metadata, ABI dumps, and unit/functional tests with `./gradlew check` (and inspect generated bytecode signatures with `javap` when verifying binary compatibility or JVM interop).
  - Fix real IntelliJ IDEA warnings (`UnusedSymbol`, `UnnecessaryOptInAnnotation`, `RedundantUnitReturnType`, `RedundantSamConstructor`, `RemoveRedundantQualifierName`, `HasPlatformType`, `TaskMissingDescription`, `DestructingShortFormNameMismatch` [exact IntelliJ ID], exact `DuplicatedCode`). Always review batch quick-fixes:
    - Do not blindly destructure loops with `_` placeholders (it trades a weak warning for a name-mismatch warning).
    - Do not let auto-import introduce wildcard `.*` imports.
    - Known false positives safe to leave alone: K2 offline `unused` warnings on `expect` declaration parameters (and related KMP `UnnecessaryModuleDependencyInspection`), `AssignedValueIsNeverRead` for writes before `throw` inside `assertFailsWith`, and `SameReturnValue` / `SameParameterValue` on intentional wildcards or multi-target `expect` helpers.

---

## 11. Change & Verification Workflow

- Make the smallest clean change that solves the root cause; avoid unrelated refactors or speculative features.
- Run the relevant verification after your **final** edit (`check`, `checkKotlinAbi`, tests, and samples when impacted). Never claim a check passed if you edited afterward or skipped a target — report the exact scope you ran.
- Split commits logically by module or area using Conventional Commits (`feat(scope):`, `fix(scope):`, `refactor(scope):`, `chore(scope):`, `docs:`).
- Do not rewrite existing commits, create or move bookmarks or branches, or push unless explicitly asked.

### Quick Pre-Finish Checklist

- [ ] No unintended public API changes, empty `public companion object`s, or extra `@PublishedApi` annotations (`checkKotlinAbi` green).
- [ ] Contradictory configs fail fast in `init` with actionable messages; errors and incomplete scans fail closed.
- [ ] No `_` placeholders in `(...)` destructuring; `[...]` used for `Pair`/`IndexedValue`/`Map.Entry`; no wildcard imports; no unused `@OptIn`.
- [ ] Any new `@Internal` Gradle hook has an `@Input` fingerprint + `doNotCacheIf` + `upToDateWhen` (no captured `Project`/`Extension`) + conditional `notCompatibleWithConfigurationCache`.
- [ ] Untrusted lengths, counts, and depths are bounded before allocation; file writes are atomic and deterministic.
- [ ] Docs, KDoc, and `README.md` match actual defaults and behavior; tests cover new edge cases; final verification ran clean.
