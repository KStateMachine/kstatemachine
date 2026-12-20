plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotest)
    id("org.jetbrains.kotlinx.kover")
}

group = rootProject.group
version = rootProject.version

kotlin {
    jvmToolchain(libs.versions.jdk.get().toInt())
    jvm {
        testRuns["test"].executionTask.configure {
            useJUnitPlatform()
        }
    }

    sourceSets {
        all {
            languageSettings.optIn("ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi")
            languageSettings.optIn("ru.nsk.kstatemachine.trace.format.ExperimentalTraceFormatApi")
        }
        commonTest {
            dependencies {
                implementation(project(":kstatemachine-coroutines"))
                implementation(project(":kstatemachine-serialization"))

                implementation(libs.kotest.assertions.core)
                implementation(libs.kotest.framework.engine)
            }
        }
        jvmTest {
            dependencies {
                implementation(libs.kotest.runner.junit5)
                implementation(libs.mockk)
                implementation(project(":kstatemachine-inspector"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.ktor.server.cio)
                implementation(libs.ktor.server.websockets)
            }
        }
    }
}

dependencies {
    kover(project(":kstatemachine"))
    kover(project(":kstatemachine-coroutines"))
    kover(project(":kstatemachine-serialization"))
    kover(project(":kstatemachine-trace-format"))
    kover(project(":kstatemachine-inspector"))
}

kover.reports.verify.rule {
    minBound(88)
}
