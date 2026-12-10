// The tiny seam app code talks to. The offline flavor depends on this module only (no network code,
// no INTERNET permission); the sync flavor gets the real implementation from synckit-android.
plugins {
    alias(libs.plugins.kotlin.jvm)
    `maven-publish`
}

kotlin { jvmToolchain(17) }

dependencies {
    testImplementation(kotlin("test"))
    testImplementation(libs.coroutines.test)
}

tasks.test { useJUnitPlatform() }

java { withSourcesJar() }
publishing {
    publications { create<MavenPublication>("maven") { from(components["java"]) } }
}
