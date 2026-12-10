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
rootProject.name = "synckit"

include(
    ":synckit-protocol",
    ":synckit-gateway",
    ":synckit-server",
    ":synckit-conformance",
    ":examples:demo-server",
)

// The Android library needs an Android SDK. It is skipped where there is none (server-only builds, the
// server Docker image) or when -Psynckit.android=false is passed.
val androidWanted = providers.gradleProperty("synckit.android").orNull?.toBoolean()
    ?: (System.getenv("ANDROID_HOME") != null || System.getenv("ANDROID_SDK_ROOT") != null ||
        file("local.properties").exists())
if (androidWanted) include(":synckit-android", ":synckit-android-ui")
