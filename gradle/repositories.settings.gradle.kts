// Each settings file applies this from its pluginManagement block, so that on CI the mirror of
// Maven Central comes before the plugin portal and before the build's own dependency repository
if (providers.environmentVariable("CI").isPresent) {
  listOf(pluginManagement.repositories, dependencyResolutionManagement.repositories).forEach {
    it.maven {
      name = "googleMavenCentralMirror"
      url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
      mavenContent { releasesOnly() }
    }
  }
}
pluginManagement.repositories.gradlePluginPortal()

// The coveralls plugin's POM points to module metadata that the plugin portal lacks, and the portal
// forwards that request to Maven Central, whose rate limit then fails a cold resolution
fun RepositoryHandler.coverallsFromPom() = exclusiveContent {
  forRepository {
    maven {
      name = "coverallsJacocoPlugin"
      url = uri("https://plugins.gradle.org/m2/")
      metadataSources {
        mavenPom()
        ignoreGradleMetadataRedirection()
      }
    }
  }
  filter { includeModule("com.github.nbaztec", "coveralls-jacoco-gradle-plugin") }
}

pluginManagement.repositories.coverallsFromPom()
dependencyResolutionManagement.repositories.coverallsFromPom()
