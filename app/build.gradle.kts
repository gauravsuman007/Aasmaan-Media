plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "aasmaan.player"
    compileSdk = 36

    defaultConfig {
        applicationId = "aasmaan.player"
        minSdk = 26
        targetSdk = 36
        versionCode = 20
        versionName = "0.13.0"
    }

    // CI passes the key that installed builds were signed with, so its APK
    // updates them in place. Without it, the machine's own debug key is used.
    System.getenv("SIGNING_KEYSTORE")?.let { path ->
        signingConfigs.getByName("debug") {
            storeFile = file(path)
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Sideloaded from the multiplexer; signed with the debug key so an
            // update installs over the previous build without a keystore dance.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    val media3 = "1.8.0"
    val compose = "1.9.4"

    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.lifecycle:lifecycle-service:2.9.4")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    implementation("androidx.webkit:webkit:1.14.0")

    implementation("androidx.compose.ui:ui:$compose")
    implementation("androidx.compose.foundation:foundation:$compose")
    implementation("androidx.compose.material3:material3:1.4.0")

    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-session:$media3")
    // Turns a downloaded streaming playlist into a seekable MP4 (no re-encoding).
    implementation("androidx.media3:media3-transformer:$media3")
    // AC3 / E-AC3 / DTS / TrueHD audio in software when the phone has no decoder.
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.8.0+1")

    implementation("com.squareup.okhttp3:okhttp:5.4.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")

    testImplementation("junit:junit:4.13.2")
}
