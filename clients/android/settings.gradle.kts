// Freefall for Android: a voice and screen agent that acts on this phone
// through an accessibility service. No third-party libraries: Android's own
// APIs, HttpURLConnection and org.json.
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
rootProject.name = "freefall-android"
include(":app")
