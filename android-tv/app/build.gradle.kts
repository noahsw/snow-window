plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.snowwindow.tv"
    compileSdk = 34

    val releaseStorePath = System.getenv("SNOW_KEYSTORE_FILE")
    val releaseStorePass = System.getenv("SNOW_KEYSTORE_PASSWORD")
    val releaseKeyAlias = System.getenv("SNOW_KEY_ALIAS")
    val releaseKeyPass = System.getenv("SNOW_KEY_PASSWORD")
    val hasReleaseSigning = !releaseStorePath.isNullOrBlank() &&
        !releaseStorePass.isNullOrBlank() &&
        !releaseKeyAlias.isNullOrBlank() &&
        !releaseKeyPass.isNullOrBlank() &&
        file(releaseStorePath).exists()

    defaultConfig {
        applicationId = "com.snowwindow.tv"
        minSdk = 26
        targetSdk = 34
        versionCode = 15
        versionName = "1.6.1"
    }

    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseStorePath!!)
                storePassword = releaseStorePass
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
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

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-rtsp:1.4.1")
    testImplementation("junit:junit:4.13.2")
    // The Android jar used for unit tests only has empty stand-ins for these classes
    testImplementation("org.json:json:20240303")
}
