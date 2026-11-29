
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
        versionCode = 1
        versionName = "0.1.0"
    }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.9.3")
}
