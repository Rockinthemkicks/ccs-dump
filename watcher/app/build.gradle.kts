plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CCS Watcher: a separate app from CCS Calendar Sync. It shares nothing with it
// except the debug signing key file.
android {
    namespace = "com.rockinthemkicks.ccswatcher"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rockinthemkicks.ccswatcher"
        minSdk = 30 // screen capture from an accessibility service needs Android 11+
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    // Same fixed debug key as the calendar app, so each new build installs over the last one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("../../app/debug.keystore")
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
