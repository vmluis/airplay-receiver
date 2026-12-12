pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "AirPlayReceiverTV"
include(":app", ":core", ":network", ":discovery", ":protocol", ":video", ":audio",
        ":renderer", ":imageprocessing", ":capture", ":performance", ":settings", ":ui", ":testing")
