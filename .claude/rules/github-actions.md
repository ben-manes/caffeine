---
paths:
  - ".github/workflows/**"
  - ".github/actions/**"
  - ".github/actionlint.yml"
---

# GitHub Actions

Use `$/` for same-repository action references, as required by zizmor's `self-repository` rule.
Until [actionlint #711](https://github.com/rhysd/actionlint/issues/711) is supported in CI,
`.github/actionlint.yml` ignores only the missing-ref diagnostic for `run-gradle` and
`run-benchmark`. Remove the ignore when upgrading to a version that supports this syntax.
The ignore does not add action input or output validation for these references.

## Gradle cache writers

`run-gradle` restores the Gradle user home read-only by default. Only Build's Compile
job and Static analysis for Java's ErrorProne job opt into saving it after
`resolveExternalDependencies assemble`. Other jobs remain read-only, including the
direct dependency-submission actions. The warm-up jobs run on Linux-X64, so ARM/macOS
jobs and separate-root examples may need extra dependency downloads on each run.

`setup-gradle` can fall back to another job's most recently saved cache. A long-running
job on an older commit can therefore displace the current compile cache in fallback
selection. Keep cache writes in the dependency warm-up jobs. This setting controls
GitHub Actions cache persistence, not Develocity's remote task-output cache.

## Qodana

The Qodana CLI runs the linter in a container that receives none of the runner's environment and
mounts only the checkout and Qodana's own cache and results directories. A step's `env:` reaches
only the CLI, so the action's `env-vars-to-linter` names what the container's Gradle import must
see: `CI`, which adds the Maven Central mirror, and `ORG_GRADLE_PROJECT_lint`. A JDK or Gradle home
set up on the runner goes unused.
