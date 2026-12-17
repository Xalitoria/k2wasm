import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.jvm.tasks.Jar
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin

plugins {
    base
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
}

allprojects {
    group = "com.xalitoria.k2wasm"
    version = "0.1.0"
}

val rootLicenseFile = layout.projectDirectory.file("LICENSE")

subprojects {
    apply(plugin = "maven-publish")
    plugins.withType<KotlinBasePlugin>().configureEach {
        extensions.configure<KotlinProjectExtension> {
            explicitApi()
            @OptIn(ExperimentalAbiValidation::class)
            abiValidation()
        }
    }
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(21)
    }
    tasks.withType<Jar>().configureEach {
        from(rootLicenseFile) {
            into("META-INF")
        }
    }
    extensions.configure<PublishingExtension> {
        publications.withType<MavenPublication>().configureEach {
            pom {
                licenses {
                    license {
                        name.set("Mozilla Public License Version 2.0")
                        url.set("https://mozilla.org/MPL/2.0/")
                        distribution.set("repo")
                    }
                }
                organization {
                    name.set("Xalitoria")
                    url.set("https://xalitoria.com")
                }
                developers {
                    developer {
                        id.set("audizian")
                        name.set("audizian")
                    }
                }
            }
        }
    }
}

val isWindows = System.getProperty("os.name").lowercase().contains("windows")
val wrapperScript: String = layout.projectDirectory.file(if (isWindows) "gradlew.bat" else "gradlew").asFile.absolutePath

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
