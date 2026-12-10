// Client conformance suite: language-neutral JSON scenarios (src/main/resources/scenarios) run by a
// reference client that only uses the OpenAPI DTOs. Run against a live server: make conformance.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-library`
}

kotlin { jvmToolchain(17) }

dependencies {
    api(project(":synckit-protocol"))
    testImplementation(kotlin("test-junit5"))
}

// Not part of `test`/`check`: it needs a running server (CONFORMANCE_URL).
tasks.test { enabled = false }
val conformanceTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Runs the conformance scenarios against CONFORMANCE_URL"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    outputs.upToDateWhen { false }
    listOf("CONFORMANCE_URL", "CONFORMANCE_TYPE", "CONFORMANCE_INVITE").forEach { k -> System.getenv(k)?.let { environment(k, it) } }
}
