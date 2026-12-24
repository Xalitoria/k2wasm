import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.jvm.tasks.Jar
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

plugins {
    base
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
}

val k2wasmVersion: String = providers.gradleProperty("k2wasm.version").orElse("0.1.0").get()
val isSnapshotVersion: Boolean = k2wasmVersion.endsWith("-SNAPSHOT")
val xaliRepositoryName: String = "xali"
val defaultXaliRepositoryUrl: String =
    "https://maven.xali.host/" + if (isSnapshotVersion) "snapshots" else "releases"
val xaliRepositoryUrl: String =
    providers.gradleProperty("xali.repositoryUrl").orElse("").get().trim().ifEmpty { defaultXaliRepositoryUrl }
val xaliOverwrite: Provider<Boolean> =
    providers.gradleProperty("xali.overwrite").map(String::toBoolean).orElse(false)

fun resolveSetting(envName: String, propertyName: String): Provider<String> =
    providers.environmentVariable(envName)
        .orElse("")
        .zip(providers.gradleProperty(propertyName).orElse("")) { envVal, propVal ->
            envVal.trim().ifEmpty { propVal.trim() }
        }

val mavenUser: Provider<String> = resolveSetting("MAVEN_USER", "maven.user")
val mavenToken: Provider<String> = resolveSetting("MAVEN_TOKEN", "maven.token")

val moduleDescriptions: Map<String, String> = mapOf(
    "k2wasm-runtime" to "Kotlin Multiplatform runtime buffers and annotations for k2wasm Kotlin/Wasm modules.",
    "k2wasm-core" to "Standalone WebAssembly binary inspection, optimization, contract, WIT codegen, and Chasm verification library.",
    "k2wasm-compiler-plugin" to "Kotlin compiler plugin for k2wasm IR shrinking, @WasmNoAlloc checks, forbidden API checks, and ABI metadata collection.",
    "k2wasm-gradle-plugin" to "Gradle plugin that builds, shrinks, verifies, reports, and bundles Kotlin/Wasm (wasmWasi) modules.",
)

allprojects {
    group = "com.xalitoria.k2wasm"
    version = k2wasmVersion
}

@DisableCachingByDefault(because = "Validates publishing credentials before upload")
abstract class ValidateXaliCredentials : DefaultTask() {
    @get:Input
    abstract val repositoryUrl: Property<String>

    @get:Input
    abstract val usernameConfigured: Property<Boolean>

    @get:Input
    abstract val tokenConfigured: Property<Boolean>

    @TaskAction
    fun validate() {
        val missing = buildList {
            if (!usernameConfigured.get()) add("MAVEN_USER (or -Pmaven.user)")
            if (!tokenConfigured.get()) add("MAVEN_TOKEN (or -Pmaven.token)")
        }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Missing credentials for xali repository (${repositoryUrl.get()}): " +
                    "${missing.joinToString(", ")}. " +
                    "Set MAVEN_USER and MAVEN_TOKEN environment variables or maven.user and maven.token Gradle properties.",
            )
        }
    }
}

@DisableCachingByDefault(because = "Checks remote Maven repository state over HTTP")
abstract class CheckNotPublished : DefaultTask() {
    @get:Input
    abstract val repositoryUrl: Property<String>

    @get:Input
    abstract val coordinates: ListProperty<String>

    @get:Input
    abstract val overwrite: Property<Boolean>

    @get:Input
    abstract val snapshotVersion: Property<Boolean>

    @TaskAction
    fun check() {
        val repo = repositoryUrl.get().trimEnd('/')
        val coords = coordinates.get().distinct().sorted()
        if (coords.isEmpty()) {
            throw GradleException("No Maven publications were registered to check against $repo.")
        }
        val existing = mutableListOf<String>()
        for (coord in coords) {
            val parts = coord.split(":")
            require(parts.size == 3 && parts.all(String::isNotBlank)) {
                "Invalid Maven coordinates '$coord' (expected group:artifact:version)."
            }
            val group = parts[0]
            val artifact = parts[1]
            val version = parts[2]
            val pomUrl = "$repo/${group.replace('.', '/')}/$artifact/$version/$artifact-$version.pom"
            when (val probe = probePom(pomUrl)) {
                is ProbeResult.Status -> when (probe.code) {
                    404 -> {}
                    200 -> existing.add(coord)
                    else -> throw GradleException(
                        "Could not verify whether $coord is already published on $repo " +
                            "(HTTP ${probe.code} for $pomUrl).",
                    )
                }
                is ProbeResult.Error -> throw GradleException(
                    "Could not verify whether $coord is already published on $repo " +
                        "(${probe.detail} for $pomUrl).",
                )
            }
        }
        if (existing.isNotEmpty()) {
            val list = existing.joinToString(", ")
            if (overwrite.get()) {
                logger.warn(
                    "Overwriting already-published artifact(s) on $repo: $list. " +
                        "Consumers that already cached these versions will keep their old copy.",
                )
            } else {
                throw GradleException(
                    "Artifact(s) already exist on $repo: $list. " +
                        "Bump the version in build.gradle.kts, or pass -Pxali.overwrite=true to replace them " +
                        "(consumers that already cached these versions will keep their old copy).",
                )
            }
        }
    }

    private sealed interface ProbeResult {
        data class Status(val code: Int) : ProbeResult
        data class Error(val detail: String) : ProbeResult
    }

    private companion object {
        private val client: HttpClient by lazy {
            HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10))
                .build()
        }

        private fun probePom(url: String): ProbeResult = try {
            val head = HttpRequest.newBuilder(URI(url))
                .timeout(Duration.ofSeconds(10))
                .header("Cache-Control", "no-cache")
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build()
            var response = client.send(head, HttpResponse.BodyHandlers.discarding())
            if (response.statusCode() == 405 || response.statusCode() == 501) {
                val get = HttpRequest.newBuilder(URI(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Cache-Control", "no-cache")
                    .GET()
                    .build()
                response = client.send(get, HttpResponse.BodyHandlers.discarding())
            }
            ProbeResult.Status(response.statusCode())
        } catch (e: IOException) {
            val message = e.message?.takeIf(String::isNotBlank)
            ProbeResult.Error(if (message != null) "${e.javaClass.simpleName}: $message" else e.javaClass.simpleName)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ProbeResult.Error("Interrupted while checking remote repository")
        }
    }
}

val rootLicenseFile = layout.projectDirectory.file("LICENSE")
val allCheckNotPublishedPaths: List<String> = subprojects.map { "${it.path}:checkNotPublished" }

val validateXaliCredentials = tasks.register<ValidateXaliCredentials>("validateXaliCredentials") {
    group = "publishing"
    description = "Checks that MAVEN_USER/MAVEN_TOKEN (or maven.user/maven.token) are set before publishing to $xaliRepositoryUrl."
    repositoryUrl.set(xaliRepositoryUrl)
    usernameConfigured.set(mavenUser.map(String::isNotEmpty))
    tokenConfigured.set(mavenToken.map(String::isNotEmpty))
}

subprojects {
    val moduleDescription: String = moduleDescriptions[name] ?: "k2wasm Kotlin/Wasm toolchain module."
    description = moduleDescription

    apply(plugin = "maven-publish")
    plugins.withType<KotlinBasePlugin>().configureEach {
        extensions.configure<KotlinProjectExtension> {
            explicitApi()
            @OptIn(ExperimentalAbiValidation::class)
            abiValidation()
        }
    }
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<JavaPluginExtension> {
            withSourcesJar()
        }
    }
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(21)
    }
    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
    tasks.withType<Jar>().configureEach {
        from(rootLicenseFile) {
            into("META-INF")
            duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        }
    }

    val checkNotPublished = tasks.register<CheckNotPublished>("checkNotPublished") {
        group = "publishing"
        description = "Fails when any publication for this module already exists on $xaliRepositoryUrl."
        repositoryUrl.set(xaliRepositoryUrl)
        overwrite.set(xaliOverwrite)
        snapshotVersion.set(isSnapshotVersion)
        onlyIf("Snapshot versions are allowed to overwrite on $xaliRepositoryUrl.") {
            !(it as CheckNotPublished).snapshotVersion.get()
        }
    }

    extensions.configure<PublishingExtension> {
        repositories {
            maven(xaliRepositoryUrl) {
                name = xaliRepositoryName
                if (xaliRepositoryUrl.startsWith("http://127.0.0.1:") || xaliRepositoryUrl.startsWith("http://localhost:")) {
                    isAllowInsecureProtocol = true
                }
                credentials {
                    username = mavenUser.get().ifEmpty { null }
                    password = mavenToken.get().ifEmpty { null }
                }
            }
        }
        publications.withType<MavenPublication>().configureEach {
            val publication = this
            checkNotPublished.configure {
                coordinates.add(
                    providers.provider {
                        "${publication.groupId}:${publication.artifactId}:${publication.version}"
                    },
                )
            }
            pom {
                name.convention(providers.provider { publication.artifactId })
                description.convention(moduleDescription)
                url.set("https://github.com/Xalitoria/k2wasm")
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
                scm {
                    url.set("https://github.com/Xalitoria/k2wasm")
                    connection.set("scm:git:https://github.com/Xalitoria/k2wasm.git")
                    developerConnection.set("scm:git:ssh://git@github.com/Xalitoria/k2wasm.git")
                }
                issueManagement {
                    system.set("GitHub Issues")
                    url.set("https://github.com/Xalitoria/k2wasm/issues")
                }
            }
        }
    }

    val xaliPublishTaskSuffix = "To${xaliRepositoryName.replaceFirstChar(Char::uppercase)}Repository"
    tasks.withType<PublishToMavenRepository>().configureEach {
        if (name.endsWith(xaliPublishTaskSuffix)) {
            dependsOn(validateXaliCredentials)
            if (!isSnapshotVersion) {
                dependsOn(checkNotPublished)
                mustRunAfter(allCheckNotPublishedPaths)
            }
        }
    }
}

tasks.register("checkNotPublished") {
    group = "publishing"
    description = "Fails when any k2wasm publication already exists on $xaliRepositoryUrl."
    dependsOn(allCheckNotPublishedPaths)
}

val isWindows: Boolean = System.getProperty("os.name").lowercase().contains("windows")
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
