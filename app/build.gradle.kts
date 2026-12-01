import java.time.LocalDate

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Build number = 10 + number of git commits (+1 for uncommitted work), so every new build counts up.
// The +10 offset exists because the history was squashed to one commit after builds up to
// versionCode 6 had shipped; Android refuses to install a lower versionCode over a higher one.
val versionCodeBase = 10
val gitCommitCount: Int = try {
    providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }.standardOutput.asText.get().trim().toInt()
} catch (e: Exception) { 1 }
val gitDirty: Boolean = try {
    providers.exec { commandLine("git", "status", "--porcelain") }.standardOutput.asText.get().isNotBlank()
} catch (e: Exception) { false }
val buildDate: String = LocalDate.now().toString()

android {
    namespace = "com.omniplay.player"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.omniplay.player"
        minSdk = 24
        targetSdk = 34
        versionCode = versionCodeBase + gitCommitCount + (if (gitDirty) 1 else 0)
        versionName = "1.1"
        buildConfigField("String", "BUILD_DATE", "\"$buildDate\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the debug key so the release APK installs directly on your tablet.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    // Build one smaller APK per CPU type plus a universal one.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            isUniversalApk = true
        }
    }

    // Store native libs compressed so APK zip alignment never matters (16 KB page devices).
    packaging {
        jniLibs.useLegacyPackaging = true
    }

    buildFeatures {
        buildConfig = true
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
    implementation("org.videolan.android:libvlc-all:3.7.2")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.media:media:1.7.0")
    // Android-native engine used only where libVLC mishandles the hardware (see CLAUDE.md)
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("com.google.android.material:material:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
