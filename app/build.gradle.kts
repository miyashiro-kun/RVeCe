plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ian.RVece"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ian.RVece"
        minSdk = 26
        targetSdk = 34
        // Naik otomatis tiap build GitHub Actions agar APK baru bisa menimpa yang lama.
        versionCode = 3 + (System.getenv("GITHUB_RUN_NUMBER")?.toInt() ?: 0)
        versionName = "1.2"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    val keystorePath = System.getenv("KEYSTORE_FILE")
    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
    lint { checkReleaseBuilds = false }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs { useLegacyPackaging = true } }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    // Pegas yang memantul untuk Dynamic Island dan geser-untuk-tutup.
    implementation("androidx.dynamicanimation:dynamicanimation:1.0.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.18.0")
}
