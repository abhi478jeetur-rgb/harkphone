plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Signing: CI me GitHub secrets se keystore aata hai (workflow dekho).
// KEYSTORE_PATH set ho to release usi se sign hoga; na ho to debug key se
// sign hoga taaki APK phir bhi install ho sake (sirf parakh ke liye).
val keystorePath: String? = System.getenv("KEYSTORE_PATH")
val hasReleaseKeystore = !keystorePath.isNullOrBlank()

android {
    namespace = "com.harkphone.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.harkphone.app"
        minSdk = 29 // Android 10
        targetSdk = 34
        // versionName GitHub release tag se milta-julta rakho (tag v0.2.0
        // = versionName 0.2.0) — app ka update button isi tulna se
        // tay karta hai ki naya version hai ya nahi.
        versionCode = 4
        versionName = "0.3.0"
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = file(keystorePath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // Halka APK: R8 code chhota + bekaar resource hatao.
            // Manifest ke component (activity/service) R8 khud rakhta hai;
            // koi reflection/serialization nahi hai jo toot sake.
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/INDEX.LIST"
            )
        }
    }
}

dependencies {
    // Bas itna hi: AndroidX core + OkHttp (WebSocket). Koi tracker/analytics nahi.
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
