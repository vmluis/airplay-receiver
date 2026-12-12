plugins {
    id("com.android.library")
}

android {
    namespace = "com.airplay.tv.protocol"
    compileSdk = 36
    ndkVersion = "29.0.14206865"
    defaultConfig {
        minSdk = 23
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.1.2"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        // Pure-JVM unit tests only; android.util.Log in com.airplay.tv.core.Logs is
        // not available on the local JVM, so let stub calls return default values.
        unitTests.isReturnDefaultValues = true
    }
}


dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    api(project(":core"))
    api(project(":network"))
    implementation(project(":discovery"))
    implementation("com.googlecode.plist:dd-plist:1.31")

    testImplementation("junit:junit:4.13.2")
}
