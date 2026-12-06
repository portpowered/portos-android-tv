// Spike only (docs/design/2026-12-05-rtc-viewer.md in the Port OS monorepo): proves a receive-only WebRTC
// viewer on the TV, answering an offer someone else made. Its own application id so it installs beside the
// paired Port OS app. Not released and not part of `make build`.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.portoperatingsystem.tv.rtcspike"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.portoperatingsystem.tv.rtcspike"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.0.1-spike"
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
    implementation(libs.stream.webrtc.android)
}
