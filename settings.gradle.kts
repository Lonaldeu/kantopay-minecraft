pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://maven.fabricmc.net/")           // fabric-loom
        maven("https://maven.neoforged.net/releases/") // net.neoforged.moddev
        maven("https://maven.minecraftforge.net/")     // net.minecraftforge.gradle
    }
}

// NeoForge's toolchain runner needs a JDK matching the game's own Java (17 for 1.20.4,
// 21 for 1.20.5 - 1.21.x), not the JDK 25 that runs the build. This lets Gradle download
// the missing one into its cache instead of failing with "Cannot find a Java installation".
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "KantoPay Plugin"

// Shared core (:common) plus platform adapters.
// mod-common is a shared source directory compiled by fabric, neoforge, and forge.
include("common", "spigot", "velocity", "fabric", "neoforge", "forge")
