plugins {
    id("com.android.application")
}

android {
    namespace = "com.vanta7x.webplayer"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.vanta7x.webplayer"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("org.mozilla.geckoview:geckoview-omni:161.0.20261118180411")
    // FileProvider, for sharing the log without adb.
    implementation("androidx.core:core:1.15.0")
}
