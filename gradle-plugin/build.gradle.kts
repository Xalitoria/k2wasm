import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-gradle-plugin`
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

val generatedSourcesDir = layout.buildDirectory.dir("generated/sources/k2wasm/kotlin")
val generateBuildInfo = tasks.register("generateBuildInfo") {
    group = "build"
    description = "Generates K2WasmBuildInfo with the plugin group, version, and artifact coordinates."
    val outputDir = generatedSourcesDir
    val pluginGroup = project.group.toString()
    val pluginVersion = project.version.toString()
    inputs.property("group", pluginGroup)
    inputs.property("version", pluginVersion)
    outputs.dir(outputDir)
    doLast {
        val targetFile = outputDir.get().file("com/xalitoria/k2wasm/gradle/K2WasmBuildInfo.kt").asFile
        targetFile.parentFile.mkdirs()
        targetFile.writeText(
            """
            package com.xalitoria.k2wasm.gradle

            internal object K2WasmBuildInfo {
                const val GROUP: String = "$pluginGroup"
                const val VERSION: String = "$pluginVersion"
                const val COMPILER_PLUGIN_ARTIFACT: String = "k2wasm-compiler-plugin"
                const val RUNTIME_ARTIFACT: String = "k2wasm-runtime"
                const val COMPILER_PLUGIN_ID: String = "com.xalitoria.k2wasm"
            }
            """.trimIndent() + "\n",
        )
    }
}

sourceSets.main {
    kotlin.srcDir(generateBuildInfo)
}

dependencies {
    api(project(":k2wasm-core"))
    implementation(libs.kotlin.gradle.plugin)
    implementation(libs.kotlin.gradle.plugin.api)
    testImplementation(libs.kotlin.test)
    testImplementation(gradleTestKit())
}

gradlePlugin {
    plugins {
        create("k2wasm") {
            id = "com.xalitoria.k2wasm"
            implementationClass = "com.xalitoria.k2wasm.gradle.K2WasmPlugin"
            displayName = "k2wasm — High-Efficiency Kotlin/Wasm Plugin"
            description = "Optimizes, trims, inspects, and verifies Kotlin/Wasm (wasmWasi) binaries with Rust-like profiles, Binaryen pipelines, IR checks, and embedded Chasm 2.5.0 (WebAssembly 3.0) validation."
        }
    }
}

val k2wasmRootDirPath: String = rootProject.projectDir.absolutePath
tasks.test {
    useJUnitPlatform()
    systemProperty("k2wasm.rootDir", k2wasmRootDirPath)
}
