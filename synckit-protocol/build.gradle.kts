// The protocol DTOs are generated from openapi.yaml (the source of truth) with openapi-generator's
// `kotlin` generator, models only, using kotlinx.serialization. The generator runs as a plain
// JavaExec task so it does not depend on Gradle plugin compatibility.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `maven-publish`
}

kotlin { jvmToolchain(17) }

val openapiGenerator: Configuration by configurations.creating
val spec = layout.projectDirectory.file("openapi.yaml")
val generatedDir = layout.buildDirectory.dir("generated/openapi")

dependencies {
    openapiGenerator(libs.openapi.generator.cli)
    api(libs.serialization.json)
    testImplementation(kotlin("test"))
}

val openApiValidate by tasks.registering(JavaExec::class) {
    group = "openapi"
    description = "Validates openapi.yaml"
    classpath = openapiGenerator
    mainClass.set("org.openapitools.codegen.OpenAPIGenerator")
    inputs.file(spec)
    args("validate", "--recommend", "-i", spec.asFile.path)
}

val openApiGenerate by tasks.registering(JavaExec::class) {
    group = "openapi"
    description = "Generates the Kotlin DTOs from openapi.yaml"
    classpath = openapiGenerator
    mainClass.set("org.openapitools.codegen.OpenAPIGenerator")
    inputs.file(spec)
    outputs.dir(generatedDir)
    doFirst { generatedDir.get().asFile.deleteRecursively() }
    args(
        "generate",
        "-i", spec.asFile.path,
        "-g", "kotlin",
        "-o", generatedDir.get().asFile.path,
        "--global-property", "models,modelDocs=false,modelTests=false",
        "--model-package", "dev.synckit.protocol.model",
        "--schema-mappings", "Fields=kotlinx.serialization.json.JsonObject",
        "--name-mappings", "size=size",
        "--additional-properties", listOf(
            "serializationLibrary=kotlinx_serialization",
            "enumPropertyNaming=UPPERCASE",
            "sourceFolder=src/main/kotlin",
            "omitGradleWrapper=true",
            "nullableReturnType=false",
        ).joinToString(","),
    )
}

sourceSets.main { kotlin.srcDir(generatedDir.map { it.dir("src/main/kotlin") }) }
tasks.named("compileKotlin") { dependsOn(openApiGenerate) }
tasks.matching { it.name == "sourcesJar" || it.name == "kotlinSourcesJar" }.configureEach { dependsOn(openApiGenerate) }
tasks.test { useJUnitPlatform() }

java { withSourcesJar() }
publishing {
    publications { create<MavenPublication>("maven") { from(components["java"]) } }
}
