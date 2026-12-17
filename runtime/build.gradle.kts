import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    applyDefaultHierarchyTemplate()
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
        testRuns.named("test") {
            executionTask.configure {
                useJUnitPlatform()
            }
        }
    }

    linuxX64()
    linuxArm64()
    macosArm64()
    iosArm64()
    iosSimulatorArm64()
    iosX64()
    mingwX64()

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        nodejs()
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmWasi {
        wasmtime()
    }

    sourceSets {
        val nonWasmMain = create("nonWasmMain") {
            dependsOn(commonMain.get())
        }
        jvmMain.configure {
            dependsOn(nonWasmMain)
        }
        nativeMain.configure {
            dependsOn(nonWasmMain)
        }
        named("wasmJsMain").configure {
            dependsOn(nonWasmMain)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
    }
}
