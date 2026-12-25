plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.tencent.mm"
    compileSdk { version = release(37) }
    defaultConfig {
        applicationId = "com.tencent.mm"
        minSdk = 23
        targetSdk = 37
        versionCode = 2
        versionName = "2.0"
    }
}
