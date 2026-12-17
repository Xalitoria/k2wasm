pluginManagement {
    includeBuild("..")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

includeBuild("..")

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "k2wasm-samples"

include(
    ":hello-reactor",
    ":minekmp-interceptor",
)
