pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/")
        maven("https://maven.kikugie.dev/releases")
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("dev.kikugie.stonecutter") version "0.9.6"
}

rootProject.name = "meshy"

stonecutter {
    create(rootProject) {
        fun target(mc: String, vararg loaders: String) {
            for (loader in loaders) {
                version("$mc-$loader", mc).buildscript("build.$loader.gradle")
            }
        }
        target("26.4", "fabric")
        vcsVersion = "26.4-fabric"
    }
}
