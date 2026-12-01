
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "tw.redmi.dynamicwatch"
    compileSdk = 35

    defaultConfig {
        applicationId = "tw.redmi.dynamicwatch"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.3.0"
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
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("pl.droidsonroids.gif:android-gif-drawable:1.2.32")

    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
}
