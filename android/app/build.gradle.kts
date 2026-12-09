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
        versionCode = 12
        versionName = "1.9.2"
    }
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
    // Steps for the Health app: Health Connect (daily totals) and a periodic job to send them.
    implementation("androidx.health.connect:connect-client:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
