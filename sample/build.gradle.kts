// A minimal app that consumes the SDK the way a published AAR would be consumed (including
// its consumer R8 rules) and is built minified. It runs a scripted check against a live Core
// and reports through logcat; see sample/README.md. It is not published.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.mozia.sample"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.mozia.sample"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "0.2.0"
    }

    buildTypes {
        release {
            // R8 full mode is the AGP 8 default: this is the configuration that strips
            // Gson's generic signatures and model fields when the consumer rules are missing.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Debug-signed so it installs on an emulator; never distributed.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
