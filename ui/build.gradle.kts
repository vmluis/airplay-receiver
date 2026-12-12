plugins {
    id("com.android.library")
}

android {
    namespace = "com.airplay.tv.ui"
    compileSdk = 36
    defaultConfig { minSdk = 23 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}


dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    api(project(":core"))
    implementation(project(":settings"))
    implementation(project(":imageprocessing"))
    implementation(project(":performance"))
}
