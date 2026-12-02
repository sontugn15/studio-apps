plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.studioapp.screentranslator"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.studioapp.screentranslator"
        minSdk = 26
        targetSdk = 34
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("VERSION_CODE") ?: "0")
        // Phones only: drops the x86 emulator libraries and halves the APK size.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    val store = System.getenv("SIGNING_STORE")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        create("stable") {
            if (store != null) {
                storeFile = store
                storePassword = "studioapp"
                keyAlias = "st"
                keyPassword = "studioapp"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // CI keeps one key between builds so updates install over the old version.
            signingConfig = if (store != null) signingConfigs.getByName("stable") else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
    // OCR models come from Google Play services (downloaded once), which keeps the APK small.
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-chinese:16.0.1")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-japanese:16.0.1")
}
