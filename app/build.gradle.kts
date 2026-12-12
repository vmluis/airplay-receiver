import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing: keystore path and passwords can come from the environment (CI/secret
// manager) or from the local keystore/release.properties (never versioned, see .gitignore).
val keystoreFile = System.getenv("AIRPLAY_KEYSTORE_FILE")?.let { file(it) }
    ?: rootProject.file("keystore/release.jks")
val keystorePropertiesFile = rootProject.file("keystore/release.properties")
val releaseSigningAvailable = keystoreFile.exists() &&
    (System.getenv("AIRPLAY_KEYSTORE_PASSWORD") != null || keystorePropertiesFile.exists())

android {
    namespace = "com.airplay.tv.app"

    compileSdk = 36

    defaultConfig {
        applicationId = "com.airplay.tv"
        minSdk = 23
        targetSdk = 34
        versionCode = 5
        versionName = "1.1.2"
    }

    if (releaseSigningAvailable) {
        val props = Properties().apply {
            if (keystorePropertiesFile.exists()) keystorePropertiesFile.inputStream().use { load(it) }
        }
        signingConfigs {
            create("release") {
                storeFile = keystoreFile
                storePassword = System.getenv("AIRPLAY_KEYSTORE_PASSWORD") ?: props.getProperty("storePassword")
                keyAlias = System.getenv("AIRPLAY_KEY_ALIAS") ?: props.getProperty("keyAlias")
                keyPassword = System.getenv("AIRPLAY_KEY_PASSWORD") ?: props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        getByName("release") {
            // R8 + resource shrinking for the release artifact; keep rules are in
            // proguard-rules.pro (JNI bridge, plist parser and manifest components).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseSigningAvailable) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        getByName("debug") {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("/META-INF/*.kotlin_module", "META-INF/DEPENDENCIES")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// Hardening (V-17): a release build without a signing configuration used to silently produce an
// unsigned APK. Now any release task fails fast instead, so an unsigned artifact can never be
// published by mistake.
gradle.taskGraph.whenReady {
    val releaseTaskRequested = allTasks.any { task ->
        task.project == project && task.name.contains("Release") &&
            !task.name.startsWith("test") && !task.name.startsWith("lint")
    }
    if (releaseTaskRequested && !releaseSigningAvailable) {
        throw GradleException(
            "Release signing is not configured. Provide keystore/release.jks + " +
                "keystore/release.properties or the AIRPLAY_KEYSTORE_FILE / AIRPLAY_KEYSTORE_PASSWORD / " +
                "AIRPLAY_KEY_ALIAS / AIRPLAY_KEY_PASSWORD environment variables. " +
                "See docs/BUILD_GUIDE.md §9 (keystore custody).",
        )
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":network"))
    implementation(project(":discovery"))
    implementation(project(":protocol"))
    implementation(project(":settings"))
    implementation(project(":ui"))
    implementation(project(":video"))
    implementation(project(":audio"))
    implementation(project(":renderer"))
    implementation(project(":imageprocessing"))
    implementation(project(":capture"))
    implementation(project(":performance"))
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.annotation:annotation:1.9.1")

    testImplementation("junit:junit:4.13.2")
}
