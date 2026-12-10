pluginManagement { repositories { mavenCentral(); google(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { mavenCentral(); google() } }
rootProject.name = "TossLane"
include(":core", ":desktop")
if (!providers.gradleProperty("desktopOnly").isPresent) include(":android")
