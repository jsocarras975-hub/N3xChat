plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.n3xchat.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.n3xchat.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "0.4.0"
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
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging {
        resources.excludes += setOf(
            "META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES",
            "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/INDEX.LIST",
            "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA",
        )
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // X25519 (Curve25519 ECDH) - Bouncy Castle lightweight crypto API.
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    // QR code generation for invite codes.
    implementation("com.google.zxing:core:3.5.3")
    // v0.4 Kik Live: WebRTC. Google's old org.webrtc:google-webrtc artifact
    // is no longer published to Maven Central (JCenter-era), so this uses
    // GetStream's maintained fork of libwebrtc - the same org.webrtc API
    // package, current Chromium base, published on Maven Central.
    implementation("io.getstream:stream-webrtc-android:1.3.10")
}
