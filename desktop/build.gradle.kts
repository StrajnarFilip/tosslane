plugins {
    kotlin("jvm")
    kotlin("plugin.compose")
    id("org.jetbrains.compose")
}
kotlin { sourceSets.main { kotlin.srcDir("../ui") } }
dependencies {
    implementation(project(":core"))
    implementation("dev.onvoid.webrtc:webrtc-java:1.0.2") { isTransitive = false }
    val native = if (System.getProperty("os.name").startsWith("Windows")) "windows-x86_64" else "linux-x86_64"
    runtimeOnly("dev.onvoid.webrtc:webrtc-java:1.0.2:$native") { isTransitive = false }
    testImplementation(kotlin("test"))
    implementation("net.java.dev.jna:jna-platform:5.17.0")
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")
}
tasks.register<JavaExec>("run") {
    mainClass.set("lane.MainKt")
    classpath = sourceSets.main.get().runtimeClasspath
    standardInput = System.`in`
}
tasks.register<Sync>("installDist") {
    val libs = configurations.runtimeClasspath.get()
    dependsOn(libs, tasks.jar)
    into(layout.buildDirectory.dir("install/tosslane/lib"))
    from(tasks.jar)
    from(libs) {
        eachFile { name = file.parentFile.parentFile.parentFile.parentFile.name + "-" + name }
    }
}

tasks.withType<Test>().configureEach {
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
}
