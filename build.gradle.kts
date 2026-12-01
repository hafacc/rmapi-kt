// Plugin versions for every subproject: `lib` (rmapi-kt, the Rust core as a Kotlin
// Multiplatform library for the JVM and Android) and `testing` (a fake account for tests).
plugins {
    kotlin("jvm") version "2.4.21" apply false
    kotlin("multiplatform") version "2.4.10" apply false
    kotlin("plugin.serialization") version "2.4.21" apply false
    id("com.android.kotlin.multiplatform.library") version "9.4.1" apply false
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
    id("io.gitlab.arturbosch.detekt") version "1.23.8" apply false
    id("org.jetbrains.dokka") version "2.2.0" apply false
    id("org.jetbrains.kotlinx.kover") version "0.9.11" apply false
    id("ru.vyarus.animalsniffer") version "2.0.1" apply false
}
