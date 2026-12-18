plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.exambrowser"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.exambrowser"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
    // Scanner QR bawaan Google (tanpa izin kamera, butuh Google Play Services di HP)
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
