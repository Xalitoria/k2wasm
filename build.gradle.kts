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
