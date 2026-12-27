plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

apply(from = "voice.gradle.kts")

// To sign releases with your own key, set these four (as environment variables or GitHub secrets).
val keyFile: String? = System.getenv("JARVIS_KEYSTORE")?.takeIf { it.isNotBlank() && file(it).exists() }

android {
    namespace = "com.jp.jarvis"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.jp.jarvis"
        minSdk = 26
        targetSdk = 34
        versionCode = 14
        versionName = "5.0"
        // Every Android phone and tablet, plus the emulator.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    signingConfigs {
        if (keyFile != null) create("own") {
            storeFile = file(keyFile)
            storePassword = System.getenv("JARVIS_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("JARVIS_KEY_ALIAS")
            keyPassword = System.getenv("JARVIS_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (keyFile != null) "own" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs { useLegacyPackaging = true } }
    lint { checkReleaseBuilds = false }
}

tasks.named("preBuild") { dependsOn("fetchVoice") }

dependencies {
    // The quick offline engine: the "Jarvis" wake word and short commands
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
