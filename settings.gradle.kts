pluginManagement {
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

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "k2wasm"

include(
    ":k2wasm-runtime",
    ":k2wasm-core",
    ":k2wasm-compiler-plugin",
    ":k2wasm-gradle-plugin",
)

project(":k2wasm-runtime").projectDir = file("runtime")
project(":k2wasm-core").projectDir = file("core")
project(":k2wasm-compiler-plugin").projectDir = file("compiler-plugin")
project(":k2wasm-gradle-plugin").projectDir = file("gradle-plugin")
