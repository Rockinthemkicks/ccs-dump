plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.ccssync"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.ccssync"
        minSdk = 29
        targetSdk = 34
        versionCode = 15
        versionName = "3.3"
    }

    // One fixed debug key for every build, so a new APK installs over the old
    // one. (GitHub's runners otherwise make a new random key each time, and
    // Android refuses the update.) A debug key only; it protects nothing.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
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
    // On-device text recognition with the model bundled in the app (no download, works offline).
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
