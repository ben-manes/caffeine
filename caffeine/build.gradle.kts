@file:Suppress("UnstableApiUsage")
import java.time.Year
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

import de.thetaphi.forbiddenapis.gradle.CheckForbiddenApis
import net.ltgt.gradle.errorprone.errorprone
import net.ltgt.gradle.nullaway.nullaway
import org.gradle.api.tasks.PathSensitivity.RELATIVE
import org.gradle.api.tasks.testing.logging.TestLogEvent.STARTED
import org.gradle.kotlin.dsl.fray
import org.gradle.kotlin.dsl.invoke
import org.gradle.plugins.ide.eclipse.model.Library
import org.gradle.plugins.ide.eclipse.model.SourceFolder
import org.gradle.plugins.ide.eclipse.model.Classpath as EclipseClasspath
import org.pastalab.fray.gradle.tasks.PrepareWorkspaceTask

plugins {
  id("org.pastalab.fray.gradle")
  id("info.solidsoft.pitest")
  id("java-library.caffeine")
  id("java-test-fixtures")
  id("jcstress.caffeine")
  id("roseau.caffeine")
  id("jmh.caffeine")
}

sourceSets {
  register("javaPoet") {
    java.srcDir("src/javaPoet/java")
  }
  register("codeGen") {
    java.srcDir(layout.buildDirectory.dir("generated/sources/node"))
    java.srcDir(layout.buildDirectory.dir("generated/sources/local-cache"))
  }
}

val jar = tasks.named<Jar>("jar")
val compileJava = tasks.named("compileJava")
val compileJavaPoetJava = tasks.named("compileJavaPoetJava")
val jammAgent = configurations.register("jammAgent")
val collections4Sources = configurations.register("collections4Sources")
val javaPoetImplementation = configurations.named("javaPoetImplementation")
val javaPoetRuntimeOnly = configurations.named("javaPoetRuntimeOnly")
val osgiBundleElements = configurations.register("osgiBundleElements") {
  configureAsRuntimeOutgoing()
}

artifacts {
  add(osgiBundleElements.name, jar)
}

dependencies {
  api(libs.jspecify)
  api(libs.errorprone.annotations)

  testFixturesApi(libs.truth)
  testFixturesApi(libs.awaitility)
  testFixturesApi(libs.junit.jupiter)
  testFixturesApi(libs.guava.testlib)
  testFixturesApi(libs.infer.annotations)
  testFixturesApi(libs.bundles.slf4j.test)
  testFixturesApi(libs.spotbugs.annotations)

  testFixturesImplementation(libs.jctools)
  testFixturesImplementation(libs.mockito)
  testFixturesImplementation(libs.commons.lang3)
  testFixturesImplementation(libs.junit.platform.launcher)

  testImplementation(sourceSets.named("codeGen").map { it.output })

  collections4Sources(libs.commons.collections4) {
    artifact { classifier = "test-sources" }
  }

  jammAgent(libs.jamm) {
    isTransitive = false
  }

  jmh(libs.jamm)
  jmh(libs.tcache)
  jmh(libs.cache2k)
  jmh(libs.hazelcast)
  jmh(libs.jackrabbit)
  jmh(libs.ascii.table)
  jmh(libs.expiring.map)
  jmh(libs.bundles.coherence)
  jmh(libs.java.`object`.layout)
  jmh(libs.concurrentlinkedhashmap)
  jmh(libs.ehcache3) {
    exclude(group = "org.glassfish.jaxb", module = "jaxb-runtime")
  }

  javaPoetImplementation(libs.guava)
  javaPoetImplementation(libs.javapoet)
  javaPoetImplementation(libs.jspecify)
  javaPoetImplementation(libs.commons.lang3)
  javaPoetImplementation(libs.spotbugs.annotations)

  javaPoetRuntimeOnly(libs.google.java.format)

  pitest(libs.pitest)
  pitest(libs.pitest.junit5)
}

configurations.configureEach {
  resolutionStrategy {
    if (java.toolchain.languageVersion.get().asInt() < 17) {
      force("${libs.eclipse.collections.testutils.get().module}:12.0.0")
      force("${libs.ehcache3.get().module}:3.11.1")
    }
  }
}

val compileCodeGenJava = tasks.named<JavaCompile>("compileCodeGenJava") {
  classpath = files(sourceSets.named("main").map { it.runtimeClasspath + it.output })
  inputs.files(compileJava.map { it.outputs.files })
    .withPathSensitivity(RELATIVE)

  options.apply {
    compilerArgs.remove("-parameters")
    isDebug = false

    errorprone {
      disable("FieldMissingNullable")
      disable("MissingOverride")
      disable("IdentifierName")
      disable("Varifier")
      disable("Var")
      nullaway.disable()
    }
  }
}

val generateLocalCaches = tasks.register<JavaExec>("generateLocalCaches") {
  codeGenerationTask("LocalCache", "local-cache")
}

val generateNodes = tasks.register<JavaExec>("generateNodes") {
  codeGenerationTask("Node", "node")
}

private fun JavaExec.codeGenerationTask(generator: String, directory: String) {
  mainClass = "com.github.benmanes.caffeine.cache.${generator}FactoryGenerator"
  val outputDir = layout.buildDirectory.dir("generated/sources/$directory")
  classpath(sourceSets.named("javaPoet").map { it.runtimeClasspath })
  argumentProviders.add(object : CommandLineArgumentProvider {
    @get:Internal
    val outputDirectory: Provider<Directory> = outputDir
    override fun asArguments() = listOf(outputDirectory.get().asFile.absolutePath)
  })
  inputs.files(compileJavaPoetJava.map { it.outputs.files })
    .withPathSensitivity(RELATIVE)
  inputs.property("year", providers.provider { Year.now(ZoneId.of("America/Los_Angeles")) })
  outputs.cacheIf { true }
  outputs.dir(outputDir)
}

tasks.named<JavaCompile>("compileJava").configure {
  inputs.files(tasks.named<JavaExec>("generateLocalCaches").map { it.outputs.files })
    .withPathSensitivity(RELATIVE)
  inputs.files(tasks.named<JavaExec>("generateNodes").map { it.outputs.files })
    .withPathSensitivity(RELATIVE)
  finalizedBy(compileCodeGenJava)
  options.apply {
    compilerArgs.addAll(listOf("-Xlint:-auxiliaryclass", "-Xlint:-exports"))
  }
}

tasks.named<JavaCompile>("compileTestJava").configure {
  inputs.files(compileCodeGenJava.map { it.outputs.files })
    .withPathSensitivity(RELATIVE)
  inputs.files(jar.map { it.outputs.files })
    .withPathSensitivity(RELATIVE)
}

tasks.withType<JavaCompile>().configureEach {
  if (name.contains("Test") && name.contains("Java")) {
    options.apply {
      compilerArgs.add("-Xlint:-auxiliaryclass")
    }
  }
}

tasks.named<JavaCompile>("compileJmhJava").configure {
  options.apply {
    compilerArgs.add("-Xlint:-classfile")
  }
}

tasks.named<PrepareWorkspaceTask>("jlink").configure {
  val frayJava = javaToolchains.launcherFor {
    languageVersion = JavaLanguageVersion.of(25)
    vendor = JvmVendorSpec.AMAZON
  }
  originalJdkPath = frayJava.map { it.metadata.installationPath.asFile.absolutePath }
}

fray.testTask = "frayTest"

pitest {
  fun fqcn(name: String) = "com.github.benmanes.caffeine.cache.$name"

  // Scoped to self-contained data structure classes with focused standalone tests.
  // BoundedLocalCache / UnboundedLocalCache are intentionally excluded because the
  // @CacheSpec parameterized test suite makes PIT's main process OOM during coverage
  // collection regardless of heap size.
  // PIT matches binary names. Include nested classes and the other implementations in each file.
  targetClasses = setOf(
    fqcn("AbstractLinkedDeque*"), fqcn("Async"), fqcn("Async\$*"),
    fqcn("BaseMpscLinkedArrayQueue*"), fqcn("BBHeader*"), fqcn("BoundedBuffer*"),
    fqcn("Caffeine"), fqcn("CaffeineSpec"), fqcn("DisabledFuture"), fqcn("DisabledScheduler"),
    fqcn("ExecutorServiceScheduler"), fqcn("FrequencySketch"), fqcn("GuardedScheduler"),
    fqcn("Interned"), fqcn("Interner"), fqcn("MpscChunkedArrayQueue*"),
    fqcn("MpscGrowableArrayQueue"), fqcn("Pacer"), fqcn("Scheduler"), fqcn("StripedBuffer"),
    fqcn("StrongInterner"), fqcn("SystemScheduler"), fqcn("TimerWheel*"), fqcn("WeakInterner"),
    fqcn("WindowClimber*"))
  targetTests = setOf(fqcn("AsyncTest"), fqcn("BoundedBufferTest"),
    fqcn("CaffeineSpecTest"), fqcn("CaffeineTest"), fqcn("FrequencySketchTest"),
    fqcn("InternerTest"), fqcn("LinkedDequeTest"), fqcn("MpscGrowableArrayQueueTest"),
    fqcn("PacerTest"), fqcn("SchedulerTest"), fqcn("StripedBufferTest"), fqcn("TimerWheelTest"),
    fqcn("WindowClimberTest"))
  threads = Runtime.getRuntime().availableProcessors()
  junit5PluginVersion = libs.versions.pitest.junit5
  pitestVersion = libs.versions.pitest.asProvider()
  timestampedReports = false
}

testing.suites {
  named<JvmTestSuite>("test") {
    dependencies {
      implementation(libs.ycsb) {
        isTransitive = false
      }
      implementation(libs.guava)
      implementation(libs.jazzer)
      implementation(libs.testng)
      implementation(libs.jctools)
      implementation(libs.mockito)
      implementation(libs.picocli)
      implementation(libs.lincheck)
      implementation(libs.awaitility)
      implementation(libs.commons.lang3)
      implementation(libs.guava.testlib)
      implementation(libs.java.`object`.layout)
      implementation(libs.commons.collections4)
      implementation(libs.commons.collections4) {
        artifact { classifier = "tests" }
      }
      implementation.bundle(libs.bundles.slf4j.test)
      implementation(libs.eclipse.collections.testutils)
      implementation.bundle(libs.bundles.osgi.test.compile)

      runtimeOnly.bundle(libs.bundles.osgi.test.runtime)
    }
    targets {
      configureEach {
        testTask.configure {
          classpath = files(sourceSets.named("test").map { it.runtimeClasspath },
            sourceSets.named("codeGen").map { it.runtimeClasspath })
          testClassesDirs = files(sourceSets.named("test").map { it.output.classesDirs })
          jvmArgs("-XX:+UseParallelGC", "--add-opens", "java.base/java.lang=ALL-UNNAMED")

          val testOptions = listOf("implementation", "compute", "keys", "values", "stats")
            .associateWith { providers.gradleProperty(it) }
          inputs.properties(testOptions.filterValues { it.isPresent })
          systemProperties(testOptions.mapValues { it.value.orNull })
          useParallelJUnitJupiter()
        }
      }
      named("test") {
        testTask.configure {
          useJUnitPlatform {
            excludeTags("isolated")
          }
          val shardingOptions = mapOf(
            "shardCount" to providers.gradleProperty("shardCount")
              .map { it.toIntOrNull() }.getOrElse(1).coerceAtLeast(1),
            "shardIndex" to providers.gradleProperty("shardIndex")
              .map { it.toIntOrNull() }.getOrElse(0))
          inputs.properties(shardingOptions)
          systemProperties(shardingOptions)
        }
      }
      register("isolatedTest") {
        testTask.configure {
          useJUnitPlatform {
            includeTags("isolated")
          }
          forkEvery = 1
          maxParallelForks = 1
        }
      }
    }
  }
  register<JvmTestSuite>("apacheTest") {
    dependencies {
      implementation(project())
      implementation(testFixtures(project()))
      implementation(libs.commons.collections4)
      implementation(libs.commons.collections4) {
        artifact { classifier = "tests" }
      }
    }
    targets.configureEach {
      testTask.configure {
        useParallelJUnitJupiter()
      }
    }
  }
  register<JvmTestSuite>("eclipseTest") {
    dependencies {
      implementation(project())
      implementation(testFixtures(project()))
      implementation(libs.eclipse.collections.testutils)
    }
    targets.configureEach {
      testTask.configure {
        useParallelJUnitJupiter()
      }
    }
  }
  register<JvmTestSuite>("frayTest") {
    dependencies {
      implementation(project())
      implementation(libs.fray.junit)
      implementation(testFixtures(project()))
    }
    targets.configureEach {
      testTask.configure {
        incompatibleWithConfigurationCache()
        maxParallelForks = Runtime.getRuntime().availableProcessors()
        val isCompatibleJdk = java.toolchain.languageVersion.map { it.asInt() <= 25 }
        onlyIf { isCompatibleJdk.get() }

        // JaCoCo's runtime locks in each class's first initializer. Under Fray that lock is a
        // scheduling point, so a preempted initializer deadlocks a thread waiting on its class.
        systemProperty("fray.transformation.excludePrefixes", "org.jacoco.")

        // A hung test fails with a dump of every thread instead of outlasting the CI job. Each test
        // runs on a separate thread, since a timeout on its own thread only interrupts it. The dump
        // goes to stdout, which CI keeps out of the reports, so it is logged from its header on.
        systemProperty("junit.jupiter.execution.timeout.default", "10m")
        systemProperty("junit.jupiter.execution.timeout.thread.mode.default", "SEPARATE_THREAD")
        systemProperty("junit.jupiter.execution.timeout.threaddump.enabled", "true")
        val timedOut = ConcurrentHashMap.newKeySet<String>()
        addTestOutputListener { descriptor, event ->
          val test = with(descriptor) { "$className ${parent?.displayName} $displayName" }
          if (event.message.contains(" will be interrupted.")) {
            timedOut.add(test)
          }
          if (test in timedOut) {
            logger.lifecycle(event.message.trimEnd())
          }
        }
      }
    }
  }
  register<JvmTestSuite>("fuzzTest") {
    dependencies {
      implementation(project())
      implementation(libs.truth)
      implementation(libs.jazzer)
      implementation(libs.mockito)
      implementation(testFixtures(project()))
    }
    targets.configureEach {
      testTask.configure {
        maxParallelForks = Runtime.getRuntime().availableProcessors()
        // https://github.com/CodeIntelligenceTesting/jazzer/issues/1035
        if (java.toolchain.languageVersion.get().canCompileOrRun(25)) {
          configure<JacocoTaskExtension> {
            isEnabled = false
          }
        }
        systemProperty("slf4jtest.capture.level", "OFF")
        environment("JAZZER_FUZZ", "1")
        // Jazzer prefers this to each fuzz test's maxDuration, e.g. -PfuzzDuration=1h
        val fuzzDuration = providers.gradleProperty("fuzzDuration")
        if (fuzzDuration.isPresent) {
          inputs.property("fuzzDuration", fuzzDuration)
          environment("JAZZER_MAX_DURATION", fuzzDuration.get())
        }
        failFast = true
        forkEvery = 1
      }
    }
  }
  register<JvmTestSuite>("googleTest") {
    dependencies {
      implementation(project())
      implementation(libs.truth)
      implementation(testFixtures(project()))

      runtimeOnly(libs.junit.jupiter.vintage)
    }
    targets.configureEach {
      testTask.configure {
        useParallelJUnitJupiter()
      }
    }
  }
  register<JvmTestSuite>("moduleTest") {
    dependencies {
      implementation(project())
      implementation(libs.guava)
      runtimeOnly.bundle(libs.bundles.slf4j.nop)
    }
    targets.configureEach {
      testTask.configure {
        useParallelJUnitJupiter()
      }
    }
  }
  register<JvmTestSuite>("jctoolsTest") {
    dependencies {
      implementation(project())
      implementation(libs.truth)
      implementation(libs.jctools)
      implementation(libs.spotbugs.annotations)

      runtimeOnly(libs.junit.jupiter.vintage)
      runtimeOnly.bundle(libs.bundles.slf4j.nop)
    }
    targets.configureEach {
      testTask.configure {
        useParallelJUnitJupiter()
      }
    }
  }
  register<JvmTestSuite>("jsr166Test") {
    dependencies {
      implementation(project())
      implementation(libs.junit)
      implementation(libs.infer.annotations)
      implementation(libs.spotbugs.annotations)

      runtimeOnly(libs.junit.jupiter.vintage)
      runtimeOnly.bundle(libs.bundles.slf4j.nop)
    }
    targets.configureEach {
      testTask.configure {
        useParallelJUnitJupiter()
      }
    }
  }
  register<JvmTestSuite>("lincheckTest") {
    dependencies {
      implementation(project())
      implementation(libs.lincheck)
      implementation(testFixtures(project()))
    }
    targets.configureEach {
      testTask.configure {
        val isEnabled = isEarlyAccess().map { !it }
        testLogging.events(STARTED)
        onlyIf { isEnabled.get() }
        useParallelJUnitJupiter()
        maxHeapSize = "3g"
        failFast = true

        systemProperties(providers.systemPropertiesPrefixedBy("lincheck").get())
        jvmArgs("-XX:+UseParallelGC")

        // https://github.com/JetBrains/lincheck/issues/915
        if (java.toolchain.languageVersion.get().canCompileOrRun(25)) {
          jvmArgs("-XX:-UseCompactObjectHeaders")
        }
      }
    }
  }
  register("openjdkTest", JvmTestSuite::class) {
    dependencies {
      implementation(project())
      implementation(libs.truth)
      implementation(libs.testng)
      implementation(libs.infer.annotations)
      implementation(libs.spotbugs.annotations)

      runtimeOnly(libs.junit.jupiter.testng)
      runtimeOnly.bundle(libs.bundles.slf4j.nop)
    }
    targets.configureEach {
      testTask.configure {
        useParallelJUnitJupiter()
      }
    }
  }
  register<JvmTestSuite>("osgiTest") {
    dependencies {
      implementation(project())
      implementation.bundle(libs.bundles.osgi.test.compile)

      runtimeOnly(libs.junit.jupiter.vintage)
      runtimeOnly.bundle(libs.bundles.slf4j.nop)
      runtimeOnly.bundle(libs.bundles.osgi.test.runtime)
    }
    targets.configureEach {
      testTask.configure {
        useParallelJUnitJupiter()
        val relativeDir = projectDir
        inputs.files(jar.map { it.outputs.files })
          .withPathSensitivity(RELATIVE)
        val jarPath = jar.flatMap { it.archiveFile }.relativePathFrom(relativeDir)
        doFirst { systemProperty("caffeine.osgi.jar", jarPath.get()) }
      }
    }
  }
}

tasks.named<JavaCompile>("compileOpenjdkTestJava").configure {
  options.apply {
    compilerArgs.add("-Xlint:-deprecation")
  }
}

tasks.named<Jar>("jar").configure {
  from(sourceSets.named("main").map { it.output })
  from(sourceSets.named("codeGen").map { it.output })
  inputs.files(compileCodeGenJava.map { it.outputs.files })
    .withPathSensitivity(RELATIVE)
  bundle.bnd(mapOf(
    "Bundle-SymbolicName" to "com.github.ben-manes.caffeine",
    "Import-Package" to "",
    "Export-Package" to listOf(
      "com.github.benmanes.caffeine",
      "com.github.benmanes.caffeine.cache",
      "com.github.benmanes.caffeine.cache.stats").joinToString(",")))
}

tasks.named<Jar>("sourcesJar").configure {
  inputs.files(generateLocalCaches.map { it.outputs.files })
    .withPathSensitivity(RELATIVE)
  inputs.files(generateNodes.map { it.outputs.files })
    .withPathSensitivity(RELATIVE)
  from(sourceSets.named("codeGen").map { it.allSource })
}

tasks.named<Javadoc>("javadoc").configure {
  mustRunAfter(compileCodeGenJava)
}

tasks.named<Javadoc>("testFixturesJavadoc").configure {
  javadocOptions {
    addBooleanOption("Xdoclint:all,-missing", true)
  }
}

tasks.named<CheckForbiddenApis>("forbiddenApisCodeGen").configure {
  classpath = files(
    sourceSets.named("main").map { it.output },
    sourceSets.named("codeGen").map { it.output })
}

tasks.withType<CheckForbiddenApis>().configureEach {
  bundledSignatures.addAll(when (name) {
    "forbiddenApisJavaPoet", "forbiddenApisJctoolsTest", "forbiddenApisJsr166Test" -> listOf(
      "jdk-deprecated-18", "jdk-internal", "jdk-non-portable", "jdk-reflection", "jdk-unsafe")
    "forbiddenApisOpenjdkTest", "forbiddenApisTestFixtures" -> listOf("jdk-deprecated-18",
      "jdk-internal", "jdk-non-portable", "jdk-unsafe")
    "forbiddenApisTest" -> listOf("jdk-deprecated-18", "jdk-internal", "jdk-non-portable")
    "forbiddenApisJmh" -> listOf("jdk-deprecated-18", "jdk-reflection", "jdk-unsafe")
    else -> listOf("jdk-deprecated-18", "jdk-internal", "jdk-non-portable",
        "jdk-reflection", "jdk-system-out", "jdk-unsafe")
  })
}

tasks.register<JavaExec>("memoryOverhead") {
  group = "Benchmarks"
  description = "Evaluates cache overhead"
  mainClass = "com.github.benmanes.caffeine.cache.MemoryBenchmark"
  systemProperties("jdk.attach.allowAttachSelf" to "true", "jol.tryWithSudo" to "true")
  val javaAgent = jammAgent.map { it.asPath }
  classpath(tasks.named("jmhJar"))
  jvmArgumentProviders.add {
    listOf(
      "--add-opens", "java.base/java.util.concurrent.atomic=ALL-UNNAMED",
      "--add-opens", "java.base/java.util.concurrent.locks=ALL-UNNAMED",
      "--add-opens", "java.base/java.util.concurrent=ALL-UNNAMED",
      "--add-opens", "java.base/java.lang.ref=ALL-UNNAMED",
      "--add-opens", "java.base/java.lang=ALL-UNNAMED",
      "--add-opens", "java.base/java.util=ALL-UNNAMED",
      "-Djdk.attach.allowAttachSelf=true",
      "-XX:+EnableDynamicAgentLoading",
      "-javaagent:${javaAgent.get()}",
      "-XX:+UseCompactObjectHeaders",
      "-Djol.magicFieldOffset=true")
  }
}

tasks.register<Stress>("stress") {
  group = "Verification"
  description = "Executes a stress test"
  mainClass = "com.github.benmanes.caffeine.cache.Stresser"
  inputs.files(tasks.named<JavaCompile>("compileTestJava").map { it.outputs.files })
    .withPathSensitivity(RELATIVE)
  classpath(
    sourceSets.named("codeGen").map { it.runtimeClasspath },
    sourceSets.named("test").map { it.runtimeClasspath })
  outputs.upToDateWhen { false }

  // Use -Pjfr to generate a profile
  if (providers.gradleProperty("jfr").isPresent) {
    val jfr = layout.buildDirectory.file("jfr/stress.jfr")
    jvmArgumentProviders.add {
      val flags = listOf("filename=${jfr.get().asFile.absolutePath}", "settings=profile",
        "jdk.Deoptimization#enabled=true", "jdk.ObjectAllocationSample#enabled=true",
        "jdk.Compilation#enabled=true")
      listOf("-XX:StartFlightRecording=${flags.joinToString(",")}")
    }
    doFirst {
      jfr.get().asFile.parentFile.mkdirs()
    }
    doLast {
      println("Java Flight Recording stored at: ${jfr.get().asFile}")
    }
  }
}

val javaComponent = components["java"] as AdhocComponentWithVariants
javaComponent.withVariantsFromConfiguration(configurations.testFixturesApiElements.get()) {
  skip()
}
javaComponent.withVariantsFromConfiguration(configurations.testFixturesRuntimeElements.get()) {
  skip()
}

eclipse {
  classpath {
    plusConfigurations.add(configurations["javaPoetCompileClasspath"])

    file.whenMerged {
      if (this is EclipseClasspath) {
        val collectionsRegex = ".*collections4.*-tests.jar".toRegex()
        entries.filterIsInstance<Library>()
          .filter { collectionsRegex.matches(it.path) }
          .forEach {
            it.sourcePath = fileReference(
              file(collections4Sources.map { sources -> sources.singleFile }))
          }

        val testRegex = "src/(.*Test|testFixtures)/(java|resources)".toRegex()
        entries.filterIsInstance<SourceFolder>()
          .filter { testRegex.matches(it.path) }
          .forEach {
            it.entryAttributes["test"] = "true"
            it.entryAttributes["module"] = "false"
          }
      }
    }
  }
  synchronizationTasks(generateLocalCaches, generateNodes)
}

idea.module {
  scopes["PROVIDED"]!!["plus"]!!.add(configurations["javaPoetCompileClasspath"])
}

abstract class Stress : JavaExec() {
  @get:Input
  @get:Option(option = "workload", description = "The workload type")
  abstract val operation: Property<String>

  @get:Input
  @get:Option(option = "duration", description = "The run duration (e.g. PT30S)")
  abstract val duration: Property<String>

  init {
    operation.convention("")
    duration.convention("")
    argumentProviders.add {
      buildList {
        if (operation.get().isNotEmpty()) {
          addAll(listOf("--workload", operation.get()))
        }
        if (duration.get().isNotEmpty()) {
          addAll(listOf("--duration", duration.get()))
        }
      }
    }
  }
}
