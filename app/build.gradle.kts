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
        versionName = "1.0"
    }
}
