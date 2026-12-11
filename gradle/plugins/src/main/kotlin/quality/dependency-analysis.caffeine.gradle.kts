@file:Suppress("PackageDirectoryMismatch")
import com.autonomousapps.tasks.ResolveExternalDependenciesTask

plugins {
  id("errorprone.caffeine")
  id("com.autonomousapps.dependency-analysis")
}

tasks.withType<ResolveExternalDependenciesTask>().configureEach {
  dependsOn(gradle.includedBuild("plugins").task(":resolveExternalDependencies"))
}
