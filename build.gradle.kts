plugins {
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

allprojects {
    group = "dev.synckit"
    version = providers.gradleProperty("synckitVersion").getOrElse("0.1.0-SNAPSHOT")
}

// In the container the build user has no passwd entry, so the JVM's user.home is "?". Robolectric and
// Testcontainers need a writable home; compose sets HOME=/gradle (the cache volume).
subprojects {
    tasks.withType<Test>().configureEach {
        System.getenv("HOME")?.takeIf { it.isNotBlank() }?.let { jvmArgs("-Duser.home=$it") }
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = System.getenv("TEST_VERBOSE") == "true"
        }
    }
}
