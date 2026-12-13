# JSR-107 (JCache) Conformance Reference

Sources, audit methods, and standing rulings for the `jcache/` adapter. Read the relevant topic
before raising a finding; these conclusions preserve accepted behavior and resolved defects.
Provider comparisons are recorded evidence, not a substitute for checking current source.

## Sources and method

Use the JSR-107 1.1.1 specification and API javadoc. The 1.0 PDF predates changes to
`getCacheNames` iterator behavior, typed `getCache(String)`, and iteration over expired entries.
Compare the 1.1.1 API javadoc before relying on older text; the specification's revision history
records no 1.1 behavior change.

- [JSR landing page](https://jcp.org/en/jsr/detail?id=107)
- [Specification](https://docs.google.com/document/d/1ijduF_tmHvBaUS7VBBU2ZN8_eEBiFaXXg9OI0_ZxCrA/edit)
- Local `cache-api-*-sources.jar`: `javax/cache/**` javadoc and package documentation.
- [Reference implementation](https://github.com/jsr107/RI), version 1.1.1 sources:
  `https://repo1.maven.org/maven2/org/jsr107/ri/cache-ri-impl/1.1.1/cache-ri-impl-1.1.1-sources.jar`.

Fetch the spec as needed into the assigned workspace (`$W` under `.local/`). Do not bundle it.
Cite section or javadoc names because exports reflow.

```bash
SPEC_DOC=1ijduF_tmHvBaUS7VBBU2ZN8_eEBiFaXXg9OI0_ZxCrA
curl -fsSL "https://docs.google.com/document/d/$SPEC_DOC/export?format=txt" -o "${W:?}/jsr107_spec.txt"
```

For an ambiguous behavior, read the spec, inspect what the TCK actually asserts, compare the RI
and at least three other providers, then check Caffeine's sibling paths. Explicit spec wording
outweighs RI behavior; the RI helps resolve ambiguity but has documented bugs. Preserve TCK
interoperability where its assertions are stricter than 1.1.1, and record the distinction.
Use the other providers to check whether the RI is an outlier. When providers split, favor the
spec text and RI interpretation and record the differing results.
Source comments and search summaries are not verified behavior. In particular, prior summaries
reversed Ehcache 3 and Coherence's synchronous listener exception handling.

| Area | Spec section / API | RI source |
|---|---|---|
| Expiry | Expiry Policies; `ExpiryPolicy` method table | `RICache`, `RICachedValue` |
| Events and filters | Cache Entry Listeners; `CacheEntryListener`, `javax.cache.event` | `RICacheEventDispatcher`, `RICacheEntryEvent`, `RICacheEntryEventFilteringIterator` |
| Counters and timing | Statistics Effects of Cache Operations; `CacheStatisticsMXBean` | `RICacheStatisticsMXBean`, counter call sites in `RICache` |
| Loader and writer | Integration; `CacheLoader`, `CacheWriter` | `RICache.writeCacheEntry`, `deleteCacheEntry`, batch calls |
| Entry processors | Entry Processors; `MutableEntry`, `EntryProcessorResult` | `EntryProcessorEntry`, `MutableEntryOperation` |
| Copying | Store-By-Value and Store-By-Reference | `RISerializingInternalConverter`, `RIReferenceInternalConverter` |
| Configuration | Configuration; factories and type enforcement | `RICache`, configuration classes |
| Lifecycle and JMX | Caching Providers; CacheManager/Cache close contracts | `RICacheManager`, `RICachingProvider`, `RICacheMXBean` |

The spec's Annotations section (CDI/Spring) is outside this adapter's scope. The audit skill's
A–N matrix covers the remaining surface. Expiry, events, statistics, integration, and processors
need event/statistic assertions: the TCK often checks only final contents. Do not infer that an
operation's expiry-event column of “No” forbids an independently timed expiry notification.
For statistics, check the operation table as well as broad counter definitions: a read-through
get is a miss, not a put; `clear` differs from `removeAll`; expiry has no dedicated MXBean counter.

### Provider source map

Fetch individual files or shallow-clone small modules. Locate current paths before citing them;
Hazelcast, Infinispan, and Coherence are large enough that a full clone is usually unnecessary.

| Provider repository | JCache expiry entry point |
|---|---|
| `cache2k/cache2k` | `TouchyJCacheAdapter`, `ExpiryPolicyAdapter.calculateExpiryTime`, `durationToTicks` |
| `oracle/coherence` | `coherence-jcache/.../localcache/LocalCache`, `JCacheEntryMetaInf.modified`, `LocalCacheValue.updateInternalValue` |
| `ehcache/ehcache-jcache` (Ehcache 2) | `JCache.setTimeTo` |
| `ehcache/ehcache3` | `Eh107Cache`, `Eh107Expiry` |
| `hazelcast/hazelcast` | `AbstractCacheRecordStore.updateRecord` |
| `infinispan/infinispan` | `jcache/commons/.../AbstractJCache.put` / `replace` |

Find other domains' writer, MXBean, listener, and copier classes in the same modules. Trace
delivery as well as publication: Coherence's UPDATED notification comes through a backing-map
listener, not an explicit event call in `put`. Distinguish local and partitioned variants.

### Validation pattern

Run `:jcache:test` and `:jcache:tckTest` for conformance changes. The latter unpacks tests into
`jcache/build/tck/org/jsr107/tck/`; its `cache-tests-1.1.1-test-sources.jar` is also in the Gradle
cache. Read `CacheExpiryTest` and `CacheMBStatisticsBeanTest` assertions, not just test names.
`CacheLoaderTest.shouldPropagateExceptionUsingGet` and `shouldPropagateExceptionUsingLoadAll`
assert the `CacheLoaderException` wrapping 1.1.1 still requires;
`CacheMBStatisticsBeanTest.testIterateAndRemove` pins iterator hit/removal accounting.

Use a parameterized parity test when sibling operations should agree on events, counters, and
contents. Examples: `JCacheCreationExpiryTest.writeOp_absent_zeroCreationExpiry` and
`JCacheUpdateExpiryTest.writeOp_present_zeroUpdateExpiry`. Establish the expected direction from
the contract first; an existing sibling can itself be wrong. Add a pin only where siblings diverge
or the TCK is silent on an outcome a caller or listener acts on; the TCK's per-operation checks
count as pins, and statistics vectors or event and processor tables for behavior recorded here are
not added for completeness.

## Expiry

### Zero expiry

Creation and update have different contracts. `getExpiryForCreation() == Duration.ZERO` means
the entry is not added; zero update expiry means it is updated and immediately expires.

| Case | Store | Operation event | Put count | Writer |
|---|---|---|---|---|
| Zero creation | Suppressed | No CREATED; EXPIRED carries the new value | None | Still runs |
| Zero update | Store immediately expired | UPDATED, then independently timed EXPIRED | Counted | Runs before commit |

Do not suppress the writer on zero creation. It persists the caller's write intent even though
the cache stores nothing, matching `RICache.writeCacheEntry` before creation-expiry evaluation.
Do not substitute the prior value or null in its EXPIRED event: that would hide disposal of the
new value from resource-tracking listeners. A read-through load under zero creation expiry follows
the same rule: `get`, `getAll` and a processor's `getValue` publish EXPIRED for the loaded value
and count no eviction. The RI publishes it from `invoke` and `loadAll`, but `RICache.getValue`
returns null silently for `get` and `getAll`.

Recorded creation-path comparison, from source on 2026-08-29:

| Provider | Writer before expiry guard | `putIfAbsent` result | Put counted | EXPIRED |
|---|---|---|---|---|
| RI | yes | false | no | yes |
| Coherence | yes | false | no | no |
| Caffeine | yes | false | no | yes |
| Ehcache 2 | suppressed | true | unverified | unverified |
| Hazelcast | suppressed | unverified | no | no |
| Infinispan | below adapter; inconclusive | unverified | no | unverified |
| cache2k | delegated to core; inconclusive | unverified | unverified | unverified |

The RI and Coherence have comments suggesting suppression that disagree with their writer/event
call order; trace the implementation. `CacheMBStatisticsBeanTest.testExpiryOnCreation` pins zero
puts for `put`/`putAll`; `CacheExpiryTest.expire_whenCreated` discards `putIfAbsent`'s result.
Caffeine records a miss for an absent zero-creation `putIfAbsent`, following the statistics
table's prior-presence rule and `getAndPut`; the RI incorrectly derives a hit from `false`.
Pin: `JCacheCreationExpiryTest.putIfAbsent_absent_zeroCreationExpiry_recordsMissNotHit`.

Recorded zero-update comparison:

| Behavior | UPDATED / put counted | Providers |
|---|---|---|
| Store immediately expired | yes / yes | RI, Coherence |
| Remove or suppress | no / no | Infinispan, Ehcache 2, Hazelcast, cache2k |

Measured cells: Ehcache 3.12.0 splits by path (`put`, `invoke` and `loadAll(replace)` store and
publish UPDATED then EXPIRED; `getAndPut`, `putAll`, both `replace` forms and `getAndReplace`
publish REMOVED for the old value); cache2k 2.6.1 publishes EXPIRED for the old value and counts no
put; Infinispan 16.2.3 publishes REMOVED and calls `writer.delete`. Hazelcast 5.7.0 hung on the
scenario, so its row keeps the recorded reading. `put` and `loadAll(keys, true)` over a present key
publish the same events as each other in every provider: the RI 1.1.1 publishes UPDATED with no
EXPIRED, Coherence CE 26.04 and Ehcache 3 UPDATED then EXPIRED for the new value, cache2k EXPIRED
for the old value and Infinispan REMOVED for it. Caffeine's refresh reload, which has no spec
counterpart, publishes UPDATED then EXPIRED as `loadAll(keys, true)` does. Pin:
`CacheLoaderTest.reload_zeroExpiry_publishesUpdatedThenExpired`.

cache2k maps a zero update expiry to `ExpiryTimeValues.NOW` (`ExpiryPolicyAdapter.durationToTicks`),
and core's `EntryAction.checkKeepOrRemove` removes an entry expiring `NOW`.

Caffeine follows the first behavior because the spec distinguishes creation from update and the
RI agrees. All put/replace/invoke siblings gate suppression on creation only
(`expirable == null`). `CacheExpiryTest.expire_whenModified` checks only absence afterward, so
both behaviors pass. The parity tests above check the missing event/statistic distinction.

### Policy defaults

- Creation returning null or throwing, a checked exception included, yields eternal expiry
  (`Long.MAX_VALUE`), consistently in `CacheProxy` and `JCacheLoaderAdapter`. Null creation is
  implementation-defined; the RI would NPE. The normal CREATED/put effects still occur. Pin for a
  checked throw: `CacheProxyTest.put_expiryThrowsCheckedException_storesWithDefaultExpiry`. The
  adapter catches `Exception`, so an `Error` propagates; RI, Ehcache 3, Infinispan, and Coherence
  catch `Throwable` around expiry calls, Hazelcast catches `Exception`, and cache2k does not catch.
  Each write consults the policy before it publishes the attempted write's event, counts its put
  or, in the put family, publishes an expired prior's EXPIRED, so the `Error` leaves no event for
  the aborted write, the order Hazelcast and cache2k use. `invoke` instead publishes an expired
  prior's EXPIRED before its processor and commits that removal if anything throws (see
  [entry processors](#entry-processors)). Pins:
  `JCacheCombinedExpiryTest.*_expired_creationExpiryError_expiresOnce` and
  `JCacheUpdateExpiryTest.writeOp_present_updateExpiryError_publishesNoUpdate`.
- Update/access returning null or throwing leaves expiry unchanged. The loader helper takes a
  `created` flag; reload translates the update `Long.MIN_VALUE` sentinel to the old wrapper's
  deadline. Do not turn a finite deadline eternal or log an NPE for an ordinary null update.
  Pins: `CacheLoaderTest.reload_nullUpdateExpiry_keepsExpiration` and
  `reload_updateExpiryFailure_keepsExpiration`.
- Expiration counts in `CacheEvictions`, whether discovered lazily or through native EXPIRED
  removal. RI, Ehcache 3, cache2k, and Hazelcast exclude it, but the spec is ambiguous and offers
  no expiry counter. This accepted choice makes expiry visible to dashboards; do not remove it
  for ecosystem parity.
- An expired entry found by remove/getAndRemove/removeAll emits EXPIRED and an eviction, not
  REMOVED and a removal, and `containsKey` reaps one the same way where the RI only tests the
  deadline. The RI set overload disagrees with its own single-key/no-argument paths.
  TCK pins: `CacheExpiryTest.testCacheStatisticsRemoveAll` and
  `testCacheStatisticsRemoveAllNoneExpired`; the expired set-overload pairing is pinned by
  `JCacheCombinedExpiryTest.removeAll_setOverload_expired`.

### Deadline conversion

`ExpirableToExpiry` subtracts in milliseconds, then converts the remaining duration once.
The wrapper deadline and ticker share an arbitrary origin. Converting the absolute deadline to
nanoseconds first saturates near the signed-long horizon: at `Long.MAX_VALUE - 100`, a one-minute
deadline formerly became 100 ns. The lazy `Expirable.hasExpired` gate was correct; the native
timer was the affected mirror. Custom tickers can reach this boundary, and
`JCacheFixture.START_TIME` exercises the full long range.

Keep millisecond granularity (the native timer may fire up to about 1 ms later), core's
`MAXIMUM_EXPIRY` clamp, and call-site `Math.max(0L, ...)` handling of expire-now. Keep the ticker
read rather than using core's `currentTime`: dropping it was reverted because auto-increment
tickers shift observed times. Pin: `JCacheExpiryTest.nativeDeadline_nearNanosecondSaturation`.

Loader creation expiry uses the same ±1 correction as write/access expiry when a finite deadline
collides with sentinel `0` or `Long.MAX_VALUE`. Pins:
`CacheLoaderTest.load_adjustedTimeSentinelZero` / `load_adjustedTimeSentinelMax`.

The millisecond deadlines and their sentinels (`0` expire-now, `Long.MIN_VALUE` unchanged) assume a
clock that neither reads below zero nor crosses the signed wrap, and durations far below
`Long.MAX_VALUE` milliseconds. The eternal deadline is the same boundary: at a clock below zero an
unguarded `hasExpired` wraps it into expired, so an eternal replacement or an in-place renewal to
eternal seen by `removeExpired`'s re-check is removed. These boundaries are accepted without a fix.
The recorded witnesses used custom boundary tickers; `System.nanoTime` documents that its values may
be negative, so the system ticker can also read below zero, at a frequency that is unmeasured.
JCache cannot express a lazy expiry below a millisecond: `Duration` rejects smaller units, and
`TypesafeConfigurator` reads a configured duration in milliseconds, so a smaller one becomes
`Duration.ZERO`.

### Access expiry

`getAccessExpireTime` evaluates the policy; `adjustAccessExpireTime` writes the resulting deadline
to the held wrapper. Only lock-free reads call `setVariableExpiration` to update the
native timer by key, after writing the wrapper: any core read re-derives the native deadline from
the wrapper through `ExpirableToExpiry`, so one landing between the two writes would otherwise
restore the older deadline. Pin: `JCacheAccessExpiryTest.get_concurrentRead_extendsNativeExpiration`.
Writes already refresh the native timer through core's `expireAfterUpdate`, including a
same-wrapper return. Calling policy `setExpiresAfter` inside their compute violates the policy
API's atomic-scope restriction and can enter maintenance while holding a bin lock.
Read-path anchors: `getAndFilterExpiredEntries`, `EntryIterator.hasNext`, and
`LoadingCacheProxy.getOrLoad`.

An access whose millisecond deadline equals the wrapper's writes neither the wrapper nor the native
timer. `getExpiryForAccess()` is still called once per access, which the TCK counts, and
`Duration.getAdjustedTime` is millisecond arithmetic, so the skipped writes are unobservable.
Rewriting them made every hit take the node's lock and queue a write-buffer task through
`setExpiresAfter`. Under `AccessedExpiryPolicy` on 8 threads a hit cost ~2.2 us, and ~0.2 us with
the skip. Pin: `JCacheAccessExpiryTest.get_sameMillisecond_keepsNativeExpiration`.
A hit whose extension exceeds the 1s tolerance still queues that task, so while the write buffer is
full, as during the accepted bin-blocking stall (a slow read-through load holding a bin that an
eviction waits on under the eviction lock), it waits on that lock like a write. At two CPUs, a
256-slot buffer, with equal-hash keys, cached reads stopped for 15-17s of 30. Accepted: having core
reschedule only a shortening keeps the hit off the lock, but leaves `oldest()` and `youngest()` up
to one duration stale for an extended entry and drops a direct extension's reorder, a cost to every
user for the adapter; skipping the adapter's native update would let the timer expire the entry at
its old deadline.

A replacement between a read and its by-key timer update can receive the old read's native deadline.
The old wrapper alone receives the timestamp, so a replacement that keeps the old deadline loses
that read's effect. Under the standard policies that is only an extension, `AccessedExpiryPolicy`
included: `getExpiryForAccess()` is parameterless, and Accessed/Touched use the same access and
creation duration. A custom access duration shorter than creation can cause early native eviction
and EXPIRED for the replacement, and with an update that keeps the lifetime, the replacement keeps
the deadline from before the read and is served past the shortened one (582 to 7,351 of 50,000
tickets in a racing repro). Core's variable expiration does the same, since `tryExpireAfterRead`
skips a value that was replaced. Carrying the read's deadline to the replacement lock-free would
double the wrapper, from 24 to 48 bytes. This race is accepted; do not add a bin lock or identity
guard to every access-expiry read.

`get` and `getAll` are happen-before, so a read whose captured wrapper has expired removes it only
by identity and continues with a live replacement that the removal kept: a key replaced before the
captured deadline was never absent. The removal also rechecks the captured wrapper's deadline at
the read's clock, so a wrapper that another read extended meanwhile is kept as well, `containsKey`'s
removal included. `LoadingCacheProxy.getOrLoad` reaches the same answer by looking the key up again.
That lookup can find a concurrent insertion or replacement and return it without another
`ExpiryPolicy.getExpiryForAccess()` call, as can `getAll`'s lookup of initially missing keys.
Without a vendor expiration, `ExpirableToExpiry` mirrors the wrapper's stored creation/update
deadline, and core's computation re-reads its clock under the entry's lock, so the lookup never
returns a replacement that expired while it waited. With a vendor expiration nothing mirrors the
JCache deadline, and the lookup can return a wrapper that another read stored and that expired
during the wait for the key's bin: with colliding keys and a 1 s policy, reads returned values
3.5-3.9 s old after waiting about 7 s. Each was live during the call, as is the value of a read
preempted after its check, and core's `getAll` likewise returns present entries after its bulk
load. Skipping this one access adjustment, and that expiry, are accepted read-through races. Do
not add a special expired-wrapper recovery fix for the same miss-then-insertion pattern. Pinned by
`CacheProxyTest.getLoading_replacedBeforeExpiry_skipsAccessExpiry`, with
`get_replacedBeforeExpiry_appliesAccessExpiry` as the plain-read control.

`getAll` judges its batch at one clock read, kept across the waits for an entry's lock that
`setExpiresAfter` and an expired wrapper's removal can take. When another caller holds a key's
lock (a write-through `put`, an `invoke`), a later key in the batch can be returned after it
expired during the wait and after a concurrent `get` saw it expire. Each such entry was live and
unchanged when the call began, the same window core's `getAll` has across its bulk load, so it is
accepted; re-reading the clock after each wait would still leave the keys visited before it.
`containsKey` and `EntryIterator.hasNext` are last-value and may still skip it. A read whose thread
stalls across its own deadline between the two writes still loses its extension, because
`setExpiresAfter` refuses an expired node; closing that needs the per-read key lock declined above.
The reverse ordering is the same accepted race from the other side: `removeExpired`'s
`computeIfPresent` re-reads the wrapper's volatile deadline at removal time, so a renewal already
written before that check runs is respected and the removal backs off. But if the check has
already passed and unlinked the wrapper before the renewal's write lands, that write reaches an
object no longer reachable from the map — a lost update, not a stale read, since the renewing
`get` already returned its value at the linearizable point before the removal. Closing this needs
the same declined per-read key lock.
Pinned by `CacheProxyTest.get_replacedBeforeExpiry`, `getAll_replacedBeforeExpiry`,
`containsKey_extendedBeforeExpiry`, `get_extendedBeforeExpiry`, and `getAll_extendedBeforeExpiry`.

An accepted timestamp-race report combined zero access expiry, an eternal entry, and a concurrent
processor READ to produce `EntryProcessorException`. Its `postProcess` path predates pre-processor
expiry reconciliation and is not a current reproducer; the lock-free boundary remains intentional.

The iterator stamps access expiry in `hasNext()` when staging the entry. Deferring to `next()`
widens its expiry hole or makes `hasNext()` promise an unavailable entry; the iterator contract
already allows `next()` to return null after expiry. Calling `hasNext()` without `next()` extends
one entry's deadline, an accepted cost. TCK: `CacheExpiryTest.iteratorNextShouldCallGetExpiryForAccessedEntry`.

`CacheProxy.get` always takes a fresh `ticker.read()` to derive the clock it checks `hasExpired`
against. `LoadingCacheProxy.getOrLoad` instead reuses the statistics start timestamp
(`nanosToMillis((start == 0L) ? ticker.read() : start)`) when statistics are enabled, so enabling
statistics changes which reading its expiry check uses while `get`'s is unaffected. This is
intentional-enough, not a bug: the reused stamp is taken earlier in the method, so it can only
make the check see an *older* clock, which can only judge an entry live that a fresh read might
have judged expired — expiration is a maximum lifetime, and both readings satisfy that. The
`compute`-based writes, `remove(K,V)` and `replace(K,V,V)` included, read the clock inside the
remapping function instead. A stamp taken before the compute is older by the wait for the entry's
lock, so it would judge an entry that expired during the wait as live and date a mismatch's access
deadline from before the wait. Pinned by `JCacheAccessExpiryTest.removeConditionally_mismatchAfterLockWait`
and `replaceConditionally_mismatchAfterLockWait`.

## Native extensions

Returning the same wrapper from a query still reaches core's native-write metadata. Failed
`putIfAbsent` (including keep-existing loadAll), a NONE-action processor, and eternal-policy
failed conditional writes/processor READ can reset native write time and cancel refresh. Thus
polling may defer vendor `refresh.after-write` or eager native TTL. This is accepted: JCache
expiry comes from `ExpiryPolicy`, while those Caffeine settings are optional extensions.

`containsKey` probes with `getIfPresentQuietly`, as keep-existing `loadAll` does. A recording read
would start a due vendor refresh, which calls the `CacheLoader` that the spec says a read-through
`containsKey` never calls, and it would count as an access, which the `ExpiryPolicy` table does
not give `containsKey`. Pin: `CacheLoaderTest.containsKey_refreshAfterWrite_doesNotCallLoader`.

With a vendor `Expiry` beside a JCache `ExpiryPolicy`, the native timer is the vendor's rather
than a mirror of the policy, so an access leaves its deadline to the vendor: a read to
`expireAfterRead`, a compute-based access (`invoke` READ, a failed conditional, `putIfAbsent` on a
present key) to `expireAfterUpdate`, and `containsKey` unchanged. Every read also checks the
wrapper's deadline, except a read-through lookup after a wait (see
[access expiry](#access-expiry)), so the shorter lifetime wins, and a JCache-expired entry stays
resident until the vendor deadline or size eviction, as under an eager vendor `after-write`. A read
that set the native deadline to the JCache access duration served a value past a shorter vendor
lifetime. Pin:
`JCacheExpiryTest.configured_accessedPolicy_readKeepsVendorLifetime`.

A write over an entry that the policy expired and the vendor still holds is a creation to the
adapter, which publishes `EXPIRED` and `CREATED`, and an update to core, whose node is live. The
vendor `Expiry` therefore dates the new value with `expireAfterUpdate` and the prior's remaining
duration, which `Expiry.creating` keeps, as it does for a core write over a live entry: a value
whose own creation would last a minute can live out the hour the prior had left. Only the adapter
knows the write is a creation, and telling the `Expiry` adapter costs either a flag on
`Expirable`, which grows every JCache entry in every configuration from 24 to 32 bytes, or a
thread-local set on the expired-prior branch that every exit must clear, including the one where
core itself finds the prior natively expired. Neither is worth it for a two-expiry edge.

Do not expose `RemapHints` as a public no-op escape. Treating an unchanged value as no write
would change `asMap().compute` for all users and leave write-deque reorder paired with a stale
timestamp. A `computeIfAbsent` plus expired fallback splits the atomic operation and does not
solve invoke. These repairs were rejected.

A throwing extension `Weigher` (`setWeigherFactory` / `setMaximumWeight`) or native `Expiry`
(`setExpiryFactory` / `ExpiryAdapter`) runs in core after the adapter's remapping
function has written through and published the event, so it can abort storage after those
effects. Standard `ExpiryPolicy` is different: the adapter catches every `Exception` it throws
and uses the default duration, while an `Error` propagates.
The extension case remains accepted misuse of callbacks whose core contract forbids throwing.
Notifications/writer effects cannot be rolled back, and core has no post-metadata hook. Attempted
creation/update notifications are accepted; store/cache discrepancies need external reconciliation.
Do not move publication outside compute, which would lose per-key order. Unlike invoke,
put/getAndPut do not blanket-clear synchronous futures after arbitrary extension failure; a
pending notification reaching the next operation is also within this accepted boundary. A gate
must still be released from `finally` so dispatch can drain.

## Entry processors

`EntryProcessorEntry.Action` records the dominant operation. Preserve these distinctions:

| Sequence / terminal action | Resulting effects |
|---|---|
| Read-through `getValue()` / LOADED | Miss, no put; follows `Cache.get` and the RI LOAD case |
| Remove an absent or expired entry / DELETED | Writer delete if write-through; no REMOVED or removal count |
| Load, then remove / LOADED → DELETED | Writer delete; intentionally differs from RI's cancellation |
| Create, then remove / CREATED → NONE | Full no-op |
| Load, set a value, then remove / LOADED → CREATED → NONE | Full no-op, including writer and events |
| Update a present entry / UPDATED | Writer must succeed before put count, UPDATED, and store |

The RI counts/fires a removal with null for absent processor removal, unlike its own `remove(K)`.
Caffeine follows the listener table's requirement that an entry was removed; the statistics
table's wording is inconsistent. TCK covers remove-on-present only. For a read-through load,
pin the miss/no-put behavior with `CacheProxyTest.invoke_readThroughLoad_recordsMissNotPut`.

A remove that undoes this invocation's own create returns the entry to its untouched state: a
later `getValue` reads through if the loader has not yet been called in this invocation (as in
the RI), and a remove issued before that create is not written through (as in every provider
compared). A remove of any other state is DELETED and blocks read-through.

This terminal-action model follows the RI and the compared providers rather than the
specification's *Entry Processors* examples, which read more broadly. For expiry the
specification's own `ExpiryPolicy` table is explicit and takes precedence over Example 1's
first-read wording, so a read-modify-write `invoke` under `AccessedExpiryPolicy` keeps its
creation schedule. Example 3's writer delete after load, set and remove is the row above's full
no-op, which the RI shares and the TCK does not test.

`invoke` reconciles a lazily expired prior before the processor: publish EXPIRED, count eviction,
and expose absence. (A prior that core has already expired natively is instead reaped by core
with the quiet EXPIRED of [dispatch and commit](#dispatch-and-commit), which the caller does not
await.) If the processor or writer then throws any `Throwable`, commit removal of
that expired prior, await its synchronous listener, and rethrow after compute via
`processorFailure` (`Error` unchanged; other failures as `EntryProcessorException`), with a
listener failure suppressed onto either. Otherwise the already-published expiry would be orphaned
and could fire again. `postProcess` is expiry-free; READ/UPDATED require a live prior, so do not
re-read the clock or restore an expiry check there. Pins:
`EventDispatcherTest.invoke_expiredAndProcessorThrows_retainsListenerFailure` and
`invoke_expiredAndProcessorThrowsError_retainsListenerFailure`.

Read-through `MutableEntry.getValue()` normalizes the direct loader call before returning control
to the processor: existing `CacheLoaderException` passes through, other `Exception`s are wrapped
in it, and a direct `InterruptedException` first restores interruption. `Error` propagates unchanged.
A processor can therefore catch the loader failure and store a fallback. Keep this guard local;
the storage-oriented loader adapter would duplicate copying, expiry and event publication.
Pins: `CacheLoaderTest.invoke_loaderFailure_canRecover`,
`invoke_loaderInterrupted_restoresInterruptStatus`, and `invoke_loaderError_propagates`.

Exceptions escaping processor invocation, including write-through failures, surface as
`EntryProcessorException`; the spec's “Exceptions in EntryProcessors” section includes failures
from the caching implementation itself. Single-key writer failure therefore surfaces as
`EntryProcessorException(CacheWriterException)`. The RI exposes a raw writer exception because
its writer is outside the catch; cache2k wraps and Ehcache 3 exposes `CacheWritingException`.
TCK accepts all as `CacheException`; explicit spec text governs this corner.

Pre-processor copy failures in single-key invoke, of the key or the prior value, remain a raw
`CacheException`, consistent with the API's general cache-failure surface: invocation begins
when the processor is called. `invokeAll`, however, must isolate each key's
runtime failure in its `EntryProcessorResult`: preserve an existing EPE, wrap a non-EPE once,
and continue. Otherwise one uncopyable key aborts the batch and discards completed results.
RI, Ehcache 3, cache2k, and Hazelcast also isolate per-key failures (some double-wrap EPE).
Pin: `CacheProxyTest.invokeAll_perKeyFailure_isolatedNotAborted`.

Both invoke variants forward an explicitly null varargs array unchanged; only the key/keys and
processor require null rejection. RI, Ehcache 3, cache2k, Hazelcast, and Infinispan forward null;
Coherence indirectly reads its length. Normal omitted varargs remain an empty nonnull array.
Pins: `CacheProxyTest.invoke_nullArgumentsArray_forwarded` and
`invokeAll_nullArgumentsArray_forwarded`.

`getValue` on a DELETED entry returns null without loading. A successful null read-through load
is consumed rather than retried by another `getValue` in the same invocation. A failed load
leaves the loader available for a processor that catches the failure and retries. Keep loader
consumption and LOADED assignment after successful return, not in a finally block. Pins:
`CacheLoaderTest.invoke_removedEntry_doesNotLoad`, `invoke_nullLoad_consumed`, and
`invoke_loaderFailure_canRetry`, each covering `invoke` and `invokeAll`.

## Read-through and event ordering

Read-through `getAll` materializes loaded values with core `put`, replacing a value written
concurrently during the load, and `JCacheLoaderAdapter.loadAll` publishes CREATED for the loaded
value. This accepted choice treats the load as a fresh read of the system of record and preserves
notification for resource-tracking listeners. Do not align it with
`loadAll(replaceExistingValues=false)`, whose explicit contract is to keep existing values. That
separate API uses `loadAllAndKeepExisting` / putIfAbsent. Under `replaceExistingValues=true` a
present key the loader cannot load is kept by the RI, Caffeine, Hazelcast and Infinispan and removed
with a REMOVED event by Ehcache 3.12. The spec's Read-Through table says `getAll` invokes
`loadAll()`, which Caffeine and Ehcache 3 follow (Ehcache once per missing key), while the RI,
cache2k 2.6 and Hazelcast 5.7 load per key through `load`; a loader whose `loadAll` throws (for
example `UnsupportedOperationException`) therefore works with the RI's `getAll` and fails Caffeine's
with `CacheLoaderException`, and only Caffeine's `getAll` sees the bulk shapes. Two CREATED events
without an intervening UPDATED are an accepted concurrent-load outcome. A key the loader returns
outside the request is unspecified by `CacheLoader.loadAll` and the TCK, so it is stored and
published as CREATED like any loaded value, even over an existing mapping; a presence check before
core's `put` would be racy check-then-act. The same side-load does not classify the prior: it
replaces an unrequested key's JCache-expired prior without its EXPIRED event or eviction when native
expiry does not mirror the JCache deadline (a vendor `expireAfterWrite`), and with the default
mirror the EXPIRED arrives after the CREATED; under zero creation expiry the unrequested key's
EXPIRED names the discarded load while the prior stays live. `loadAll` routes such keys through the
write path and announces the expired prior first, as the RI does.

The overwrite holds under write-through and for a concurrent delete as well. A `put` or `remove` that
commits through the writer while the bulk load runs is undone when the loaded value is stored: after
a `put` the store holds the new value and the cache the loaded one, and after a `remove` the deleted
row is back in the cache. Either way the cache trails its store until the entry expires. This is
accepted. The spec gives `getAll` per-key happen-before but also has it invoke `loadAll()`, and no
surveyed provider reconciles the two with a batched load: the RI and Ehcache keep the write by
loading one key at a time under that key's lock, Ehcache through a single-key `loadAll`. A per-load
token that every write discards would keep both the batch and the write, at the cost of a hook on
each adapter write path to make the adapter stricter than any provider; core's own bulk overwrite
stays as its contract states. `Cache.loadAll` has the same shape, and its consistency row is "N/A".
An application that needs the write kept can use Caffeine's `AsyncCache.getAll`, whose bulk load does
not stomp a write to a requested key.

The listener contract does promise per-key event ordering for synchronous and asynchronous
listeners, and says listeners fire after the cache mutation. The accepted read-through behavior
diverges from those promises: loader publication precedes core bulk storage, so CREATED can
precede EXPIRED for an expired prior even without a concurrent writer. Single-key loading first
discards the expired entry. Do not describe the contract itself as lacking an ordering promise.

Recorded evidence: the inversion occurs when the reload lands before the timer wheel has swept
the prior's bucket, whichever executor runs maintenance. On 2026-09-24 a `getAll` about 100 ms
after a 50 ms deadline inverted in 17 of 20 runs on the direct executor and 16 of 20 on the
common pool, and in none at about 1.25 s. The sweep follows a level-0 timer-wheel tick (2^30 ns of
the ticker): on the direct executor the inversion occurs exactly when no tick has passed between the
prior's write and the `getAll`, and on the common pool a tick lets the sweep win only usually, more
rarely under CPU contention. The transitions can also end at a value the cache does not hold: when
a concurrent `put` commits between a bulk load's CREATED and its insert, the load overwrites the
put's value, so a mirroring listener's last event names a value the cache no longer holds and no
later event corrects it. That is the accepted bulk overwrite's event face (see the write-through
paragraph above). The accepted rationale is
the timing/transport behavior of distributed providers, while preserving the contract difference:
Hazelcast 5.7's per-entry cache-event factories did not set the publication order key (bulk
removal used the key-set hash); Coherence localcache dispatched EXPIRED before loading, but its
partitioned expiry used a separate synthetic-event listener and delivered asynchronously even to
synchronous registrations. The RI accumulates per-operation events in one JVM and orders this
case. Arrival order in a distributed replica also cannot cover lost-node or split-brain events;
the recorded decision accepts reconciliation by transition rather than imposing a new adapter
ordering guarantee. These observations are not a claim that the spec permits the divergence.

If a concrete requirement justifies repair, the recorded direction is core `getAll`: discard
expired entries in the miss set before loading, as single-key loading does. The adapter's quiet
accessors expose no expired mapping for a conditional removal. Treat publication-before-storage
and reload-before-prior-expiry as the same accepted design choice, not independent new findings.

## Statistics

### Operation timing

- Loading get/getAll opens a per-thread timing scope after recording a miss.
  `JCacheLoaderAdapter` contributes only time spent in `delegate.load`/`loadAll`; the outer
  operation records total minus loader time once, from `finally`. Copying, expiry evaluation,
  publication, and failure handling stay included. Native loads through
  `unwrap(LoadingCache.class)` have no scope and do not alter JCache get time.
- Do not restore a negative global pre-credit. An output-copy failure or native load without
  an enclosing JCache read left that credit unbalanced and made `AverageGetTime` negative.
  RI, Hazelcast, Infinispan, and cache2k avoid negative means, although some include loader time.
  Pins: `CacheLoaderTest.load_outputCopyFailure_keepsGetTimeNonNegative`,
  `load_failure_excludesLoaderTime`, `load_copierTime_includedInGetTime`, and
  `nativeLoad_doesNotChangeJCacheGetTime` (single and bulk variants).
- Successful plain getAll ends its timer after `copyMap`, matching get and loading reads.
  RI and Coherence include return conversion; Hazelcast's bulk per-key timer and cache2k's
  core load-time metric differ. The MXBean's execution-time definition and internal parity
  support inclusion. Pin: `CacheProxyTest.readOp_outputCopyTime_includedInGetTime`.
  Failed-read hit accounting remains distinct: plain get and the RI count a hit only after
  successful output conversion.
- PutAll starts timing before preparing `CopiedEntry` inputs; all copies still finish before
  writeAll and only successful stores count as puts. RI starts before conversion; Coherence
  delegates to its copy-inclusive put, while Hazelcast times below serialization and cache2k
  reports no put mean. Pin: `CacheProxyTest.writeOp_inputCopyTime_includedInPutTime` across
  put/putAll, create/update, and statistics enabled/disabled.
- `CacheGets = hits + misses`. Caffeine divides each average duration by its own operation
  counter; the RI's three averages all divide by gets, a known RI bug to avoid copying.
- `recordHits`/`recordMisses` and the conditional pairs that call them (`replace(K,V,V)`,
  batch hit/miss splits) are unconditional `LongAdder.add`, unlike `recordPuts`/`recordGetTime`/
  `recordPutTime`/`recordRemoveTime`, which also gate on a nonzero count. The asymmetry is
  accepted under best-effort statistics: the zero count costs one uncontended `LongAdder`
  update, and rewriting the pairs as `if (found) recordHits else recordMisses`, as the sibling
  call sites read, was declined as churn.
- `invoke`, conditional `remove`, and iterator yields count gets without timing them, and an
  empty `getAll` times no gets. The RI times the first three and not the last; these populations
  stay unaligned under best-effort statistics. `putIfAbsent`'s hit or miss is untimed too, as in
  the RI. The same mismatch reaches `invoke`'s put and
  removal counters: `postProcess` calls `recordPuts`/`recordRemovals` for CREATED/LOADED/UPDATED/
  REMOVED actions but never opens a timing scope, so `getAveragePutTime` and
  `getAverageRemoveTime` are diluted by `invoke` traffic the same way `getAverageGetTime` is.

### Commit and failure accounting

Writer failure suppresses the operation's put/removal count as well as its mutation event and
store. This includes invoke UPDATED, whose writer must precede the count. Parity pins:
`CacheWriterTest.writeOp_failingWriter_noPutsRecorded`, `writeOp_writerSucceeds_recordsPut`, and
`removeOp_failingWriter_noRemovalsRecorded` across direct, batch, processor, and iterator paths.

After a committed effect, capture a synchronous listener failure with `awaitSynchronousFailure`,
record the required counters/timers using the operation's existing start-state rules, and then
`rethrowListenerFailure`. Direct operations follow bulk/invoke/loading siblings. Returned-value
copying in getAndRemove/getAndReplace happens after accounting, as in getAndPut, so copier failure
does not erase the committed effect. The spec does not prescribe this ordering against listener
failure; required counters and sibling parity justify it. This covers the specified listener
exception, not arbitrary `Error`; enable/disable races remain spec-undefined. When a synchronous
listener throws an `Error`, `awaitSynchronousFailure` does not capture it, so the statistics block
is skipped: the committed mutation is retained but its counters are not recorded for that
operation. The mutation is not rolled back. Pins:
`EventDispatcherTest.synchronousListenerFailure_committedMutationRetainsStatistics` and
`synchronousExpiredListenerFailure_retainsGetStatistics`, and for the returned-value copy,
`returnedValueCopyFailure_committedMutationRetainsStatistics`.

## Write-through

Single-key writer calls and their cache mutations share the per-key compute lock. This follows
`CacheWriter`'s non-batch atomicity contract. In particular remove/getAndRemove must use `compute`,
not computeIfPresent, because delete must run even for absence. A writer call before compute lets
a same-key put interleave, leaving cache and store inconsistent. Preserve `publishToWriter` so
bulk loops can reuse the mutation without repeating writer calls. Pin:
`CacheWriterTest.removeThrough_racingSameKeyPut_noStoreCacheDivergence`.
RI, Ehcache 3, Hazelcast, cache2k, and Coherence partitioned serialize these effects; recorded
Coherence localcache had the old unlocked writer/removal window.

Bulk writeAll/deleteAll runs once before per-key computations. The spec exempts batch methods
from cross-key atomicity; a racing single-key operation can invert cache/store order across
that window. This is accepted for both putAll and removeAll. RI locks all keys beyond the spec;
Ehcache 3 and Coherence partitioned batch like Caffeine, while cache2k/Infinispan/Coherence local
loop per-key through their persistence SPIs. Do not replace batching with per-key writer calls
solely for RI parity. The Integration contract also bounds write-through guarantees to the cache
being the application's only writer to the external resource.

Treat a non-throwing `writeAll` (`putAll`) or `deleteAll` (`removeAll`) as full success. Honor a
writer's residual collection only on a partial failure, when it identifies entries that failed.
The RI's residual-on-success interpretation made both `putAll` and `removeAll` a no-op for a
non-clearing writer and was rejected for both. Pins:
`CacheWriterTest.removeAll_nonClearingWriter_stillEmptiesCache` and
`putAll_nonClearingWriter_stillStores`. The batch handed to `writeAll` is an `ArrayDeque`, so a
writer that removes each entry as it writes it, as the TCK's recording writer does, runs in
linear time. The RI's `ArrayList` made one 400,000-entry `putAll` take 7.8s against 0.17s, and a
`LinkedHashSet` would hash the entries, whose `key ^ value` hash collides for a map such as
`i -> i` (100,000 entries built and drained in 38s against 1.8ms). A writer that keeps the entries
it refused ahead of those it removes deletes from the middle instead, shifting up to half the deque
each time: 400,000 entries with the first third refused took 2.6s, against 0.05s with them last.
That is accepted, since only a failing batch pays it. The providers that build a batch (the RI
1.1.1, Ehcache 3.12.0, Coherence CE 26.10's partitioned cache, Triava 2.0.1, Blazing 3.7.0) hand an
`ArrayList`, which shifts on a head removal too; Ignite 2.18.0 and Redisson 4.7.0 pass views over a
map, whose removals are constant time; and Hazelcast 5.7.0, Infinispan 16.2.3, cache2k 2.6.1, JCS
3.2.1 and Coherence's local cache write per key. A `LinkedList` removes the cost but allocates a
node per entry on every write-through `putAll`.

A partial batch failure reconciles the same way whatever `Exception` the writer throws, including
a checked exception thrown undeclared by another JVM language. A writer `Error` after a partial
`writeAll`/`deleteAll` propagates before the store loop, leaving the external resource changed
for the completed entries and the cache unchanged, as in the RI. Pins:
`CacheWriterTest.putAll_partialSuccess_storesWrittenEntriesOnly` and
`removeAll_partialSuccess_removesDeletedEntriesOnly`, and for the `Error`,
`putAll_partialSuccess_writerError_storesNothing` and
`removeAll_partialSuccess_writerError_removesNothing`. The specification requires wrapping any
`Exception` a writer or loader throws. Recorded from bytecode on 2026-09-14: RI, Ehcache 3,
Hazelcast, Infinispan, and cache2k catch `Exception` or `Throwable` around loader and writer calls
(Ehcache and cache2k in their cores), while Coherence's `writeAll` and `deleteAll` catch only
`RuntimeException`.

The RI swallows a `CacheWriterException` thrown by `writeAll`/`deleteAll`, leaving nothing to
rethrow; Caffeine propagates it, as `CacheWriter.writeAll`'s "if thrown cache mutations will occur
for entries that succeeded" requires. Pins:
`CacheWriterTest.putAll_fails_propagatesSameWriterException` and
`removeAll_fails_propagatesSameWriterException`. When a write-through `put` over a JCache-expired
prior fails, the RI has already removed the prior and skips its EXPIRED, and a read-through `get` or
`getAll` whose loader throws over an expired prior removes it the same way; Caffeine keeps the prior
until a later read or commits and announces it, one EXPIRED either way.

Converting or defaulting a callback's `InterruptedException` first restores the thread's interrupt
status, as core's `Caffeine.toUnchecked` does, since the wrapper or the default would otherwise hide
the interruption. Each conversion site has its own pin:
`CacheLoaderTest.readThrough_loaderInterrupted_restoresInterruptStatus`,
`reload_loaderInterrupted_restoresInterruptStatus`, `load_expiryInterrupted_restoresInterruptStatus`
and `invoke_loaderInterrupted_restoresInterruptStatus`;
`CacheWriterTest.writeOp_writerInterrupted_restoresInterruptStatus` and
`removeOp_writerInterrupted_restoresInterruptStatus`;
`CacheProxyTest.put_expiryInterrupted_restoresInterruptStatus`,
`get_expiryInterrupted_restoresInterruptStatus`, `put_copierInterrupted_restoresInterruptStatus`,
`loadAll_loaderInterrupted_restoresInterruptStatus` and
`invoke_processorInterrupted_restoresInterruptStatus`; and
`GuardedCacheEntryEventFilterTest.evaluate_interrupted`.

The batch exemption does not permit writes the adapter later refuses because copying failed.
Copy all putAll keys/values before writeAll and reuse `CopiedEntry` in the store loop. A copier
failure then writes/caches nothing. Pins:
`CacheProxyTest.putAll_writeThrough_copierThrows_doesNotWriteToTheStore` and
`EventDispatcherTest.putAll_copierFails_abortsBeforeAnyCommit`; a second copy in the store loop
fails `CacheProxyTest.writeOp_inputCopyTime_includedInPutTime`. If a throwing native extension
still aborts a loop after partial writer failure, preserve that `CacheWriterException` as
suppressed, not replaced. Pins:
`CacheProxyTest.putAll_writerPartiallyFails_storeThrows_retainsWriterFailure` and
`removeAll_writerPartiallyFails_storeThrows_retainsWriterFailure`.

No-argument removeAll delegates to the native map key set, which filters natively expired entries.
Those expired-but-unreaped keys are omitted from deleteAll, unlike the RI. This remains an
accepted reading of an existing mapping, with no TCK assertion resolving it. The opposite half of
the same method has the opposite outcome: a key that is JCache-expired but still natively live is
present in that key set, so it is still passed to `writer.deleteAll` before being reaped as EXPIRED
plus an eviction — not REMOVED. `CacheWriter.deleteAll` allows both halves, since under 1.1.1 its
keys "may include keys even if there is no mapping". What the second half departs from is
`Cache.removeAll()`'s "If the cache is empty, the CacheWriter is not called" when every resident is
JCache-expired, which needs a vendor native expiry that outlives the JCache deadline. Both halves
are recorded together here rather than only the natively-expired half.

## Events and callbacks

### Dispatch and commit

Append events inside the mutating compute to preserve per-key ordering, but stage listener
execution until it returns. `beginComputation` marks the publishing thread; the first publish
lazily creates a gate. `endComputation` releases the gate from `finally`, holding the mark through
release because a caller-runs executor may dispatch there. A throwing Weigher/native Expiry must
not leave the chain blocked. No listeners means no gate allocation, and the release clears the
gate's slot with `set(null)`: `remove()` discarded the thread-local entry, so every computation
allocated a fresh one. A drain likewise empties the thread's pending list in place, except one
holding more than `MAX_RETAINED_PENDING` futures, which it releases: a bulk operation with a
synchronous listener otherwise left each thread holding its largest array until the thread died
(about 4.9 MB after a 1M-entry `removeAll`). Pins:
`EventDispatcherTest.awaitSynchronous_largeBatch_releasesPendingList` and
`ignoreSynchronous_largeBatch_releasesPendingList`. Do not stage an event outside a computation,
such as an unwrap-driven load, because it has no matching release.

This staging makes ordinary listeners observe committed mappings. RI dispatches after put under
its key lock; Ehcache 3 releases a StoreEventSink after compute; Hazelcast publishes after record
mutation; Infinispan forwards post events; Coherence uses post-mutation MapEvents. Recorded cache2k
listeners run before its final value write. The read-through publication exception is described
above. Pins: `EventDispatcherTest.publish_listenerObservesTheCommittedMutation` (a created
listener, observing through the native cache because callback JCache re-entry is refused),
`publish_computationThrowsAfterPublishing_doesNotWedgeTheKey`, and
`CacheProxyTest.unwrap_nativeLoad_dispatchesAndDoesNotStallTheKey`.

Every publication uses a dependent CompletableFuture stage, including the first event for a key.
A source `supplyAsync` calls `executor.execute` synchronously; rejection inside the cache compute
can abort the cache mutation after the writer succeeds. A dependent stage captures rejection in
its future, so commit completes and the synchronous caller receives `CacheEntryListenerException`
afterward. This fixed the earlier first-event/successor difference under the non-batch writer
atomicity rule; the rejecting executor is still misconfigured. The “first” branch is common
because idle-key cleanup empties the slot. Pin:
`CacheProxyTest.publish_idleKey_rejectingExecutor_doesNotThrow`, an ungated publish, since a `put`
publishes inside its computation and so behind the gate.

The queue needs no extra lock: append is an atomic map compute, cleanup is conditional
`remove(key, future)`, and its preceding identity get is only a fast path. A successor installed
before cleanup survives; cleanup before a successor permits a new chain only after the old one
completed. The append attaches only an asynchronous stage to its predecessor. A synchronous stage
on a predecessor that completes during the attach runs the predecessor's remaining dependents on
the publishing thread, inside the compute, where its cleanup unlinks the slot being written: the
successor lands in a detached node and the key's next event runs beside it. An asynchronous stage
hands itself to the executor before that step. A caller-runs executor runs it inline as well, so a
cleanup can still unlink the slot inside the append, but only after the dispatch it follows has
run, which keeps the key's events in order. Pin:
`EventDispatcherTest.ordered_predecessorCompletesDuringAppend`. Await/ignore pending synchronous
futures on relevant exits and clear in finally.
Bulk operations must drain already-published events even when the loop fails. putAll copying
now happens before any commit, covered by
`EventDispatcherTest.putAll_copierFails_abortsBeforeAnyCommit`; the earlier mid-loop copier test
was removed, but later failures still require draining.

`invoke`'s outer catch discards rather than awaits the pending synchronous future
(`ignoreSynchronous()`) before rethrowing. That choice rests on every `postProcess` branch calling
`publishToCacheWriter` before its `publish*`, so a throwing writer aborts before anything is
published and there is nothing pending to leak. This ordering premise is not restated at the catch
site; a future edit that publishes before the writer would silently leak a synchronous future here
without a failing test, since the accepted native-extension and `Error` boundaries are a separate,
already-scoped exception to the same rule.

An accepted report described duplicate EXPIRED, but exactly-once eviction counts, when a listener
ran before executor rejection aborted a reap. It predates dependent-stage publication. Preserve
the accepted executor-failure boundary, but require a current throwing path before claiming that
mechanism remains reproducible.

Native size/weight eviction publishes quiet REMOVED, or quiet EXPIRED when the wrapper's JCache
deadline has passed, since a vendor expiry can outlive it (pin:
`JCacheExpiryAndMaximumSizeTest.size_expired`); native EXPIRED publishes quiet EXPIRED.
Refresh reload publishes quiet UPDATED, followed by EXPIRED for zero update expiry as a put does,
or REMOVED on a miss. The latter two remove the entry but count neither an eviction nor a removal:
core removes it as an explicit removal, outside `JCacheEvictionListener`, and statistics are
best-effort.
Quiet means no synchronous caller await: it informs resource-tracking listeners without blocking
the evicting/refresh thread. Lazy expiry mostly arrives this way on the system ticker: the native
mirror hides an expired entry from reads, and a read in the sub-millisecond gap between the
wrapper's millisecond deadline and the native one re-derives the native deadline from the expired
wrapper, so `removeExpired` finds the entry natively expired. A read, or a `computeIfPresent`-based
replace or conditional remove, that finds an entry expired therefore publishes and counts nothing,
and its EXPIRED and eviction wait for a maintenance cycle after a wheel tick, which an idle cache
without a `Scheduler` does not run. The adapter's own read-side reap runs only when a vendor
native expiry outlives the JCache deadline. For a read that finds an expired entry, the RI 1.1.1,
Ehcache 3.12.0 and Infinispan 16.2.3 deliver EXPIRED to a synchronous listener before the read
returns, cache2k 2.6.1 does not, and Hazelcast 5.7.0 does so only in some JVM histories, so the
deferral is a Caffeine choice (lazy expiry; a `Scheduler` for promptness) rather than ecosystem
parity.
Clearing natively expired residents can produce quiet EXPIRED and eviction counts through core's
removal cause, even though ordinary explicit clear removals are silent. Closed-cache delivery is
separately suppressed by dispatch's closed check. A reload publishes before core decides whether
it commits, and core reports a reload it discards because the entry changed in flight only to a
removal listener, which the adapter does not register. That event stands with no mutation, which
is accepted for a best-effort extension that has no post-commit hook. A reload of a wrapper past
its JCache deadline returns it unchanged without loading: a vendor expiration that outlives the
JCache one keeps the entry natively live, so the read that started the refresh reaps it by identity
with one EXPIRED and loads it itself, and the reload would otherwise load it a second time and
publish an UPDATED for a value never stored. Returning null instead removes the entry as EXPLICIT,
which reaches no listener, before the read's identity removal can publish EXPIRED, and publishing
EXPIRED from the reload doubles it when the read reaps first. Pin:
`CacheLoaderTest.reload_expired_doesNotLoad`. The guard also returns the wrapper when the reload
starts after a deadline that its triggering read saw as live, as an executor running it later
can. Under Modified or Touched expiry that late reload used to revive the entry with an UPDATED;
now the entry expires and the next read loads it with EXPIRED and CREATED, one load either way,
since the deadline had passed before any load began. The check is repeated when the loader
returns, for a deadline that passes during the load. Such a reload used to publish an UPDATED for
a value that core then discarded, as without a vendor expiration the native timer mirrors the
deadline, and with one it committed, reviving the entry under Modified or Touched expiry; now the
entry expires and the next read loads it, one load more where the reload would have revived it.
Pin: `CacheLoaderTest.reload_expiresDuringLoad_publishesExpiredNotUpdated`. A deadline that passes
between that check and core's commit still lets the reload commit, as the adapter cannot make the
check atomic with the commit. Native eviction and expiry
publish the same way, from core's eviction listener inside the eviction's compute on an unmarked
maintenance thread, so their dispatch is not staged either: a size-evicted entry's REMOVED listener
can read the mapping back before the removal commits, within microseconds of it, and on a
caller-runs executor the listener runs inside that compute, where writing its own key fails with
`ConcurrentHashMap`'s `Recursive update`. An expired entry is hidden from reads, so EXPIRED shows
nothing stale. Accepted on the same terms: JSR-107 defines no eviction, and staging it would need
core's post-unmap removal callback to release a gate per eviction. No quiet event is staged on a
marked thread either (inline maintenance, a natively expired prior inside a write, a reload inside a
bulk load, `clear()` and `close()`): a staged one held the key's later events until the computation
ended, so a synchronous writer of a key that `clear()` had already removed waited for the rest of
the sweep, which waits on any busy bin. Pin:
`CacheProxyTest.clear_waitsOnAnEntry_doesNotStallWriterOfClearedKey`. A read-through `getAll` stages
its CREATED events until core has stored every loaded key, one `put` at a time, so a synchronous
writer of a key it already stored can wait the same way while it blocks on a later key's bin. That
is accepted, bounded by that computation as the bin blocking is, since a release per key would need
a hook after each of core's bulk stores.

### Listener failures

Filters run inside compute and decide whether an event is published. A filter failure, an
`Error` included, is logged and returns false from `GuardedCacheEntryEventFilter.evaluate`; it
must not abort a mutation after the writer or earlier registrations already took effect. This
differs from post-commit listener failure. RI commits before propagating filter failures;
Hazelcast/cache2k filter at delivery. Pin: `EventDispatcherTest.publishCreated_filterThrows`.

A synchronous listener's `CacheEntryListenerException` passes through; other listener runtime
exceptions are wrapped in it. `javax.cache.event` package-info and `CacheEntryListener` require
propagation. Listener `Error` is logged and rethrown unchanged, not wrapped. Ordinary listener
failure travels as a chain result so it does not break subsequent same-key delivery;
`awaitSynchronous` throws the first failure and suppresses extras. Exceptional executor futures
also become `CacheEntryListenerException`. Async/quiet failures are logged because there is no
synchronous caller. Mutation remains committed. Spec, RI, cache2k, and recorded Infinispan sources
support propagation. Ehcache 3.12.0, Hazelcast 5.7.0's member event path, and the recorded Coherence
implementation log failures. Hazelcast's listener adaptor releases its completion latch in finally and
`StripedExecutor` catches the failure; the waiting cache proxy has no listener-exception result.

Pins: `EventDispatcherTest.put_syncListenerThrows_propagatesToCaller`,
`publishCreated_asyncListenerThrows_swallowed`,
`publishCreated_syncListenerThrows_subsequentEventStillDelivered`,
`awaitSynchronous_listenerException`, `awaitSynchronous_listenerExceptions_suppressed`,
`awaitSynchronous_listenerError`, `awaitSynchronous_failure`, and `EventTypeAwareListenerTest`.

A listener failure must not replace the operation's own failure. Use `awaitAndSuppressFailure`
on the primary failure; a bare finally-await can otherwise replace a copier exception with an
expired listener's exception. Plain getAll must follow loading getAll and the bulk/invoke paths.
Pin: `EventDispatcherTest.getAll_copierThrows_retainsPrimaryFailure`. See statistics above for
accounting before rethrowing a post-commit listener exception.

### Callback re-entry

`requireOperable()` refuses operations on the publishing thread while its computation mark is
set, with `IllegalStateException: Recursive cache operation`. Filter, processor, loader, writer,
expiry-policy, and copier callbacks inside a computation can otherwise acquire another bin while
holding one; caller-runs listeners can await the dispatch future executing themselves. Keep the
mark through gate release and refuse reads too: lazy expiry makes get/containsKey/getAll compute,
so a read-only exemption would depend on whether a key happened to expire. The mark is checked
when an operation begins, so an iterator obtained before a callback and advanced inside it is not
refused and can reschedule native access expiry under the callback's locks. The specification's
reentrancy section permits restricting such use without requiring it, the RI refuses nothing, and
checking every advance would add a thread-local read per staged entry.

`close()` refuses the same way after its idempotent return: its sweep would clear the map under the
callback's bin lock, taking `evictionLock` there and nesting a structural update of the same map,
which deadlocked against maintenance and left a permanent size drift. `destroyCache` clears before
it closes, the spec's order, so a refused `clear()` destroys nothing. A resource whose own `close()`
closes the cache still returns quietly, since the closed flag is set first. `CacheManager.close()`
from a callback logs that cache's refused close as a WARNING and leaves it open while the manager
closes; that is lifecycle re-entry, outside the contract. Pins:
`EventDispatcherTest.invoke_processorClosesTheCache_isRejected` and
`invoke_processorDestroysTheCache_isRejected`.

The mark is per cache/thread, not a general listener ban. Batch writeAll/deleteAll runs before
the per-key loop and may use the cache (`CacheWriterTest.removeAll_racingInsert`). An eviction
filter on an asynchronous maintenance thread has no mark and may read the cache; inline
maintenance inherits an existing mark. Adding a mark there can abort publication before other
listeners receive their events, so do not broaden it merely for symmetry. `CacheEntryEventFilter`
forbids side effects, so a filter whose cache call deadlocks the evicting thread, which holds the
eviction lock and the entry's locks, is outside the contract.

The spec permits implementation-specific deadlock detection. Three accepted hazards remain:
cross-cache listener cycles, a synchronous listener dispatched on another thread that operates on
its own key, chains behind itself, then awaits itself, and the same shape across two distinct keys
in one cache: two threads concurrently mutate keys A and B under one synchronous registration, and
if that listener reciprocally writes the other key from the dispatch thread, the resulting per-key
futures form an unbreakable cycle (A's future awaits B's, B's future awaits A's). Distinct keys are
not a safety guarantee here; the mechanism is identical to the other two hazards; not marking
dispatch threads is what admits all three, so it is not a separate boundary to name or a new
decision to make. A user callback that blocks on a `ForkJoinPool` worker between a publish and its
operation's await (a `join()` inside an `ExpiryPolicy` or `Copier`) can let the worker help run
another same-cache `loadAll`, whose `chainSynchronous()` drains the outer operation's thread-local
pending futures; blocking a pool worker inside a callback is outside the contract, as a waiting
executor is (traced from source, not witnessed). The own-key case was reproduced with the gate both
enabled and disabled; moving execution outside compute did not create it. Do not extend the mark to
dispatch threads. Pins: `EventDispatcherTest.publish_listenerUsesTheCache_isRejected` and
`invoke_processorUsesTheCache_isRejected`. The probe included a positive control and found no
re-entry in the then 493 TCK / 603 unit tests.

## Copying and listener configuration

### Copy boundaries and failures

`CacheProxy.copyOf` passes through `NullPointerException`, `IllegalStateException`,
`ClassCastException`, and `CacheException`, the API's declared failure types; it wraps any other
exception in CacheException across reads, writes, getAnd operations, and iteration.
A user's readObject throwing ISE therefore surfaces raw intentionally. The primitive requires a
nonnull argument; nullable prior-value returns guard it explicitly. Loader copying retains its
contextual `CacheLoaderException`, including the TCK-required wrapping. Pin:
`CacheProxyTest.copierFailure_wrappedInCacheException`.

Under store-by-value with write-through, the no-argument `removeAll()` hands `writer.deleteAll` the
stored key instances and `iterator.remove()` hands `writer.delete` the last entry's stored key,
where the other writes pass the caller's instances and the RI a deserialized copy. A writer that
mutates the keys it is asked to delete is outside the contract. A null `unwrap` argument throws
`NullPointerException` on every surface (cache, manager, entry, mutable entry, event); the RI throws
NPE for the cache and manager and IAE for entries and events.

A replacement copies its new value only once the entry is known to be present, as `replace(K,V,V)`
does, so `replace(K,V)` and `getAndReplace` on an absent key return `false` or `null` without
copying. Pin: `CacheProxyTest.replace_absent_copierFails_isNoOp`. The same rule governs
`putIfAbsent`: it copies the new value inside `compute` only on the branch that stores it, unlike
`put`, which has no branch to not take and copies unconditionally before compute. This follows
from `putIfAbsent` being specified as `if (!containsKey) put(...)`: not copying on an untaken
branch is the contract-faithful reading, not an inconsistency to fix.

`JavaSerializationCopier` reports nonserializable values as CacheException, matching its
deserialize path and the cache API. Do not restore `UncheckedIOException` or follow the RI's
serialize-side `IllegalArgumentException`; cache2k uses CacheException, while Hazelcast also
differs. Pins: `JavaSerializationCopierTest.serializable_fail` and
`CacheWriterTest.putIfAbsent_nonSerializableValue_doesNotWrite`.

`JCacheLoaderAdapter.loadAll` copies values but stores the loader-returned key without another
copy. Requested keys are already copied on input, and application returns (`copyMap`, iterator
EntryProxy) copy on output. This is not equivalent to storing an uncopied caller key in put;
the loader's internal key is not otherwise exposed through those returns. Its CREATED event is
within the event-aliasing exception below. Do not add a loader key copy for false put/load parity.

A read-through `MutableEntry.getValue` likewise hands the processor the loader's instance while
`postProcess` stores a copy, as the RI does. The stored value stays isolated, and copying for the
processor too would serialize every processor load.

### Event aliasing

Store-by-value events expose stored values: CREATED/UPDATED use the stored copy, and old/removed/
expired values come from `Expirable.get()`. A listener can therefore mutate the cached value.
Events also carry uncopied keys; ordinary put publication exposes the caller key, not its stored
copy, so mutation there cannot corrupt the cache's stored-key lookup. Preserve this distinction
when discussing loader events, which can expose the loader's stored instance.

This is accepted: the spec's copy guarantee addresses application mutation, the TCK
`StoreByValueTest` does not check listener payloads, and copying each event would tax every
listener-bearing operation. cache2k also exposes stored values; the RI supplies caller instances
for create/update and deserializes for expiry/removal as a consequence of its serialized store.
Do not add event copies without a concrete requirement.

The key is also the asynchronous dispatch queue's identity. Mutating its hash while dispatch is
pending can strand the completed slot in the old bin. Recorded 2026-09-10: 100 mutated keys kept
100 slots, later publication did not reclaim them, and deregistration/close cleared them. Direct
execution retained none; synchronous writes await before caller mutation. Such caller mutation
is legal under store-by-value (`StoreByValueTest.get_Existing_MutateKey` uses Date), but the
recorded seven-provider comparison found no equivalent protection: cache2k's
`AsyncDispatcher.keyQueue` and Infinispan's `latchesByEventSource` also use key hashes; RI has no
per-key state, Ehcache copies the key into its store, and Hazelcast, Redisson, and Ignite deliver
deserialized listener keys. The report was accepted as an unsupported usage edge, not reclassified
here as invalid application input.

If this needs repair, split dispatch identity from listener payload. Passing the stored
`copiedKey` to both would let listener mutation corrupt the cache lookup, introducing a worse
aliasing path. Preserve this rejected-repair boundary.

### Registration identity and configuration leaves

Registration and deregistration normalize listener settings through a defensive
`MutableCacheEntryListenerConfiguration` copy. Identity uses its specified factory/flag field
equality, not a custom caller configuration's equals. Two field-equal custom objects that call
themselves unequal therefore register once (the RI fires both), and deregistering either removes
that registration while the other stays listed (the RI keeps the other). The listed configuration
then receives no events, and a listener instance the two share is never closed, because it counts
as deregistered. RI parity would need a count on the registration, decremented only when
deregistration removes a listed configuration. The stable copy prevents caller mutation from
changing a registration key; deregister must perform the same normalization. Do not restore
raw-config keys or the old deregistration-key mismatch. Dispatch does not consult
`isOldValueRequired`: UPDATED, REMOVED, and EXPIRED events carry the old value either way.

`getConfiguration()` returns a read-only configuration with an unmodifiable listener iterable,
but retains its live mutable listener-setting leaves. This accepted shallow-immutability reading
is stricter than the RI's live mutable configuration and comparable to Ehcache 3's shared leaves.
Dispatch is insulated by Registration's own copy; leaf mutation can affect reporting and later
deregistration matching. Two registrations mutated into equality make `getConfiguration()` and
the CacheMXBean attributes throw `IllegalArgumentException`, since their copy re-adds each
listener configuration through `MutableConfiguration`'s duplicate check. The typed `getCache`
compares the proxy's configured types instead of a copy, so it still returns the cache
(`CacheManagerTest.getCache_typed_listenerConfigurationMutatedIntoDuplicate_returnsCache`).
`ConfigurationTest.testModifyingConfigurationAfterCreateCacheDoesNotModifyCacheConfiguration`
pins key/value type isolation from changes to the original create configuration; that test does not
cover listener-setting leaf isolation.

Copying every leaf was built and rejected: MCELC's instanceof-based equals did not match a
user-implemented original configuration, while it matched Registration's copy. Deregister then
removed dispatch state but left the configuration entry, so the listener remained listed, was
not closed, and could not be registered again. Do not repeat that repair.

Runtime registration records configuration first so true duplicates fail before factories run. A
configuration with a null listener factory is recorded and listed but registers nothing
(`EventDispatcherTest.register_noListener` and
`CacheProxyTest.registerCacheEntryListener_nullListenerFactory_isListed`); the RI and Ehcache 3
fail it with NPE, and cache2k with IAE. If a factory throws, roll that entry back so retry
succeeds. If filter construction fails after listener construction, or registration drops a
normalized duplicate, close the listener unless a registration already dispatches to that
instance, as `FactoryBuilder.factoryOf(instance)` shares one, and suppress a close failure onto
the primary. The surviving registration owns a shared instance, so there is no later close to
defer: cache close already closes it, deregistration does not, and a close queued behind dispatch
would reach a listener that is still registered. Pins:
`CacheProxyTest.registerCacheEntryListener_duplicate_failsBeforeTheFactoryRuns`,
`registerCacheEntryListener_factoryThrows_isRetryable`,
`registerCacheEntryListener_filterFactoryThrows_closesTheListener`,
`registerCacheEntryListener_filterFactoryThrows_keepsASharedListenerOpen`,
`registerCacheEntryListener_normalizedDuplicate_keepsTheSharedListenerOpen`,
and `createCache_normalizedDuplicate_keepsTheSharedListenerOpen`.

Deregistration removes a listener without closing it; registration failure and cache close are the
paths that close. The spec's one closing requirement is `Cache.close`'s: the manager closes the
configured loader, writer, and expiry policy and the registered listeners that implement
`java.io.Closeable`. Deregistration's contract says nothing of closing, the RI does not close, and
closing there could interrupt a listener whose published events are still dispatching. Closing a
failed registration's listener is resource hygiene beyond that requirement.

In the recorded twelve-provider comparison, Ehcache 3, Hazelcast, and Ignite close a listener on
deregistration, while the RI, cache2k, Infinispan, Coherence, and Blazing Cache do not. Ehcache 3
closes the listener when its filter fails to build, even when another registration shares the
instance, and Ignite closes it when the listener's query fails to start; the RI, Hazelcast, and
Blazing Cache leave it open. JCS, Redisson, Triava, and the Ehcache 2 adapter close no listener at
all.

Filters are never closed, at cache close, at deregistration, or when registration drops a
duplicate: `Cache.close` does not name them. Of the twelve, only Ehcache 3 and Blazing Cache close
filters, and Infinispan builds a new filter for every event. Cache close closes each role and each
registration's listener, so one object serving as loader and writer, or one listener under two
distinct registrations, is closed twice, as in the RI, Ehcache 3, Hazelcast, Coherence, and Blazing
Cache; cache2k and Infinispan close a shared listener instance once. `Cache.close` names
`java.io.Closeable`, whose close has no effect once closed.

## Configuration

HOCON `application.conf` can supply caches before programmatic creation. Vendor
`CaffeineConfiguration` and shipped `reference.conf` default store-by-value to false; standard
`MutableConfiguration` defaults true and its flag is reapplied by `resolveConfigurationFor`.
This vendor-only difference is intentional; `StoreByValueTest` covers the standard surface.
A HOCON-defined cache is created by its first `getCache`, so until then `getCacheNames()` omits it
(the API allows omitting implementation-defined caches) and `createCache` for its name throws
`CacheException` as configured externally; `destroyCache` lasts only until the next `getCache`
recreates it from the configuration. A name that an override unsets with a null is not a
definition: `cacheNames` lists only the names that `from` resolves, so `createCache` accepts it and
`getCache` returns null. Pins: `TypesafeConfigurationTest.cacheNames_unsetDefinition` and
`CacheManagerTest.unsetDefinition_isNotCache`.

Validate resolved readThrough/writeThrough dependencies once in `CacheFactory.createCache`,
before building any ticker, executor, scheduler, copier, policy, listener, loader, or writer.
A missing required factory is an invalid configuration and throws IllegalArgumentException
without publishing the name or causing factory side effects. False flags remain valid without
factories. A required factory that produces null fails the creation with NullPointerException, the
writer's as the loader's, rather than silently disabling write-through. After validation,
`isReadThrough()` alone selects the loading proxy; do not restore an extra factory-present gate
that silently substitutes a non-loading proxy for invalid configuration.

This follows `MutableConfiguration.setReadThrough`/`setWriteThrough` and
`CacheManager.createCache`. RI tolerates missing factories; Ehcache 3's
`ConfigurationMerger.initCacheLoaderWriter` rejects them. TCK's `CacheMXBeanTest.testCustomConfiguration`
uses false flags and does not resolve the split. HOCON read-through with a null loader must fail
from getCache, not degrade silently. Pins: `CacheManagerTest.isReadThrough`,
`invalidThroughConfiguration_hasNoCreationSideEffects`,
`throughConfiguration_nullFactoryProduct_failsFast`, `createCache_minimalConfiguration`, and for
HOCON, `getCache_readThroughWithoutLoader_fails`.

`TypesafeConfigurator.from` wraps every ConfigException (BadPath/Missing/WrongType) in
CacheException with its cause, as configuration failures through the cache API; do not restore raw
Typesafe exceptions or an ignored subtype. A valid JCache name need not fit Typesafe's path grammar,
so `cachePath` quotes it with `ConfigUtil.joinPath` and resolves it as a literal key. A BadPath can
then only come from a malformed path within the settings, such as a `listeners` entry, which must
fail rather than hide the cache as undefined. This changed in 3.3.0, deliberately: 3.2.x looked a
name up as a path, so an unquoted dotted key such as `com.example.Foo { ... }`, which HOCON expands
into nested objects, resolved, while `cacheNames` listed only its first segment (`com`). Since 3.3.0
the nested form does not resolve and the cache falls back as unconfigured, so a dotted name must be
written quoted. A Java properties key (a `-D` override or a `.properties` file) cannot quote, so it
cannot configure a dotted name at all. Resolving both forms was declined: it restores the phantom
first-segment cache and makes `createCache`'s externally-configured rejection depend on which form
matched. Hibernate names entity regions by class, and it logs `HHH90001006` when it creates a
missing region on the fly. `defaults`, `cacheNames`, and `CacheFactory`'s read of
the configuration source wrap theirs too, so an unreadable or malformed file surfaces from getCache
and createCache as CacheException. Pins: `TypesafeConfigurationTest.from_malformedSetting`,
`from_dottedCacheName`, `from_malformedListenerPath_throwsCacheException`,
`defaults_malformedSetting`, `cacheNames_malformed`, and
`CacheManagerTest.getCache_unreadableConfiguration_throwsCacheException`.
Separate existing paths remain unchanged: type-resolution CNFE becomes ISE, and bad factory-class
RuntimeException originates in the spec's own FactoryBuilder.

`maximumWeight` without a weigher throws ISE, even though createCache's generic validation
clause uses IAE. These are vendor-extension properties; this difference remains accepted.
Pin: `CacheManagerTest.maximumWeight_noWeigher`. The same holds for maximum size with maximum
weight and for eager after-write or after-access expiry with a variable `Expiry`: the core
builder rejects them with ISE inside `build()`, after the `Builder` constructor created the
configured resources. HOCON rejects size-with-weight earlier, with IAE, in `TypesafeConfigurator`.

### Classloaders

`TypesafeConfigurator.addKeyValueTypes` uses `Class.forName(name, true, tccl)`, falling back to
the adapter loader for a null TCCL. This retains initialization and matches the spec's
`Caching.getDefaultClassLoader` / FactoryBuilder idiom for customization classes. In OSGi,
CacheManagerImpl temporarily sets TCCL to the manager loader on create/get paths. Destroy/close
does not resolve class names and needs no swap; a user close callback's TCCL assumptions remain
the user's responsibility. Ehcache 3 does not swap on these paths.

Passing the manager loader directly only for types was rejected: outside OSGi it would resolve
types differently from the spec's own TCCL-based factories. Do not add manager-loader plumbing
to FactoryCreator alone. Pin: `TypesafeConfigurationTest.resolvesTypesViaContextClassLoader`.

The provider's WeakHashMap registry and manager's weak loader reference are best-effort.
An otherwise empty manager is collectible (`CacheManagerTest.classLoader_readThrough_notRetained`),
but application values and factory/policy/loader/writer/listener instances can retain their
defining loader through the value side, even with no cache entries. The test's Mockito::mock
factory belongs to the test loader, so it does not establish absence of this application pin.
Weakening registry values would allow live managers to disappear. The explicit
`CachingProvider.close(ClassLoader)` lifecycle operation is implemented; use it for unloading.
A cache still used after its manager's loader was collected throws `NullPointerException` from
every copy, since `copyOf` resolves the loader each time; that use outlives the loader, and the
RI's serializing converter holds it weakly as well. Such a manager is also no longer reachable
from `CachingProvider.close()` or `close(ClassLoader)`, since the registry entry left with the
loader, so it must be closed directly. Deactivating the OSGi provider component likewise closes
no manager: closing them stays the consuming bundle's responsibility, through
`CachingProvider.close(ClassLoader)` or the manager.

### Management

JMX ObjectName sanitization replaces `[,:=\n*?"]` with a dot. The RI replaces only `,:=\n`, so it
fails `createCache` for a name containing `*`, `?` or `"`. Distinct names or
manager URIs can collide (a:b and a=b both become a.b): the second registration is skipped by
isRegistered and destroying either unregisters the shared name. This accepted consequence is
also present in RI's `MBeanServerRegistrationUtility`. A registration that loses the race between
that check and registerMBean is skipped the same way, rather than failing createCache after the
cache was published (`JmxRegistrationTest.register_registeredConcurrently`). Switching to
ObjectName.quote would break operator tooling; do not do so solely to eliminate the collision.

enableManagement/enableStatistics on an unknown name is a no-op; RI raw-NPEs. The spec's null-name
NPE and closed-cache ISE do not mandate the RI's behavior for absence, and closed caches are
removed from the registry before these paths can see them. Pins:
`CacheManagerTest.enableManagement_absent` / `enableStatistics_absent`.

## Lifecycle

### Executor ownership and asynchronous work

A configured ExecutorService is cache-owned and is shut down on close (`PMD.CloseResource`
suppression documents this). The default ForkJoinPool common pool ignores shutdown. To share an
executor, supply a plain Executor such as `shared::execute`: it bypasses the ExecutorService
shutdown check and, being non-AutoCloseable, the trailing tryClose. A singleton ExecutorService
returned raw by a factory does not opt out of ownership; do not add a shutdown flag. The JCache spec
does not specifically require executor shutdown; its named Closeable list is loader, writer,
listeners, and expiry policy. Ownership is the adapter's resource policy. The executor is the only
vendor factory product the cache releases; a configured `Scheduler`, `Copier`, `Ticker`, `Weigher`,
or native `Expiry` is borrowed, as in core. `Scheduler` has no close contract and none of its stock
implementations owns a thread (`forScheduledExecutorService` adapts the caller's service), so the
application releases a scheduler that starts one. A scheduler named by class in HOCON is instead
created per cache by `FactoryBuilder.ClassFactory`, so one that starts its own thread leaks it per
cache lifecycle; share one through a factory that returns the application's instance. cache2k
instead closes an `AutoCloseable` scheduler with the cache, as its `Scheduler` interface documents.

`inFlight` tracks explicit asynchronous loadAll work, including its CompletionListener
notification, with a bounded 10-second close await. `loadAllAndNotify` returns the notification
future; admission, synchronous submission-failure handling, and retirement stay in loadAll.
Synchronous executor rejection preserves notification-before-retirement in `loadAll`, ensuring
`close()` awaits `listener.onException` as it does on accepted paths.
Compose every outcome onto `dispatcher.chainSynchronous()`, so a failed load, a loader `Error` or
checked exception included, is notified after its committed entries' synchronous listeners, with
a listener failure suppressed onto the load's. Do not move it to an untracked continuation or
join the chain in the load body: a single-thread executor must be released to run the listener
dispatch. A chain still pending when the load ends is completed by the batch's last listener
dispatch, and the notification then runs as an executor task rather than inside that completion. A
write that another thread made to a batch key during the load queued its event behind that dispatch,
and it fires only once the completion returns, so a CompletionListener that reads the key through
read-through, or writes it, would wait forever on its own stack, as would every later
synchronous-listener operation on that key. A chain already done notifies in place, and so does a
notification whose submission throws, which is logged; an owned `AbortPolicy` pool throws once
`close()` has shut it down. A stuck listener, or a CompletionListener that invokes `close()`
directly or indirectly (self-close), waits out the ten-second timeout, reported as TimeoutException.
An `Error` from `executor.execute` when `loadAll` submits the load is governed by standing
executor/JVM-Error principles; the bounded await ensures it does not hang indefinitely. The bounded
await does not promise that timed-out work has stopped.
A loader `Error` during `Cache.loadAll` never notifies the RI's `CompletionListener` (its runnable
catches only `Exception`), where Caffeine and Hazelcast deliver `onException(CacheLoaderException)`;
a `CompletionListenerFuture` on the RI would block forever.
`close()` sets the closed flag and deregisters under the configuration monitor, which admission and
registration also check, and awaits outside it. A second, concurrent `close()` (directly, or through
`CacheManager.close()` or `CachingProvider.close()`) returns once it sees the flag, possibly before
the first closer has released the executor, loader, writer and listeners, and a manager close may
not see the cache at all once the first closer deregistered it; the spec does not say a close must
wait for another, and this is accepted; an awaited listener that reads the configuration
would otherwise wait out the timeout. Pins: `CacheProxyTest.loadAll_loaderFailure_notifiesListener`,
`loadAll_storeFailsMidway_notifiesAfterSynchronousListeners`,
`loadAll_completionListenerReadsKeyRemovedDuringStore_completes`,
`close_awaitsInFlightLoadAll`, `close_awaitsRejectedLoadAllNotification`,
`close_notifiesLoadAllWhoseListenerOutlastsShutdown`, and
`close_awaitsListenerReadingConfiguration`.

Manager close holds its monitor across each child's close, and `destroyCache` across the child's
clear and close, and each waits for the child's in-flight computations. So `getCache` answers a
registered name, or one with no external definition, without the monitor: a loader, writer,
processor or CompletionListener that looks a cache up by name would otherwise deadlock with that
clear whenever its computation holds a bin the clear needs, and every later operation on the manager
would wait on the monitor for good. Only lazy creation from the external settings takes the monitor,
to serialize with close. It reads the settings again, so a reload that removes the definition after
the lookup found it creates nothing and returns null. A lookup that overlaps a destroy or close of
its name can return the closing cache, the accepted outcome of operations racing close. A callback
that creates a cache during a destroy or close, including a lookup that lazily instantiates an
externally defined one, still waits on the monitor and can deadlock; that is lifecycle reentry from
a callback, while ordinary lookup is not. Releasing the monitor inside `destroyCache` around the
clear was rejected: it leaves `close()` deadlocking and needs its own handling of overlapping
destroys. Neither shutdown latency nor a general callback-disposal barrier is promised, and the
cache-level configuration-monitor repair does not establish one. Pins:
`CacheManagerTest.destroyCache_computationLooksUpCache_doesNotDeadlock`,
`close_computationLooksUpCache_doesNotDeadlock`, and `getCache_definitionRemovedAfterLookup`.

Native background refresh is best-effort and is not added to inFlight or awaited through
`policy().refreshes()`. Blocking close on arbitrary user-executor refresh work was rejected.
Closed-cache event suppression comes from `EventTypeAwareListener.dispatch` checking the source's
isClosed, independently of this barrier. An owned executor's shutdown rejects new work only through
its rejection handler. With a handler that drops work once the pool is shut down
(`CallerRunsPolicy`, `DiscardPolicy`, `DiscardOldestPolicy`), an operation admitted before `close()`
whose synchronous listener dispatch is submitted after the shutdown never has that dispatch run:
its `put`, read-through `get` or `invoke` waits forever and ignores interrupts, and a `loadAll`
caught the same way never notifies its CompletionListener while close waits out its timeout. So does
a `loadAll` whose synchronous listeners are still running at the shutdown, since its notification
task is then submitted after it. This is accepted. The spec defines neither operations racing close
nor executor shutdown, the handler is the application's choice, and a complete repair needs the
operation-versus-close coordination rejected below (an `isShutdown()` check before submission only
narrows the race). `AbortPolicy` surfaces the accepted `CacheEntryListenerException` instead, and a
shared plain `Executor` is not shut down.

### Racing operations and shutdown

The 1.1.1 “Closing a Cache” contract rejects future operational use but does not synchronize
already-running operations; “Consistency” leaves concurrent behavior implementation-dependent,
and close need not destroy contents. An operation that passed its entry check may therefore
finish after close's invalidateAll. Retained local contents are eventually reclaimed with the
cache. Do not add operation-versus-close locking for this accepted boundary.

Straggler loads, invoke, or background refresh can reach a closed loader/expiry policy.
Recorded refresh handling catches/logs failures and records load failure; policy runtime
failures use their defaults. Close's trailing invalidateAll clears refresh ownership, preventing
a later owned-refresh commit; a refresh committed before the sweep is removed by it. This
refresh-specific guard does not imply all in-progress operations are canceled. In-flight user
I/O remains the user's lifecycle responsibility.

Executor rejection reaches synchronous callers after commit; see [dispatch and commit](#dispatch-and-commit)
for draining requirements and the superseded first-event rejection mechanism. Throwing
[native extensions](#native-extensions) retain their accepted pending-notification residual.

### Destroy and iteration

destroyCache clears before closing; close retains its trailing invalidateAll as a concurrency
sweep. The required clear→close sequence does not require retaining the registry entry until
both complete: removing it first agrees with Ehcache 3, Infinispan, Coherence, and Hazelcast;
RI keeps it until close. Pin: `CacheProxyTest.destroyCache_clearsBeforeClosing`.

Explicit clear removals do not notify listeners/writers: JCache uses core's evictionListener,
not removalListener. Natively expired residents are the previously documented exception because
their cause is EXPIRED rather than EXPLICIT; do not claim clear is unconditionally event-silent.
A resident whose JCache deadline passed but whose native deadline has not (the sub-millisecond
mirror gap, or any vendor native expiry) is cleared silently like a live one, as the RI's `clear()`
is for every resident; `removeAll()` reaps the same prior as EXPIRED with an eviction.

iterator.remove shares remove(K)'s removal path, removing the last-returned key even if its value was
replaced since next. It checks closure and expiry through that operation: an entry expired in
between emits EXPIRED/eviction, not REMOVED/removal. cache2k, Infinispan, Coherence, and Hazelcast
also delegate; RI retains an unconditional inline REMOVED path (source comparison 2026-07-20).

The iterator consumes its removal opportunity after the backing removal succeeds, before
awaiting listeners. A post-commit listener failure must not permit another removal without
`next()`, while a writer failure before commit leaves the original entry and retry opportunity.
Pins: `CacheProxyTest.iterator_remove_listenerFails_doesNotRemoveReplacement`,
`iterator_remove_listenerFails_doesNotDeleteTwice`, and `iterator_remove_writerFails_remainsRetryable`.

`next()` copies an entry before recording it, so one that fails to copy is skipped without counting
a hit or becoming the entry `remove()` deletes; the RI likewise converts before remembering its
last entry. Pin: `CacheProxyTest.iterator_next_copierFails_doesNotReturnTheEntry`. The hit is
counted in `next()`, once a value is returned; the RI and cache2k count it when `hasNext()` stages
the entry, Ehcache 3 and Hazelcast in `next()`.
