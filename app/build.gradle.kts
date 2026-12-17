plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.vrmmate"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.vrmmate"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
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

    packaging {
        // Filament ships native .so libs for multiple ABIs; avoid duplicate-file
        // packaging errors some Gradle/AGP combos run into.
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")

    // Filament renders glTF / glTF-binary, which VRM files are built on top of.
    // KNOWN LIMITATION: Filament's loader ignores VRM-specific extensions
    // (MToon toon shader, spring-bone physics, VRM humanoid bone map), so the
    // model renders with standard PBR shading and no jiggle physics until you
    // add that yourself.
    implementation("com.google.android.filament:filament-android:1.51.5")
    implementation("com.google.android.filament:gltfio-android:1.51.5")
    implementation("com.google.android.filament:filament-utils-android:1.51.5")
}
