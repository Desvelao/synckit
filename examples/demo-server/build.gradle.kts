// A tiny app server on synckit: what PriceTracker's or Garage Manager's server looks like.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

kotlin { jvmToolchain(17) }

application {
    mainClass.set("dev.synckit.demo.MainKt")
    applicationName = "demo-server"
}

dependencies {
    implementation(project(":synckit-server"))
}

tasks.named<JavaExec>("run") {
    // `make dev` passes the dev environment through compose; keep logs readable.
    environment("LOG_FORMAT", System.getenv("LOG_FORMAT") ?: "text")
}
