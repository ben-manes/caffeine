@file:Suppress("PackageDirectoryMismatch")
import net.ltgt.gradle.errorprone.errorprone
import net.ltgt.gradle.nullaway.nullaway

plugins {
  `java-library`
  id("net.ltgt.nullaway")
  id("net.ltgt.errorprone")
}

// ErrorProne depends on Caffeine, which the caffeine project's own configurations resolve to the
// project itself, so the processor path takes the released jar from a detached configuration
val releasedCaffeine = configurations.detachedConfiguration(
  dependencies.create(libs.caffeine.get())).apply { isTransitive = false }

sourceSets.configureEach {
  configurations.named(annotationProcessorConfigurationName) {
    exclude(group = libs.caffeine.get().group)
    dependencies.add(project.dependencies.create(project.files(releasedCaffeine)))
  }
}

dependencies {
  errorprone(libs.nullaway)
  errorprone(libs.errorprone)
  errorprone(libs.errorprone.mockito)
  errorprone(libs.bundles.errorprone.support)
}

tasks.withType<JavaCompile>().configureEach {
  options.apply {
    errorprone {
      enabled = isEarlyAccess().zip(isLintEnabled()) { earlyAccess, lint -> !earlyAccess && lint }
      allDisabledChecksAsWarnings = true
      allSuggestionsAsWarnings = true

      errorproneArgs.add(buildString {
        append("-XepOpt:Refaster:NamePattern=^")
        disabledRules().forEach { rule ->
          append("(?!")
          append(rule)
          append(".*)")
        }
        append(".*")
      })
      disabledChecks().forEach { disable(it) }

      nullaway {
        if (java.toolchain.languageVersion.get().canCompileOrRun(17)) {
          annotatedPackages.add("org.junit.jupiter")
        }
        annotatedPackages.add("com.github.benmanes.caffeine")
        annotatedPackages.add("com.google.common")
        annotatedPackages.add("com.google.inject")
        jspecifyUnrecognizedAnnotationLocation { error() }
        requireExplicitNullMarking { error() }
        handleTestAssertionLibraries = true
        checkOptionalEmptiness = true
        jspecifyExperimental = true
        suggestSuppressions = true
        checkContracts = true
        jspecifyMode = true
        error()
      }
    }
  }
}

private fun disabledChecks() = listOf(
  "AddNullMarkedToClass",
  "AssignmentExpression",
  "AvoidObjectArrays",
  "CannotMockMethod",
  "ConstantNaming",
  "InvalidSnippet", // https://github.com/google/error-prone/issues/6238
  "IsInstanceLambdaUsage",
  "Java8ApiChecker",
  "LexicographicalAnnotationListing",
  "MissingSummary",
  "MultipleTopLevelClasses",
  "PatternMatchingInstanceof",
  "RedundantNullCheck",
  "ReferenceEquality",
  "Slf4jLoggerDeclaration",
  "StatementSwitchToExpressionSwitch",
  "StaticImport",
  "SuppressWarningsWithoutExplanation",
  "TraditionalJavadocToMarkdown",
  "UngroupedOverloads",
  "UnnecessarySemicolon",
)
@Suppress("CanConvertToMultiDollarString")
private fun disabledRules() = listOf(
  "ImmutableListRules\\\$ImmutableListBuilder",
  "ImmutableListRules\\\$ImmutableListOf\\d*",
  "ImmutableMapRules\\\$ImmutableMapBuilder",
  "ImmutableMapRules\\\$ImmutableMapOf\\d*",
  "ImmutableSetMultimapRules\\\$ImmutableSetMultimapBuilder",
  "ImmutableSetRules\\\$ImmutableSetOf\\d*",
  "ImmutableTableRules\\\$ImmutableTableBuilder",
  "JUnitToAssertJRules",
  "MapRules",
  "NullRules\\\$RequireNonNullElse",
  "PreconditionsRules",
  "TestNGToAssertJRules"
)
