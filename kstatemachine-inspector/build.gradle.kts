plugins {
    alias(libs.plugins.kotlin.multiplatform)
    id("org.jetbrains.dokka")
    alias(libs.plugins.maven.publish) // must be applied after dokka
    id("org.jetbrains.kotlinx.kover")
}

group = rootProject.group
version = rootProject.version

/** Library version available at runtime, sent to the viewer in the handshake */
val generateBuildInfo by tasks.registering {
    val outputDir = layout.buildDirectory.dir("generated/buildInfo/kotlin")
    val libraryVersion = project.version.toString()
    inputs.property("version", libraryVersion)
    outputs.dir(outputDir)
    doLast {
        val file = outputDir.get().file("ru/nsk/kstatemachine/inspector/BuildInfo.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            |package ru.nsk.kstatemachine.inspector
            |
            |internal object BuildInfo {
            |    const val LIBRARY_VERSION = "$libraryVersion"
            |}
            |""".trimMargin()
        )
    }
}

kotlin {
    jvmToolchain(libs.versions.jdk.get().toInt())
    sourceSets.all {
        languageSettings.apply {
            optIn("ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi")
            optIn("ru.nsk.kstatemachine.trace.format.ExperimentalTraceFormatApi")
            languageVersion = libs.versions.kotlin.language.get()
            apiVersion = libs.versions.kotlin.language.get()
        }
    }

    // JVM (and Android, which uses the JVM artifact) only for now
    jvm {}

    sourceSets {
        jvmMain {
            kotlin.srcDir(generateBuildInfo)
            dependencies {
                api(project(":kstatemachine-serialization"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.ktor.client.cio)
                implementation(libs.ktor.client.websockets)
            }
        }
    }
}
