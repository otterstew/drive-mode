plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.thewishingstream.drive"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.thewishingstream.drive"
        minSdk = 29
        targetSdk = 35
        versionCode = 46
        versionName = "1.42"
        // Phones only: Vosk ships its engine for emulators and old chips too,
        // which would double the app's size.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    // sherpa-onnx also ships C and C++ interfaces; the app only uses the Java one.
    packaging { jniLibs.excludes += listOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so") }
    buildTypes {
        // Signed with this Mac's debug key: its fingerprint is what Spotify's
        // dashboard is given, so keep building on this Mac.
        getByName("debug") { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // Spotify App Remote: controls the Spotify app without bringing it to the front.
    implementation(files("libs/spotify-app-remote-release-0.8.0.aar"))
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("androidx.core:core-ktx:1.13.1")
    // Steps for the Health app: Health Connect (daily totals) and a periodic job to send them.
    implementation("androidx.health.connect:connect-client:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // The wake word on the phone (1.12): Vosk, offline speech recognition, with
    // its small English model in assets/model-en-us. JNA is what it calls into.
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    // Writing out classes on the phone (1.42): sherpa-onnx, from its GitHub releases
    // (v2.0.4, sha256 1a0408dd...0905efc). Like Spotify's, the file isn't in the repo.
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))
    // Streamed listening (1.33): a websocket to Deepgram Flux.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
