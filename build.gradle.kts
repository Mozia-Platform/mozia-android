import com.android.build.api.variant.LibraryAndroidComponentsExtension

plugins {
    id("com.android.library") version "8.2.0"
    id("org.jetbrains.kotlin.android") version "1.9.20"
    // Same AGP artifact; declared unapplied so sample/ resolves it from this build.
    id("com.android.application") version "8.2.0" apply false
    `maven-publish`
    signing
}

// Coordinates come from gradle.properties (D6: the Maven group is a deferred owner decision).
group = providers.gradleProperty("mozia.publish.groupId").get()
version = providers.gradleProperty("mozia.publish.version").get()
val publishArtifactId = providers.gradleProperty("mozia.publish.artifactId").get()

android {
    namespace = "io.mozia.sdk"
    compileSdk = 34

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // `api`: Gson's JsonElement is part of the public API (FunctionResponse).
    api("com.google.code.gson:gson:2.10.1")

    // The SDK had no test source set at all, so nothing verified what it actually
    // sends. The signup body is validated field by field by the server.
    testImplementation("junit:junit:4.13.2")
    // Same version as the okhttp already in use: exercises the real request path
    // against a local server instead of reaching for a second HTTP stack.
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

// --- LICENSE and NOTICE inside the AAR ----------------------------------------------------
// Copied into the library's Java resources under a path of their own, so they land in the
// AAR's classes.jar (and from there in consuming APKs) without colliding with other
// libraries' META-INF/LICENSE.
abstract class LegalFilesTask : DefaultTask() {
    @get:InputFiles
    abstract val legalFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val target = outputDir.get().dir("META-INF/mozia-android").asFile
        target.deleteRecursively()
        target.mkdirs()
        legalFiles.forEach { it.copyTo(target.resolve(it.name), overwrite = true) }
    }
}

val legalFiles = tasks.register<LegalFilesTask>("legalFiles") {
    legalFiles.from("LICENSE", "NOTICE")
    outputDir.set(layout.buildDirectory.dir("generated/legal"))
}

extensions.getByType<LibraryAndroidComponentsExtension>().onVariants { variant ->
    variant.sources.resources?.addGeneratedSourceDirectory(legalFiles, LegalFilesTask::outputDir)
}

// --- Live suite gating ------------------------------------------------------------------
// io.mozia.sdk.live.* runs against a real Core, and only with -Pmozia.live=true. The normal
// unit run leaves it out entirely instead of reporting it as skipped.
tasks.withType<Test>().configureEach {
    if (providers.gradleProperty("mozia.live").orNull == "true") {
        filter { includeTestsMatching("io.mozia.sdk.live.*") }
        outputs.upToDateWhen { false }
    } else {
        exclude("io/mozia/sdk/live/**")
    }
}

// --- Publishing ---------------------------------------------------------------------------
// Only to a file repository inside build/ (`publishReleasePublicationToBuildLocalRepository`):
// no remote repository is declared, and nothing here writes to ~/.m2. A real release is an
// owner decision (coordinates, namespace, signing key).
afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                artifactId = publishArtifactId
                pom {
                    name.set("Mozia Android SDK")
                    description.set("Kotlin client for Mozia Core: auth, records, files and realtime (Reverb, Pusher protocol 7).")
                    url.set("https://github.com/Mozia-Platform/mozia-android")
                    inceptionYear.set("2026")
                    licenses {
                        license {
                            name.set("Apache-2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                            distribution.set("repo")
                        }
                    }
                    developers {
                        developer {
                            id.set("imokhles")
                            name.set("Mokhlas Hussein")
                            email.set("contact@imokhles.com")
                        }
                    }
                    scm {
                        url.set("https://github.com/Mozia-Platform/mozia-android")
                        connection.set("scm:git:https://github.com/Mozia-Platform/mozia-android.git")
                        developerConnection.set("scm:git:ssh://git@github.com/Mozia-Platform/mozia-android.git")
                    }
                    issueManagement {
                        system.set("GitHub")
                        url.set("https://github.com/Mozia-Platform/mozia-android/issues")
                    }
                }
            }
        }
        repositories {
            maven {
                name = "buildLocal"
                url = uri(layout.buildDirectory.dir("repo"))
            }
        }
    }

    // Configured, but off unless a key is supplied as the `signingKey` / `signingPassword`
    // Gradle properties (e.g. ORG_GRADLE_PROJECT_signingKey, an ASCII-armoured private key).
    // Without one nothing is signed and the build does not fail for lack of it.
    signing {
        val signingKey = providers.gradleProperty("signingKey").orNull
        val signingPassword = providers.gradleProperty("signingPassword").orNull
        isRequired = signingKey != null
        if (signingKey != null) {
            useInMemoryPgpKeys(signingKey, signingPassword)
            sign(publishing.publications["release"])
        }
    }
}
