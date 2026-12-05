@file:Suppress("PackageDirectoryMismatch", "UnstableApiUsage")
import org.gradle.api.tasks.PathSensitivity.RELATIVE
import net.ltgt.gradle.errorprone.errorprone

plugins {
  id("java-library.caffeine")
}

val jcstress = sourceSets.register("jcstress") {
  java.srcDir("src/jcstress/java")
}

val jcstressImplementation = configurations.named("jcstressImplementation")
val jcstressRuntimeClasspath = configurations.named("jcstressRuntimeClasspath")
val jcstressAnnotationProcessor = configurations.named("jcstressAnnotationProcessor")

dependencies {
  jcstressAnnotationProcessor(libs.jcstress)

  jcstressImplementation(libs.jcstress)
  jcstressImplementation(libs.jspecify)
  jcstressImplementation(libs.spotbugs.annotations)
  jcstressImplementation(libs.errorprone.annotations)
  jcstressImplementation(files(tasks.jar.map { it.archiveFile }))
}

val compileJcstressJava = tasks.named<JavaCompile>("compileJcstressJava") {
  options.apply {
    compilerArgs.add("-Xlint:-processing")
    errorprone {
      disable("MissingJavadoc")
      excludedPaths = ".*_jcstress.*"
    }
  }
}

val jcstressJar = tasks.register<Jar>("jcstressJar") {
  archiveClassifier.set("jcstress")
  from(jcstress.map { it.output })
}

tasks.register<JCStress>("jcstress") {
  group = "Verification"
  description = "JCStress tests"
  classpath(jcstressRuntimeClasspath, jcstressJar.map { it.archiveFile })
  inputs.files(compileJcstressJava.map { it.outputs.files },
      jcstressJar.map { it.archiveFile }, tasks.jar.map { it.archiveFile })
    .withPathSensitivity(RELATIVE)
  val javaVersion = java.toolchain.languageVersion.map { it.asInt() }
  jvmArgumentProviders.add {
    if (javaVersion.get() >= 25) listOf("-XX:+UseCompactObjectHeaders") else emptyList()
  }
  javaLauncher = javaToolchains.launcherFor {
    vendor = java.toolchain.vendor
    implementation = java.toolchain.implementation
    languageVersion = java.toolchain.languageVersion
    nativeImageCapable = java.toolchain.nativeImageCapable
  }
}

eclipse.classpath {
  plusConfigurations.add(configurations["jcstressCompileClasspath"])
}

@CacheableTask
abstract class JCStress : JavaExec() {
  @get:Input @get:Optional
  @get:Option(option = "mode", description = "[sanity, quick, default, tough, stress]")
  abstract val mode: Property<String>
  @get:Input @get:Optional
  @get:Option(option = "time", description = "Time per test iteration (milliseconds)")
  abstract val time: Property<String>
  @get:Input @get:Optional
  @get:Option(option = "iterations", description = "Iterations per test")
  abstract val iterations: Property<String>
  @get:Input @get:Optional
  @get:Option(option = "tests", description = "The tests to execute")
  abstract val testNames: Property<String>
  @get:OutputDirectory
  val outputDir: Provider<Directory> = project.layout.buildDirectory.dir("jcstress")

  init {
    jvmArgs("-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI", "-XX:-RestrictContended")
    workingDir(outputDir.map { it.asFile })
    mainClass = "org.openjdk.jcstress.Main"
    argumentProviders.add(object : CommandLineArgumentProvider {
      @get:Internal val resultsDir: Provider<Directory> = outputDir
      override fun asArguments(): Iterable<String> = buildList {
        if (iterations.isPresent) {
          addAll(listOf("-iters", iterations.get().replace("[_,]".toRegex(), "")))
        }
        if (time.isPresent) {
          addAll(listOf("-time", time.get().replace("[_,]".toRegex(), "")))
        }
        if (testNames.isPresent) {
          addAll(listOf("-t", testNames.get()))
        }
        if (mode.isPresent) {
          addAll(listOf("-m", mode.get()))
        }
        addAll(listOf("-r", resultsDir.get().asFile.resolve("results").path))
      }
    })
    doFirst {
      outputDir.get().asFile.mkdirs()
    }
  }
}
