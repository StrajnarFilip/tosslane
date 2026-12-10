plugins {
    id("com.android.application")
    kotlin("plugin.compose")
}
android {
    namespace = "app.tosslane"
    compileSdk = 37
    defaultConfig {
        applicationId = "app.tosslane"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }
    sourceSets["main"].kotlin.srcDir("../ui")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    packaging.resources.merges += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md")
    packaging.resources.excludes += setOf("META-INF/versions/**", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST")
}
dependencies {
    implementation(project(":core"))
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.ui:ui:1.12.1")
    implementation("androidx.documentfile:documentfile:1.1.0")
}
