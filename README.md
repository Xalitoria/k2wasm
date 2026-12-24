# k2wasm

**k2wasm** is a build plugin and runtime helper library for **Kotlin/Wasm (`wasmWasi`)** on **Kotlin 2.5.0** and **Gradle 9.9.4**. Write normal Kotlin code while `k2wasm` shrinks `.wasm` binaries, runs compile-time safety checks, verifies exports and imports with built-in tests, and supports the WebAssembly Component Model.

**AI assistance:** We use AI to help write code, tests, and docs. A human carefully reviews and tests everything before release.

> [!WARNING]
> **0.x.x — Early Development:** `k2wasm` is on `0.1.0` and in active development. Settings, tasks, APIs, and generated files can change between minor updates without compatibility shims. Pin an exact version (never `+` or `latest`) and check the release notes or commit log before updating.

## Documentation

Read the full guides on the **[Xalitoria Wiki](https://wiki.xalitoria.com/k2wasm/)**, or browse the Markdown sources in [`wiki/`](wiki/):

- [Home](wiki/Home.md) — overview and architecture
- [Installation](wiki/Installation.md) — `maven.xali.host` repository, composite build (`includeBuild`), and local Maven setup
- [Configuration](wiki/Configuration.md) — profiles (`tiny`, `balanced`, `fast`), WASI allowlists, and runtime targets
- [Safety and Testing](wiki/Safety-and-Testing.md) — compile-time guards, Wasmtime verification, and reproducible builds
- [Component Model and Extensions](wiki/Component-Model-and-Extensions.md) — WIT bindings, `wasm-tools`, and host interop
- [Development and Troubleshooting](wiki/Development-and-Troubleshooting.md) — ABI checks, Kotlin upgrades, and common fixes

## Features

- **Small `.wasm` output:** strips unused code and runs `wasm-opt` presets automatically.
- **Safety and verification:** blocks disallowed WASI imports and verifies modules in Wasmtime/Chasm before shipping.
- **Zero-boilerplate Gradle tasks:** applies Kotlin Multiplatform defaults, `k2wasm-runtime`, WIT-to-Kotlin Canonical ABI bindings generation, and 9 built-in verification/packaging tasks.

## Requirements

- **Gradle:** `9.9.4` via wrapper (`./gradlew`)
- **Java:** `25` for the Gradle daemon (jars target **Java 21**)
- **Kotlin:** `2.5.0`
- **Optional:** `wasm-tools` (`cargo install wasm-tools`) for Component Model builds

## Development

```console
user $ ./gradlew checkAll              # Run unit tests, ABI checks, and both sample projects
user $ ./gradlew publishToMavenLocal   # Install all modules to local ~/.m2
user $ ./gradlew publish               # Publish all modules to https://maven.xali.host (requires MAVEN_USER/MAVEN_TOKEN)
```

See [`CODE_STYLE.md`](CODE_STYLE.md) for engineering standards.

## License

Copyright (C) 2026 Xalitoria. Licensed under the **Mozilla Public License Version 2.0** (`MPL-2.0`), see [`LICENSE`](LICENSE). Under `MPL-2.0` §§3.2–3.3, larger projects or `.wasm` plugins built with `k2wasm` may use another license (including `GPL-3.0`) as long as any bundled `k2wasm` source files remain available under `MPL-2.0`.
