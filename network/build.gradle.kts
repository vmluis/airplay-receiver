plugins {
    id("com.android.library")
}

android {
    namespace = "com.airplay.tv.network"
    compileSdk = 36
    defaultConfig { minSdk = 23 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        // Pure-JVM tests: android.util.Log in com.airplay.tv.core.Logs returns defaults.
        unitTests.isReturnDefaultValues = true
    }
}


dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    api(project(":core"))

    testImplementation("junit:junit:4.13.2")
}
