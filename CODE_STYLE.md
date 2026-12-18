# Code Style & Design Guide

Engineering standard for Kotlin (2.5+), JVM (21+), Kotlin Multiplatform, and Gradle (9+) projects. Intended for human contributors and coding agents alike.

## 1. Core Quality Axes

Evaluate every non-trivial change against four dimensions:

- **Intuitiveness:** One obvious way to do things. Uniform precedence, actionable error messages, copy-paste-safe docs, and zero silent no-ops (e.g., misspelled names or unreachable options).
- **Robustness:** Fail closed by default. Bound every untrusted input before allocating, validate invariants eagerly, classify errors with allowlists, and never swallow exceptions or corrupt outputs.
- **Extensibility:** Expose clean, minimal seams (`*Spec`, `*Rule`, `fun interface` / SAM hooks, `CommandExecutor`) without leaking internal helpers or third-party types into the public ABI.
- **Flexibility:** Prefer presets built on top of open specs and lazy `Provider`s over hard-coded enums or eager evaluation. Keep defaults strict/ergonomic and overrides composable.

---

## 2. Formatting & Layout

- Follow `kotlin.code.style=official` and `.editorconfig` (UTF-8, LF, final newline, trim trailing whitespace except Markdown).
- **Indentation:** 4 spaces for Kotlin/Gradle; 2 spaces for YAML, JSON, and TOML.
- **Trailing commas:** Always use trailing commas on multi-line parameter lists, argument lists, and collection literals.
- **Imports:** Explicit, sorted imports only — no wildcard (`.*`) imports. Import types rather than writing inline FQNs (except to resolve an actual name collision). Remove unused imports immediately.
- **Markdown tables:** Use compact `|---|---|` separators rather than wide space-padded columns when cells hold prose or long values.

---

## 3. Kotlin 2.5+ Style & Idioms

- **Destructuring:**
  - Use explicit positional brackets `[a, b]` for `Pair`, `IndexedValue`, and `Map.Entry` when variable names differ from `first`/`second`, `index`/`value`, or `key`/`value`.
  - Use `(propA, propB)` on `data class`es only when every name matches its property and **no `_` placeholder is needed** (short-form `(...)` with `_` triggers `DestructingShortFormNameMismatch` and adds positional fragility).
  - Keep `for (item in list)` when reading only a subset of fields from a wide `data class` or when iterating over an external library type.
  - Prefer `.values`, `.keys`, `it.key`, or `it.value` over `(_, v)` when only one side of an entry is needed.
- **`when` expressions:** Prefer `when (subject)` and `when (val x = ...)` with guard conditions (`pattern if cond ->`) over `when { x == ... && cond -> }`. Collapse narrower branches already subsumed by a wider range with identical behavior.
- **Strings:**
  - Use multi-dollar interpolation (`$$"""..."""`) for multi-line embedded scripts/code containing literal `$` instead of `${'$'}`.
  - For short single-line strings like `"\$$id"`, keep the explicit `\$` escape when unescaping (`"$$id"`) would be harder to scan.
- **Ranges & operators:** Use `x in 0..limit` / `x !in 0..limit` for primitive bounds checks (compiled without `IntRange` allocation on JVM/Wasm/Native), `+=` for updates, and `maxByOrNull` / `minByOrNull` over `sortedByDescending(...).firstOrNull()`.
- **Stdlib over boilerplate:**
  - Use `ByteArray.toHexString()` instead of hand-rolled hex loops.
  - Use `nullable?.let` / `isNullOrEmpty()` / `Any?.hashCode()` (returns `0` for `null` on non-array types; still use `contentEquals` / `contentHashCode` for arrays).
  - Use `StringBuilder.appendRange(buf, 0, count)` when `startIndex == 0`.
- **Nullability & platform types:** Give explicit types to top-level/build-script `val`s initialized from Java or Gradle platform calls (e.g., `val path: String = ...`).
- **Opt-ins & suppressions:**
  - Remove `@OptIn(...)` as soon as the API stabilizes or is no longer referenced.
  - Isolate repeated `@Incubating` calls behind one file-private helper with a single `@Suppress("UnstableApiUsage")` and a one-line comment explaining why.
- **Deduplication with restraint:** Extract a tiny local or `private` helper for exact duplicates or repeated non-trivial loops. Do **not** invent abstractions for flat, obvious boilerplate (such as Gradle `task.prop.set(ext.prop)` wiring).

---

## 4. Public API & Binary Compatibility

- Enable `explicitApi()` and Kotlin's built-in `abiValidation()` (via `KotlinProjectExtension`) on every published module. Commit and verify reference `.api` / `.klib.api` dumps.
- Default new declarations to `private` or `internal`. Never leave empty `public companion object`s — mark them `private` or `internal`.
- Apply `@PublishedApi` **strictly** to symbols referenced directly by `public inline fun` bodies.
- Never widen a module's public ABI solely to share a trivial 5-line helper across modules; prefer the stdlib or a small internal helper.
- Hide constructors on resolved/derived `data class`es with `@ConsistentCopyVisibility` and `private constructor` so callers cannot bypass `resolve()` via `copy()`. (Before `1.0`, consider private constructors or builders on any public `data class` likely to gain fields.)
- Validate contradictory invariants eagerly in `init { require(...) { ... } }` with an actionable message naming the field and the exact fix (e.g., `"set supportsGc = false"`). Do not defer contradictions to runtime warnings when construction-time rejection is sound. Note that Java `Serializable` deserialization bypasses `init`.
- Never expose `forbid*`, feature, or mode names that are not actually detected and enforced; validate names against a single canonical registry.
- **Tests:** Omit redundant `: Unit` return types, redundant SAM constructors, and redundant package qualifiers.

---

## 5. Defensive Parsing & Fail-Closed Design

- Share one internal reader/scanner with explicit bounds (`0 <= position <= limit <= bytes.size`).
- **Prevent OOM before allocating:** Reject negative or overflowing lengths, verify declared counts fit in `remaining * minElementBytes`, cap per-function/per-record totals and nesting depth (e.g., `128` for JSON), and pre-size buffers/lists with `minOf(count, remaining)`.
- **Overflow-safe bounds:** Compare with subtraction (`offset > capacity - length`) rather than addition (`offset + length > capacity`).
- **Isolate third-party failures:** Catch `RuntimeException`s from external decoders/validators at the module boundary and return structured error fields (with safe fallback data where useful) instead of leaking raw exceptions.
- **Fail closed by default:** Decode errors, incomplete scans, and missing required metadata must report errors by default; provide explicit opt-out flags only when justified and documented.
- **Allowlist error classification:** Classify traps, host errors, and failures via typed enums/reasons and exact allowlists — never loose substring checks. Pre-validate export kind, arity, and argument types *before* invocation so setup mismatches cannot satisfy `expectTrap`.
- **Validate custom transforms:** Immediately re-validate framing/invariants after each user-supplied pass and attribute failures to the pass index and type.
- **Atomic, deterministic writes:** Stream archives/files to a sibling temp file, delete it in `finally` if not moved, then move into place. Normalize paths, reject post-normalization collisions, fix timestamps, and sort entries for reproducible bytes and digests.

---

## 6. Configuration & Extension Seams

- **Single source of truth:** Resolve all settings through one `resolve()` function using one uniform, documented precedence (e.g., `CLI > custom spec DSL > enum preset DSL > default`). Never re-derive defaults separately in tasks or validators.
- **Lazy inspection:** Expose `effective*` `Provider`s for resolved values so callers read them lazily without breaking configuration avoidance.
- **Blank overrides & finalized properties:** Treat blank CLI/DSL strings as unset (`trimmedNonEmpty()`). Never call `.set(...)` or `.convention(...)` on a user-owned `Property` during evaluation when it may already be finalized; store derived/adopted values in a separate `internal val` property.
- **Path resolution:** Resolve relative `File` and executable paths against `layout.projectDirectory`, never the JVM working directory.
- **Testable side effects:** Put external process invocation behind a `fun interface` (`CommandExecutor`) with bounded output capture and explicit timeouts.

---

## 7. Gradle Plugin & Build Hygiene

- Use `gradle/libs.versions.toml` for all plugin and library coordinates; remove unused entries.
- Set `group` and `description` on every custom registered task (including internal codegen tasks).
- Never name a task `Property<Boolean>` starting with `is*` (rejected by `validatePlugins`).
- Prefer `outputs.doNotCacheIf(...)` over `outputs.cacheIf(...)` so `@DisableCachingByDefault` is preserved when conditions do not trigger.
- For every `@Internal` hook/callback property (`ListProperty` / `MapProperty` of rules, passes, or lambdas):
  1. Pair it with an `@Input @Optional` count or key-set fingerprint so removing all hooks (`1 -> 0`) invalidates stale cached outputs.
  2. Attach `outputs.doNotCacheIf` and `outputs.upToDateWhen` predicates that inspect `(it as MyTask)` only — **never** capture `Project`, `Plugin`, or `Extension` (preserves configuration cache when hooks are empty).
  3. Call `notCompatibleWithConfigurationCache(...)` conditionally only when hooks are non-empty.
- Fingerprint external CLI tool versions/binaries with a Gradle `ValueSource` rather than spawning processes directly during configuration.
- Defer creating or adopting companion targets (such as KMP targets) until `afterEvaluate` so user-declared custom targets are adopted without spawning stray defaults.
- With Kotlin 2.5 `abiValidation` on Gradle 9+, run `updateKotlinAbi` and `check` / `checkKotlinAbi` sequentially (`&&`) unless `mustRunAfter` is explicitly wired.

---

## 8. Kotlin Multiplatform & Runtime Hygiene

- On size-sensitive targets (e.g., `wasmWasi`), drop exception message strings via `internal expect fun throw...` so the runtime never roots the string pool, while keeping descriptive messages on JVM/Native/JS.
- Guard scoped buffers/handles against use-after-release, and make multi-byte reads/writes atomic (validate bounds and overflow before mutating cursor state).
- Keep shared test assertions compatible across all enabled `commonTest` targets.

---

## 9. Documentation, Comments & Diagnostics

- Write concise KDoc on public APIs covering contract, defaults, precedence, and edge cases. Use single-line `/** ... */` when one sentence suffices.
- Write inline comments for *why* (invariants, protocol rules, intentional trade-offs), never *what*.
- Keep `README.md` snippets copy-paste-safe for default output modes, and update docs whenever defaults, precedence, or diagnostics change.
- Include the offending name, actual value, expected value/format, and remediation hint in user-facing error messages.

---

## 10. Testing & Inspection Hygiene

- Test happy paths, boundary/overflow inputs, malformed binaries/payloads, contradictory configurations, unused mocks/typos, and Gradle `0 -> 1 -> 1 -> 0` `--build-cache` + configuration-cache transitions.
- Include deterministic seeded mutation fuzz tests for binary parsers/verifiers, asserting that every seed inspects and validates cleanly before mutation.
- Pin cross-module FQN string constants (e.g., compiler plugin -> runtime annotations) in a test referencing the real declarations.
- **IntelliJ inspections:** Fix real warnings (`UnusedSymbol`, `UnnecessaryOptInAnnotation`, `RedundantUnitReturnType`, `RedundantSamConstructor`, `RemoveRedundantQualifierName`, `HasPlatformType`, `TaskMissingDescription`, `DestructingShortFormNameMismatch`, exact `DuplicatedCode`). Always review batch quick-fixes — in particular:
  - Do not blindly destructure loops with `_` placeholders (trades a weak warning for a name-mismatch warning).
  - Do not let auto-import introduce wildcard `.*` imports.
  - Known false positives safe to leave untouched: K2 offline `unused` warnings on `expect` declaration parameters (and related KMP `UnnecessaryModuleDependencyInspection`), `AssignedValueIsNeverRead` for writes preceding `throw` inside `assertFailsWith`, and `SameReturnValue` / `SameParameterValue` on intentional wildcards or multi-target `expect` helpers.
  - When running headless `inspect.sh`, isolate `idea.{config,system,plugins,log}.path` from any running IDE, and clear `system/caches` + `system/index` when re-running after external file edits so VFS does not serve stale `.kt` contents.

---

## 11. Change & Verification Workflow

- Make the smallest clean change that solves the root cause; avoid unrelated refactors or speculative features.
- Run the relevant verification after your **final** edit (`check`, `checkKotlinAbi`, tests, and samples/inspections when impacted). Never claim a check passed if you edited afterward or skipped a target — report exact scope.
- Split commits logically by module/area using Conventional Commits (`feat(scope):`, `fix(scope):`, `refactor(scope):`, `chore(scope):`, `docs:`).
- Do not rewrite existing commits, create/move bookmarks or branches, or push unless explicitly asked.

### Quick Pre-Finish Checklist

- [ ] No unintended public API changes, empty `public companion object`s, or extra `@PublishedApi` annotations (`checkKotlinAbi` green).
- [ ] Contradictory configs fail fast in `init` with actionable messages; errors/incomplete scans fail closed.
- [ ] No `_` placeholders in `(...)` destructuring; `[...]` used for `Pair`/`IndexedValue`/`Map.Entry`; no wildcard imports; no unused `@OptIn`.
- [ ] Any new `@Internal` Gradle hook has `@Input` fingerprint + `doNotCacheIf` + `upToDateWhen` (no captured `Project`/`Extension`) + conditional `notCompatibleWithConfigurationCache`.
- [ ] Untrusted lengths/counts/depths are bounded before allocation; file writes are atomic and deterministic.
- [ ] Docs/KDoc/README match actual defaults and behavior; tests cover new edge cases; final verification ran clean.
