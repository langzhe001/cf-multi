pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
// Gradle 9.3.1 / AGP 9.1.0 / Kotlin 2.4.0 / JDK 17 aligned unit (sibling-proven). Do not bump alone.
plugins {
    id("com.android.application") version "9.1.0" apply false
    id("org.jetbrains.kotlin.android") version "2.4.0" apply false
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "cf-multi-native"
include(":app")
