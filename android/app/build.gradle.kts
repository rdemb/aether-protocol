plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.aether.radio"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.aether.radio"
        minSdk = 29 // Android 10+: kanały L2CAP CoC (listenUsingInsecureL2capChannel)
        targetSdk = 35
        versionCode = 5
        versionName = "0.5.0-teren"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        getByName("debug") {
            // Stały klucz DEBUG w repo (publiczne hasło „android”): każde APK z CI ma ten sam podpis,
            // więc instaluje się jako aktualizacja — bez odinstalowania i utraty parowania.
            // Tylko do testów: przed rozsiewaniem APK (Faza 3) — własny klucz release poza repo.
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
        }
        debug {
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
    // Ultra-lightweight core deps only (no Compose/WebView bloat -> tiny APK, <150ms cold start)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
