---
paths:
  - "caffeine/src/javaPoet/**"
  - "caffeine/build/generated/**"
  - "caffeine/src/main/java/com/github/benmanes/caffeine/cache/NodeFactory.java"
---

# Code Generation

- Node classes (PS.java, PW.java, PSAWMW.java, etc.) are generated — never edit them directly
- Generators live in `caffeine/src/javaPoet/java/com/github/benmanes/caffeine/cache/`
- Node naming: P=strong key, F=weak key, S=strong value, W=weak value, D=soft value
- Feature suffixes: A=access-time, W=write-time, R=refresh, MS=unweighted eviction and MW=weighted
  eviction (nodes)
- `NodeFactory.getClassName` rebuilds node class names at run time, so it must match the
  generator's encoding. A rename also updates the `reflect-config.json` in `examples/graal-native`
- The names are internal and may change in any release. Don't keep or shape one for the GraalVM
  native-image configurations that list it ([ruling](../docs/ruled-out.md#code-generation))
- Async eviction requires mutable node weights even with `maximumSize`, so nodes cannot take a
  size bound to mean unweighted entries; a synchronous singleton weigher omits per-node weight
  fields. Preserve these accounting requirements when specializing the node generator.
- `Node` has constant getters, no-op setters, and throwing defaults. Match consumer feature
  gates to runtime factory selection and inherited overrides; a missing override can expose a
  silent default as well as an exception. `BoundedLocalCacheTest.node_unsupported` and
  `node_ignored` pin the base behavior.
- To regenerate: `./gradlew :caffeine:generateNodes`
- The `AddKey`, `AddValue`, `AddExpiration`, `AddMaximum`, `AddDeques`, `AddHealth` classes each add one feature dimension to nodes
- Policy state and padded counters live directly in `BoundedLocalCache` and `BLCHeader`, gated by
  feature flags in `ReadMostlyHeader`.
- Hill-climber state is not generated: it lives in plain fields on the
  package-private `WindowClimber`, reached directly from `BoundedLocalCache`
- `NodeContext.FieldAccess.DIRECT` emits ordinary Java field access using the field's
  declared semantics. `PLAIN` and `OPAQUE` instead select explicit VarHandle modes.
