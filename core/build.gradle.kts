plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
}
kotlin {
    jvm { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    sourceSets {
        commonMain.dependencies {
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
        }
        jvmMain.dependencies {
            implementation("org.bouncycastle:bctls-jdk18on:1.87")
            implementation("org.jmdns:jmdns:3.6.5")
            implementation("org.slf4j:slf4j-nop:2.0.17")
            api("com.google.zxing:core:3.5.4")
            api("org.jsoup:jsoup:1.21.2")
        }
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}
