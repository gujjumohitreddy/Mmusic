plugins {
    id("com.android.library")
    kotlin("android")
}

android {
    namespace = "com.peecock.compose.persist"
    compileSdk = 35
    defaultConfig {
        minSdk = 21
    }
}

dependencies {
    implementation(files("libs/compose-persist.jar"))
}
