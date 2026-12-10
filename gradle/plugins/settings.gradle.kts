@file:Suppress("UnstableApiUsage")
pluginManagement {
  apply(from = "../repositories.settings.gradle.kts")
}
plugins {
  id("com.gradle.develocity") version "4.6.2"
  id("io.github.ben-manes.versions") version "0.67.0"
  id("com.gradle.common-custom-user-data-gradle-plugin") version "2.8.0"
  id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
  repositories {
    gradlePluginPortal()
  }
  versionCatalogs {
    register("libs") {
      from(files("../libs.versions.toml"))
    }
  }
}

enableFeaturePreview("STABLE_CONFIGURATION_CACHE")
apply(from = "../develocity.gradle")
