plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.alllenscam"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.alllenscam"
        minSdk = 29
        targetSdk = 35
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
    // On-device person segmentation for Portrait mode (model is bundled in the APK, no download).
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
}
