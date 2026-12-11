plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.freeapi.browser"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.freeapi.browser"
        minSdk = 26
        targetSdk = 35
        versionCode = 8
        versionName = "0.1.7"
    }

    signingConfigs {
        // A fixed key keeps adb updates installable without wiping app data.
        // CI decodes the key from the FREEAPI_KEYSTORE_B64 secret.
        val keystore = rootProject.file("freeapi-debug.jks")
        if (keystore.exists()) {
            create("freeapi") {
                storeFile = keystore
                storePassword = "freeapi-debug"
                keyAlias = "freeapi"
                keyPassword = "freeapi-debug"
            }
        }
    }

    buildTypes {
        debug {
            signingConfigs.findByName("freeapi")?.let { signingConfig = it }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
        // GeckoView ships its native libraries as a multi-ABI archive.
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.10.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // Real Firefox engine: separate cookie jars per profile via session context ids.
    implementation("org.mozilla.geckoview:geckoview:146.0.20251217121356")

    // Embedded HTTP server used for the local OpenAI-compatible API.
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
