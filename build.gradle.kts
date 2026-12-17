plugins {
    base
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
}

allprojects {
    group = "com.xalitoria.k2wasm"
    version = "0.1.0"
}

subprojects {
    apply(plugin = "maven-publish")
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(21)
    }
}

val isWindows = System.getProperty("os.name").lowercase().contains("windows")
val wrapperScript = layout.projectDirectory.file(if (isWindows) "gradlew.bat" else "gradlew").asFile.absolutePath

val checkSamples = tasks.register<Exec>("checkSamples") {
    group = "verification"
    description = "Builds, verifies (Chasm 2.5.0), reports, and packs all composite samples."
    mustRunAfter(subprojects.map { it.tasks.named("check") })
    commandLine(
        wrapperScript,
        "-p",
        "samples",
        ":hello-reactor:k2wasmBuild",
        ":minekmp-interceptor:k2wasmBuild",
    )
}

tasks.register("checkAll") {
    group = "verification"
    description = "Runs all module checks plus all composite samples."
    dependsOn(subprojects.map { it.tasks.named("check") }, checkSamples)
}
