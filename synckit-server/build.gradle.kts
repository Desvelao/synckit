// The server core: a Ktor library each app server calls through `syncServer { }`.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-library`
    `maven-publish`
}

kotlin { jvmToolchain(17) }

dependencies {
    api(project(":synckit-protocol"))
    api(libs.ktor.server.core)
    api(libs.ktor.server.auth)
    api(libs.ktor.server.auth.jwt)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.serialization.json)
    implementation(libs.postgresql)
    implementation(libs.hikari)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(libs.bouncycastle)
    api(libs.logback)
    implementation(libs.logstash.encoder)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.coroutines.test)
}

tasks.processResources {
    val v = project.version.toString()
    inputs.property("version", v)
    filesMatching("synckit-build.properties") { expand("version" to v) }
}

tasks.test {
    useJUnitPlatform()
    maxParallelForks = 1
}

java { withSourcesJar() }
publishing {
    publications { create<MavenPublication>("maven") { from(components["java"]) } }
}
