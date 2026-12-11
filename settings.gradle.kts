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

rootProject.name = "MelbourneTrainPlanner"
include(":routing", ":gtfs")

// The Android app needs the Android SDK. Without one (for example on a PC where you only
// want the routing tests and the command-line check), skip it.
val localProps = file("local.properties").takeIf { it.exists() }?.readText().orEmpty()
val hasAndroidSdk = System.getenv("ANDROID_HOME") != null ||
    System.getenv("ANDROID_SDK_ROOT") != null ||
    Regex("""(?m)^\s*sdk\.dir\s*=""").containsMatchIn(localProps)
if (hasAndroidSdk) include(":app") else println("No Android SDK found: building routing and gtfs only")
