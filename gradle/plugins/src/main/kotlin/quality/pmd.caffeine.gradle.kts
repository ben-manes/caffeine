@file:Suppress("PackageDirectoryMismatch")
plugins {
  `java-library`
  pmd
}

dependencies {
  pmd(libs.bundles.pmd)
  pmdAux(javaToolchains.launcherFor(java.toolchain)
    .map { it.metadata.installationPath.files("lib/jrt-fs.jar") })
}

pmd {
  ruleSets = emptyList()
  toolVersion = libs.versions.pmd.get()
  ruleSetConfig = resources.text.fromFile(
    isolated.rootProject.projectDirectory.file("gradle/config/pmd/rulesSets.xml"))
}

tasks.register("pmd") {
  group = "PMD"
  description = "Run all PMD checks."
  dependsOn(tasks.withType<Pmd>())
}

tasks.withType<Pmd>().configureEach {
  val isEnabled = providers.gradleProperty("pmd")
  onlyIf { isEnabled.isPresent }
  group = "PMD"
  reports {
    xml.required = false
    html.required = true
    sarif.required = isCI()
  }

  if (name.contains("Test")) {
    ruleSetConfig = resources.text.fromFile(
      isolated.rootProject.projectDirectory.file("gradle/config/pmd/rulesSets-test.xml"))
  }
}
