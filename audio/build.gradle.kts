plugins {
    id("com.android.library")
}

android {
    namespace = "com.airplay.tv.audio"
    compileSdk = 36
    defaultConfig { minSdk = 23 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        // Pure-JVM unit tests for the RTP/AAC helpers; android.util.Log inside
        // com.airplay.tv.core.Logs is not available on the local JVM.
        unitTests.isReturnDefaultValues = true
    }
}


dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    api(project(":core"))

    testImplementation("junit:junit:4.13.2")
}
