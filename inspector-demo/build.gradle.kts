import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation

/**
 * Demo app for tracing and the live inspector, not published.
 * Run: ./gradlew :inspector-demo:runJvm --args="--help"
 */
plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

group = rootProject.group
version = rootProject.version

kotlin {
    jvmToolchain(libs.versions.jdk.get().toInt())
    sourceSets.all {
        languageSettings.optIn("ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi")
    }
    jvm {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        binaries {
            executable(KotlinCompilation.MAIN_COMPILATION_NAME) {
                mainClass.set("ru.nsk.kstatemachine.demo.MainKt")
            }
        }
    }

    sourceSets {
        jvmMain {
            dependencies {
                implementation(project(":kstatemachine-coroutines"))
                implementation(project(":kstatemachine-serialization"))
                implementation(project(":kstatemachine-inspector"))
                implementation(libs.kotlinx.coroutines.core)
                runtimeOnly(libs.slf4j.nop)
            }
        }
    }
}

// the console reads commands from stdin
tasks.withType<JavaExec>().configureEach { standardInput = System.`in` }
