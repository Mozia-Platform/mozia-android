import com.android.build.api.variant.LibraryAndroidComponentsExtension

plugins {
    id("com.android.library") version "8.2.0"
    id("org.jetbrains.kotlin.android") version "1.9.20"
    // Same AGP artifact; declared unapplied so sample/ resolves it from this build.
    id("com.android.application") version "8.2.0" apply false
    `maven-publish`
    signing
}

// Coordinates come from gradle.properties. The group must be a namespace verified in the Maven
// Central Portal; `centralBundle` refuses to package one that the publisher has not confirmed.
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

    // Configured, but off unless a key is supplied, in one of two ways:
    // - local release (preferred): -Psigning.gnupg.keyName=<key id> signs through the local
    //   gpg and its agent. The private key never leaves GnuPG; unlock it first in a terminal
    //   (the agent caches the passphrase), so nothing secret passes through Gradle.
    // - automation: the `signingKey` / `signingPassword` Gradle properties (e.g.
    //   ORG_GRADLE_PROJECT_signingKey, an ASCII-armoured private key).
    // Without either nothing is signed and the build does not fail for lack of it.
    signing {
        val signingKey = providers.gradleProperty("signingKey").orNull
        val signingPassword = providers.gradleProperty("signingPassword").orNull
        val gpgKeyName = providers.gradleProperty("signing.gnupg.keyName").orNull
        isRequired = signingKey != null || gpgKeyName != null
        if (signingKey != null) {
            useInMemoryPgpKeys(signingKey, signingPassword)
        } else if (gpgKeyName != null) {
            if (!project.hasProperty("signing.gnupg.executable")) project.extra["signing.gnupg.executable"] = "gpg"
            useGpgCmd()
        }
        if (isRequired) sign(publishing.publications["release"])
    }
}

// --- Maven Central bundle -----------------------------------------------------------------
// Builds the zip that is uploaded BY HAND in the Central Portal ("Publish Component"). Nothing
// here talks to Maven Central: no remote repository is declared and no credential is read.
//
//   ./gradlew centralBundle -Psigning.gnupg.keyName=<key id> \
//     -Pmozia.publish.confirmNamespace=<group, as verified in the Portal>
//   (or ORG_GRADLE_PROJECT_signingKey / signingPassword instead of the key name)
//   -> build/central/<artifactId>-<version>-bundle.zip
//
// It refuses to run without a signing key (Central rejects unsigned files), unless the
// confirmed namespace equals the group, and for a -SNAPSHOT version; after publishing to
// build/repo it checks that every file carries a signature and MD5/SHA-1 checksums.
val confirmedNamespace = providers.gradleProperty("mozia.publish.confirmNamespace").orNull
val hasSigningKey = providers.gradleProperty("signingKey").isPresent ||
    providers.gradleProperty("signing.gnupg.keyName").isPresent
val groupPath = project.group.toString().replace('.', '/')
val componentDir = layout.buildDirectory.dir("repo/$groupPath/$publishArtifactId/${project.version}")

val checkCentralBundleInputs by tasks.registering {
    doLast {
        val problems = buildList {
            if (!hasSigningKey) add("no signing key: pass -Psigning.gnupg.keyName=<key id> (local gpg agent) or set ORG_GRADLE_PROJECT_signingKey / signingPassword")
            if (confirmedNamespace != project.group.toString()) {
                add("namespace not confirmed: pass -Pmozia.publish.confirmNamespace=${project.group} once it is verified in the Central Portal")
            }
            if (project.version.toString().endsWith("-SNAPSHOT")) add("SNAPSHOT versions are not released to Maven Central")
        }
        if (problems.isNotEmpty()) throw GradleException("centralBundle refused:\n- " + problems.joinToString("\n- "))
    }
}

val centralBundle by tasks.registering(Zip::class) {
    dependsOn(checkCentralBundleInputs)
    dependsOn("publishReleasePublicationToBuildLocalRepository")
    mustRunAfter(checkCentralBundleInputs)
    archiveFileName.set("$publishArtifactId-${project.version}-bundle.zip")
    destinationDirectory.set(layout.buildDirectory.dir("central"))
    from(componentDir) {
        into("$groupPath/$publishArtifactId/${project.version}")
        exclude("maven-metadata*")
    }
    doFirst {
        val dir = componentDir.get().asFile
        val files = dir.listFiles().orEmpty().filter { f -> listOf(".asc", ".md5", ".sha1", ".sha256", ".sha512").none { f.name.endsWith(it) } }
        val missing = files.flatMap { f -> listOf(".asc", ".md5", ".sha1").map { "${f.name}$it" } }.filterNot { File(dir, it).isFile }
        val required = listOf(".aar", ".pom", "-sources.jar", "-javadoc.jar").map { "$publishArtifactId-${project.version}$it" }.filterNot { File(dir, it).isFile }
        if (missing.isNotEmpty() || required.isNotEmpty()) {
            throw GradleException("centralBundle refused: missing ${required + missing} in $dir")
        }
    }
}
