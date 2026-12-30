plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// A release is tagged v and this number. -ParrowVersion=0.1.9 builds an older one, for trying out the update.
val version = providers.gradleProperty("arrowVersion").getOrElse("0.2.5")

android {
    namespace = "app.arrow"
    compileSdk = 37
    compileSdkMinor = 1
    defaultConfig {
        applicationId = "app.arrow"
        minSdk = 30 // First version where a Keystore key takes "biometrics or screen lock" with a time window.
        targetSdk = 37
        versionCode = version.split('.').fold(0) { sum, part -> sum * 100 + part.toInt() }
        versionName = version
    }
    // Updates install only over an app signed with the same key, so releases always use this one. It is never in the repository.
    val releaseKey = File(System.getProperty("user.home"), "arrow-signing/arrow.keystore")
    if (releaseKey.exists()) signingConfigs.create("arrow") { storeFile = releaseKey; storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android" }
    buildTypes {
        debug { applicationIdSuffix = ".debug" } // Lives next to the released app.
        release {
            val quick = providers.gradleProperty("quick").isPresent // -Pquick skips the slow shrinking, for trying things out.
            isMinifyEnabled = !quick
            isShrinkResources = !quick
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (releaseKey.exists()) "arrow" else "debug")
        }
    }
    sourceSets["main"].assets.directories += "../setup" // The app can send the setup files to a computer.
    buildFeatures { compose = true }
    packaging { resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/{LICENSE,NOTICE}*") }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("androidx.camera:camera-view:1.7.0")
    implementation("com.google.zxing:core:3.6.0")
    implementation("com.hierynomus:sshj:0.50.0")
    implementation("org.connectbot:termlib:0.5.1")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.apache.sshd:sshd-core:2.21.0")
}
