plugins {
    id("com.android.application")
}

android {
    namespace = "com.naruba200.pose_speed_probe"
    compileSdk = 36

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        // Application id kept from the speed-probe phase.
        applicationId = "com.naruba200.pose_speed_probe"
        minSdk = 26
        targetSdk = 36
        versionCode = 36
        versionName = "2.6.0"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // Release builds use the standard Android debug signing config.
    // No keystore is committed to this repository.

    packaging { jniLibs { excludes += listOf("lib/armeabi-v7a/**", "lib/x86_64/**", "lib/x86/**") } }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug") // standard debug key
        }
    }
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:1.9.22")
}
