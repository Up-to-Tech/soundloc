plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "tech.upto.soundloc.sweep"
    compileSdk = 35
    defaultConfig {
        applicationId = "tech.upto.soundloc.sweep"
        minSdk = 28
        targetSdk = 35
        versionCode = 15
        versionName = "0.13.1"
    }
    // A test key kept in the repo (not secret), so every build installs over the previous one.
    signingConfigs {
        create("test") {
            storeFile = rootProject.file("sweep-test.keystore"); storePassword = "soundloc"
            keyAlias = "sweep"; keyPassword = "soundloc"
        }
    }
    buildTypes { getByName("debug") { signingConfig = signingConfigs.getByName("test") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.google.ar:core:1.58.0")
    testImplementation("junit:junit:4.13.2")
}
