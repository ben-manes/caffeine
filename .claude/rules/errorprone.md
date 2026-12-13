---
paths:
  - "**/src/*/java/**"
---

# ErrorProne & NullAway

## Configuration

- The [ErrorProne convention](../../gradle/plugins/src/main/kotlin/quality/errorprone.caffeine.gradle.kts)
  enables ErrorProne and NullAway when `lint=true` and `earlyAccess=false`, the local
  defaults. See [lint settings](gradle-build.md#lint-settings) for CI and `-Werror`.
- NullAway reports **errors** even without `-Werror`. The convention enables
  `jspecifyMode`, `jspecifyExperimental`, `handleTestAssertionLibraries`,
  `checkOptionalEmptiness` and `checkContracts`.
- JSpecify's `@NullMarked` establishes the non-null default in marked scopes. Caffeine
  and Guava mark their modules in `module-info.java`. JCache marks its packages in
  `package-info.java`. Use `@Nullable` where null is intentional.
- In [Caffeine](../../caffeine/build.gradle.kts), `compileCodeGenJava` disables NullAway
  for generated output. The generators themselves (`compileJavaPoetJava`) keep the default.
  The [JMH convention](../../gradle/plugins/src/main/kotlin/analyze/jmh.caffeine.gradle.kts)
  disables ErrorProne for `jmhCompileGeneratedClasses`.

## Common Patterns

- **Lazy initialization** can require `@SuppressWarnings("NullAway.Init")` on the constructor.
  For example, `FrequencySketch` initializes its table in `ensureCapacity()`.
- **Nullable in non-nullable context**: intentional null returns in framework methods (e.g., CHM compute returning null to remove) may need `@SuppressWarnings({"DataFlowIssue", "NullAway"})`
- **Cross-class `@GuardedBy`**: EP doesn't support it (e.g., FrequencySketch guarded by BoundedLocalCache.evictionLock). Don't add cross-class annotations; concurrency tests are the safety net

## Suppressions

- Prefer fixing the warning over suppressing it.
- When suppressing, always combine `DataFlowIssue` and `NullAway` if the issue is a deliberate null assignment
- To intentionally ignore a `@CheckReturnValue` result, annotate the method `@SuppressWarnings("CheckReturnValue")` rather than the `var unused = …` idiom EP suggests — `unused` relies on EP's special-casing of the name, and other static analyzers flag it as a genuine unused variable

## Disabled Checks

The [ErrorProne convention](../../gradle/plugins/src/main/kotlin/quality/errorprone.caffeine.gradle.kts)
lists project-wide exclusions in `disabledChecks()`.
Keep `UnnecessarySemicolon` disabled ([error-prone #5548](https://github.com/google/error-prone/issues/5548)).
`InvalidSnippet` works around [error-prone #6238](https://github.com/google/error-prone/issues/6238).

`disabledRules()` in the same file lists the Refaster exclusions, including selected
immutable collection builders and factories and the JUnit and TestNG migrations to AssertJ.
