---
paths:
  - "gradle/**"
  - "*/build.gradle.kts"
  - "build.gradle.kts"
  - "settings.gradle.kts"
---

# Gradle Build Conventions

## Build Cache Relocatability (critical — PR #1947)

Every `inputs.files()` on task outputs MUST have `.withPathSensitivity(PathSensitivity.RELATIVE)`.
Without it, absolute paths leak into cache keys, breaking cache reuse across machines.

Common patterns that break relocatability:
- `inputs.files(otherTask.outputs.files)` — add `.withPathSensitivity(RELATIVE)`
- Resolving file paths at configuration time (e.g., in Javadoc options) — defer to
  `doFirst` blocks so paths are only resolved at execution time
- `inputs.files(downloadTask.map { it.outputs.files })` — add `.withPathSensitivity(RELATIVE)`

A lambda `argumentProviders.add { ... }` / `jvmArgumentProviders.add { ... }` (incl. `Test`
tasks) enters the cache key without its arguments: Gradle does not fingerprint the lambda's
`asArguments()`, so an absolute path there leaves the key relocatable, and a changed argument
reuses the old output (two checkout roots and two argument values shared one key on Gradle 9.8).
Where an argument affects the output, use a typed `CommandLineArgumentProvider` with value args
`@get:Input` and `@get:Internal` on a path whose content is tracked elsewhere (`outputs.dir()` or
an input `@Classpath`).

## Publishing

`com.gradleup.nmcp` (on each published project, via `publish.caffeine`) exposes its publications
as a variant; `com.gradleup.nmcp.aggregation` (on the root) collects them and uploads a bundle to
the Central Portal. `publishAggregationToCentralPortal` releases and
`publishAggregationToCentralSnapshots` publishes snapshots. Credentials arrive as
`ORG_GRADLE_PROJECT_centralPortalUsername` / `...Password`.

To see what a release would contain, `nmcpZipAggregation` builds the upload itself, an
intermediate step of `publishAggregationToCentralPortal`, into `build/nmcp/zip/aggregation.zip`;
`nmcpPublishAggregationToMavenLocal` installs the same files for a consuming build to resolve.
Pass `-Pversion.release=true` for the released coordinates rather than a snapshot.

Publishing tasks, including `Sign`, support configuration cache reuse. Gradle encrypts
the cache entry, including any in-memory PGP key it captures.

Two non-default settings, both deliberate:

- `allowDuplicateProjectNames` — the root project is also named `caffeine`. It contributes no
  publication and carries no group, so there is no module identity to collide with `:caffeine`,
  which is what nmcp's check actually guards against (gradle/gradle#36167)
- `publishAllChecksums` — nmcp defaults to a leaner set that omits `.sha256`. The releases on
  Central carry md5/sha1/sha256/sha512 for every artifact, so this keeps parity

`.asc` signatures and sigstore `.sigstore.json` files need no wiring. Both attach to the
publication as a `DerivedMavenArtifact`, which any `PublishToMavenRepository` writes out, and
nmcp stages through an ordinary Gradle `maven` repository. A derived artifact is absent from
`publication.artifacts`, so listing that property is not a way to check for them. Signing runs
locally when `ORG_GRADLE_PROJECT_signingKey` / `...KeyId` / `...Password` are set, which is worth
doing before a release, as `signing.setRequired { false }` means an unsigned bundle builds
silently. Sigstore is gated on `ACTIONS_ID_TOKEN_REQUEST_URL` and so is reachable only in CI.

The release job runs harden-runner with `egress-policy: audit` on purpose: a `block` list that
missed an endpoint would fail a release whose tag is immutable, while `publish-snapshot` can block
because the next push retries a failed snapshot. The signing and Central secrets are repository
secrets, not environment-scoped; the workflows are guarded against compromised actions, and an
unsigned bundle cannot be published, since the Portal's validation requires the `.asc` files.

`run-gradle` sets `verify-signature: true` on its Temurin steps, since setup-java otherwise only
warns when the check fails. The checksum it always verifies comes from the same API as the download
link, while the key ships with the pinned action. The action rejects the input for other
distributions. If Adoptium rotates its key, those steps fail until the action is updated or
`verify-signature-public-key` names the new one.

Central carries `.asc.md5` and friends for releases up to 3.2.4 that the Portal will not
reproduce. Gradle never generated them; the OSSRH staging API synthesized them server-side.

## Project Version

`base.caffeine` sets an unset project version from `version.major`, `version.minor`, and
`version.patch` in `gradle.properties`. It appends `-SNAPSHOT` unless the build is given
`-Pversion.release=true`, which `release.yml` passes.

## Isolated Projects

The build logic is Isolated Projects clean; keep it that way. Check with

```bash
./gradlew help --isolated-projects -Dorg.gradle.isolated-projects.diagnostics=true
```

Without the diagnostics flag the build stops at the first violation. `help` only configures what
it needs, so a lazily-configured violation (a Javadoc or analysis task) hides until a wider graph
is requested — re-check with `--dry-run` over the module `build`, `javadoc`, `roseau`, `ecj`, and
`jacocoFullReport` tasks.

A project may not read another project's model. The replacements:

- `allprojects`/`subprojects` from the root — move the body into a convention plugin that each
  project applies (`base.caffeine` covers all of them), or `gradle.lifecycle.beforeProject` in
  settings
- `rootProject.layout.projectDirectory` — `isolated.rootProject.projectDirectory`
- Another project's tasks, extensions, or output directories — publish a consumable variant on
  the producer and resolve it on the consumer (see `selectsCoverageData` and
  `selectsJavadocDirectory` in `ConfigurationExtensions.kt`)
- Ordering against another project's tasks — `mustRunAfter` a resolvable configuration whose
  artifacts are `builtBy` those tasks. Ordering against a task *path* works too, but a lifecycle
  task only orders when it is itself in the graph, which is rarely what you want

**The root project must not share `group:name` with a subproject.** It carries no `group` for
this reason (`java-library.caffeine` sets it, `base.caffeine` does not). When the root resolves a
graph containing `project(":caffeine")`, matching coordinates make module conflict resolution
collapse the dependency onto the root — the failure reads as a variant-ambiguity error listing
only the dependency-analysis plugin's variants, which is the tell that the java variants were
never candidates. Because the root's coordinates fed it, `sonar.projectKey` is pinned explicitly;
changing it renames the SonarCloud project. Nmcp guards against the same hazard by project name,
which is why the aggregation sets `allowDuplicateProjectNames`.

Aggregation across projects goes through `jacoco-report-aggregation` rather than reaching into
the covered projects. Its `aggregateCodeCoverageReportResults` resolves with no attributes, which
the dependency-analysis plugin's seven extra consumable variants make ambiguous, so the build
requests a runtime jar on it explicitly. `executionData` stays a `fileTree` glob rather than the
plugin's resolved coverage data: CI runs `jacocoFullReport` over `.exec` files unpacked from the
sharded test jobs and must not re-run the tests.

Still blocked upstream, both at their latest release: `org.sonarqube` (`allprojects`) and
`org.pastalab.fray.gradle` (`rootProject.layout.buildDirectory`, `FrayPlugin.kt`). Isolated
Projects cannot be enabled until both move, so clearing one buys nothing.

Applying them conditionally on the requested task names is the obvious workaround, and it is a bad
trade for fray: the `frayTest` suite is registered by the build, not the plugin, so an invocation
that misses the condition runs it without instrumentation and passes green. That is the silent
skip the suite exists to prevent. Sonar fails loudly instead (no such task), but on its own it
leaves fray, so there is nothing to gain. Wait for upstream.

## Develocity

Caffeine has a free Develocity license for build cache analysis and optimization.
Build validation experiments verify cache relocatability.

## Source Sets

Beyond standard `main`/`test`, the build uses custom source sets:
- `javaPoet` — code generators (must compile before `generateNodes`/`generateLocalCaches`)
- `codeGen` — generated output (compiled after generation, included in main jar)
- `frayTest`, `fuzzTest`, `lincheckTest`, etc. — specialized test suites

## Configuration Cache

Enabled by default (`org.gradle.configuration-cache=true`). Some tasks are incompatible:
`frayTest`, `jmh`, `jmhReport`, `coverallsJacoco`.

## Lint settings

[ProjectExtensions.kt](../../gradle/plugins/src/main/kotlin/ProjectExtensions.kt) defaults
`lint` to `true` and `earlyAccess` to `false`. `isCI()` checks whether the `CI` environment
variable is present.

- [ErrorProne and NullAway](errorprone.md) require lint and a build with `earlyAccess=false`.
- [The Java library convention](../../gradle/plugins/src/main/kotlin/lifecycle/java-library.caffeine.gradle.kts)
  adds `-Werror` when both CI and lint are active, including on early-access builds.
  `-Plint=false` turns off ErrorProne, NullAway and `-Werror`. Javac still receives
  `-Xlint:all`, subject to task-specific exclusions.

The [run-gradle action](../../.github/actions/run-gradle/action.yml) defaults `lint` to
`false` and passes it as `ORG_GRADLE_PROJECT_lint` only to its own Gradle invocation.
The [ErrorProne job](../../.github/workflows/analysis.yml) opts in on JDK 27.
Commands run in separate steps after setup use Gradle's defaults unless overridden.
For example, [Reproducibility](../../.github/scripts/checkBuildReproducibility.sh) runs
with lint enabled. [Early-access tests](../../.github/workflows/build-ea.yml) set
`-PearlyAccess=true`, leaving `-Werror` active while disabling ErrorProne and NullAway.

The ErrorProne job is not a required status check (the branch rulesets require Test Results,
Coverage, PMD, and Spotbugs) and cannot be a `needs:` edge across workflows, so an ErrorProne
failure does not block a merge. All four are bound to the GitHub Actions jobs. Code scanning also
posts a `PMD` check, but it fails only on new alerts at its error threshold, and PMD's SARIF
reports priorities 3-5 as warnings and notes, so binding the requirement to it would pass most
violations.

**Keep the [Build workflow](../../.github/workflows/build.yml) compile job and test shards
on the same `lint` setting.** They use `lint=false` so the shards can reuse the compile
job's output. Changing the compiler arguments changes the `JavaCompile` cache key.
Changing just one side forces the shards to recompile.

## BouncyCastle module alignment

The `bc*-jdk18on` modules (`bcprov`, `bcpkix`, `bcutil`) are one release train and MUST
resolve to the same version — mixing them fails at runtime with a bare algorithm name
(e.g. `id_MLKEM768_RSA2048_SHA3_256` from bcprov 1.85's new composite-KEM registry that an
older bcpkix/bcutil can't map). All three are pinned to `bouncycastle-jdk18on` via the
`constraints` bundle so a Renovate bump moves them together. The trap: we consume only
`bcprov` directly, but `bcpkix`/`bcutil` arrive transitively (e.g. sigstore-java on
`sigstoreClientClasspath`) — constraining `bcprov` alone silently skews the signing classpath.
Verify with `dependencyInsight --configuration sigstoreClientClasspath --dependency org.bouncycastle`.

**An aggregation scope must be added to `base.caffeine`'s `ignored` list.** The pin goes on every
declarable configuration, and a resolvable configuration that extends one inherits it. When that
configuration asks for something other than a library (`Category=verification` for `coverageData`,
`Category=documentation` for `caffeineJavadocDirectory`), no external module can answer, and
`dependencyUpdates` — which the root runs with `checkConstraints = true` across every project —
reports the whole bundle as "Failed to determine the latest version". The report is the only
symptom; resolution itself is unaffected, so this surfaces nowhere else.

Use *constraints*, not a BOM `platform()`, for this. `base.caffeine` applies the pin to every
declarable configuration, and a platform is a real dependency — adding one suppresses
`Configuration.defaultDependencies`, which is how the sigstore plugin injects sigstore-java into
`sigstoreClientClasspath` (and how PMD/SpotBugs/etc. inject their tools). A blanket platform
silently empties those classpaths; `constraints.add` doesn't count as a declared dependency, so
defaults still fire. (`bc-jdk18on-bom` covers the whole family, but can't be used this way here.)
