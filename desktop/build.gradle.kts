plugins {
    kotlin("jvm")
    kotlin("plugin.compose")
    id("org.jetbrains.compose")
}
kotlin { sourceSets.main { kotlin.srcDir("../ui") } }
dependencies {
    implementation(project(":core"))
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
