import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.AsyncLoadingCache;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.LoadingCache;

/**
 * Prints the bytes that each public operation allocates on a resident entry and the calls that C2
 * did not inline into it. It counts allocations on the calling thread without timing the calls.
 * <p>
 * Each operation and configuration runs in its own JVM once per profile: {@code hit} only finds the
 * key, {@code miss} also missed while warming up, {@code trap} compiles the branches that the
 * profile never took (JDK 23+), {@code types} warmed up other cache configurations as well, and
 * {@code fill} warmed up on a cache that started empty and whose keys are read uniformly. The calls
 * are read from the inlining trees of JDK 21+, and an older JVM prints a question mark.
 */
public final class HitProbe {
  private static final String[] PROFILES = { "hit", "miss", "trap", "types", "fill" };
  private static final String[] CONFIGURATIONS = {
    "unbounded", "size", "stats", "write", "access", "variable", "refresh", "weakKeys"
  };
  private static final String[] OPERATIONS = {
    "getIfPresent", "get", "loading.get", "put", "quiet",
    "map.get", "map.containsKey", "map.put", "map.putIfAbsent", "map.computeIfAbsent",
    "map.computeIfPresent", "map.compute", "map.merge", "map.replace", "map.replaceIf",
    "async.getIfPresent", "async.get", "async.getFuture", "async.loading.get", "async.put",
    "async.map.get", "async.map.put", "async.map.putIfAbsent", "async.map.computeIfAbsent",
    "async.map.compute", "async.map.replace",
    "async.sync.getIfPresent", "async.sync.get", "async.sync.put", "async.sync.map.get",
    "async.sync.map.containsKey", "async.sync.map.putIfAbsent", "async.sync.map.computeIfAbsent",
    "control",
  };

  private static final String VIRTUAL = "virtual call";
  private static final String PACKAGE = "com.github.benmanes.caffeine.cache.";
  // An on-stack replacement names its loop's bytecode between the method and its size
  private static final Pattern COMPILED = Pattern.compile(
      " *\\d+ +\\d+ +([^\\d]*) (\\d) +(\\S+::\\S+)(?: @ \\d+)? (\\(\\d+ bytes\\))");
  private static final Pattern CALL = Pattern.compile(
      "@ (\\d+) +(\\S+::\\S+ \\(\\d+ bytes\\)) +(.*)");
  private static final Pattern INLINED = Pattern.compile("^(inline \\(hot\\)|accessor)");
  private static final Pattern REFUSED = Pattern.compile("(hot method too big"
      + "|already compiled into a big method|size > DesiredMethodLimit|NodeCountInliningCutoff"
      + "|inlining too deep|" + VIRTUAL + ')');
  // The limits of a call that the profile rarely reached, which also apply if it became hot later
  private static final Pattern REFUSED_COLD = Pattern.compile("^(?:failed to inline: )?"
      + "(too big|already compiled into a medium method|low call site frequency)");

  private static final Object ABSENT = new Object();
  private static final int WARMUPS = 8_000;
  private static final int ROUNDS = 1_000;
  private static final int KEYS = 1024;
  private static final int FILL = 64 * KEYS;

  private static int matches;

  private HitProbe() {}

  /** Sweeps the operations and configurations that contain a match for the optional patterns. */
  public static void main(String[] args) throws Exception {
    if ((args.length >= 4) && args[0].equals("cell")) {
      measure(args[1], args[2], args[3], (args.length > 4) ? Integer.parseInt(args[4]) : 0);
      return;
    }
    var operation = Pattern.compile((args.length > 0) ? args[0] : "");
    var configuration = Pattern.compile((args.length > 1) ? args[1] : "");
    var workers = Executors.newFixedThreadPool(
        Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
    var rows = new ArrayList<Future<String>>();
    for (String op : OPERATIONS) {
      for (String config : CONFIGURATIONS) {
        if (operation.matcher(op).find() && configuration.matcher(config).find()) {
          rows.add(workers.submit(() -> row(op, config)));
        }
      }
    }
    workers.shutdown();
    System.out.println("operation\tconfiguration\t" + String.join("\t", PROFILES)
        + "\tvirtual (types)\trefused (hit)\trefused (fill)\trefused cold (hit)");
    for (var row : rows) {
      System.out.println(row.get());
    }
  }

  /** Runs one operation and configuration under each profile. */
  private static String row(String op, String config) throws IOException, InterruptedException {
    var trees = new HashMap<String, Map<String, List<Call>>>();
    var row = new ArrayList<>(List.of(op, config));
    for (String profile : PROFILES) {
      String[] output = fork(op, config, profile);
      row.add(output[output.length - 1]);
      trees.put(profile, trees(output));
    }
    // Entering the methods refused for a cold reason as well would mostly add maintenance
    List<Call> hit = calls(trees.get("hit"), call -> call.matches(REFUSED));
    List<Call> types = calls(trees.get("types"), call -> call.matches(REFUSED));
    row.add(types.isEmpty() ? "?" : String.valueOf(types.stream()
        .filter(call -> call.decision.endsWith(VIRTUAL)).map(Call::method).distinct().count()));
    row.add(refused(hit, REFUSED, Call::method));

    // The call sites on the path of a hit, since the fill compiles the path of a miss as well
    Set<String> path = hit.stream()
        .filter(call -> call.matches(INLINED) || call.matches(REFUSED))
        .map(call -> call.site).collect(Collectors.toSet());
    List<Call> fill = calls(trees.get("fill"), call -> path.contains(call.site)
        && (call.matches(REFUSED) || call.matches(REFUSED_COLD)));
    fill.removeIf(call -> !path.contains(call.site));
    row.add(refused(fill, REFUSED_COLD, Call::method));

    // The call sites, since a method compiled by its inserts also has calls that a hit never makes
    row.add(refused(hit, REFUSED_COLD, call -> call.site));
    return String.join("\t", row);
  }

  /** Returns the names of the calls refused for the reasons in the pattern, with the reason. */
  private static String refused(List<Call> calls, Pattern reasons, Function<Call, String> name) {
    var refused = new LinkedHashSet<String>();
    for (var call : calls) {
      var reason = reasons.matcher(call.decision);
      if (reason.find()) {
        refused.add(name.apply(call) + ' ' + reason.group(1));
      }
    }
    return calls.isEmpty() ? "?" : refused.isEmpty() ? "-" : String.join("; ", refused);
  }

  /** Returns the output of a JVM that measures the cell, whose last line is the bytes per call. */
  private static String[] fork(String op, String config, String profile)
      throws IOException, InterruptedException {
    var command = new ArrayList<>(List.of(
        System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
        "-Xmx256m", "-cp", System.getProperty("java.class.path"),
        // Compiling in the foreground prints each tree after the method that it belongs to
        "-Xbatch", "-XX:+UnlockDiagnosticVMOptions", "-XX:CompileCommand=quiet"));
    for (String methods : new String[] { "HitProbe*::*", PACKAGE + "*::*" }) {
      for (String option : new String[] { "PrintCompilation", "PrintInlining" }) {
        command.add("-XX:CompileCommand=option," + methods + ',' + option);
      }
    }
    if (profile.equals("trap")) {
      command.add("-XX:PerMethodTrapLimit=0");
    }
    command.addAll(List.of("HitProbe", "cell", op, config, profile));
    var process = new ProcessBuilder(command).redirectErrorStream(true).start();
    var output = new String(process.getInputStream().readAllBytes()).split("\\R");
    if (process.waitFor() != 0) {
      throw new IllegalStateException(String.join("\n", output));
    }
    return output;
  }

  /** Returns the calls in the last C2 inlining tree printed for each method. */
  private static Map<String, List<Call>> trees(String[] output) {
    var trees = new HashMap<String, List<Call>>();
    var callers = new TreeMap<Integer, String>();
    var tree = new ArrayList<Call>();
    for (String line : output) {
      var compiled = COMPILED.matcher(line);
      var call = CALL.matcher(line);
      if (!compiled.lookingAt()) {
        if (call.find() && !callers.isEmpty()) {
          // A call is indented below the method that makes it
          callers.tailMap(call.start()).clear();
          tree.add(new Call(callers.lastEntry().getValue(), call));
          callers.put(call.start(), call.group(2));
        }
      } else if (!line.contains("made not entrant") && !line.contains("made zombie")) {
        String method = compiled.group(3) + ' ' + compiled.group(4);
        tree = new ArrayList<>();
        callers.clear();
        callers.put(-1, method);
        if (compiled.group(2).equals("4") && !compiled.group(1).contains("%")) {
          trees.put(method, tree);
        }
      }
    }
    return trees;
  }

  /** Returns the calls in the loop and, in turn, in the methods called out of line that match. */
  private static List<Call> calls(Map<String, List<Call>> trees, Predicate<Call> follow) {
    var methods = new ArrayDeque<String>();
    trees.keySet().stream()
        .filter(name -> name.startsWith("HitProbe::loop "))
        .forEach(methods::add);
    var visited = new HashSet<String>(methods);
    var calls = new ArrayList<Call>();
    while (!methods.isEmpty()) {
      for (var call : trees.getOrDefault(methods.remove(), List.of())) {
        calls.add(call);
        if (follow.test(call) && visited.add(call.callee)) {
          methods.add(call.callee);
        }
      }
    }
    return calls;
  }

  /** A call in an inlining tree and what C2 decided about it. */
  private static final class Call {
    final String decision;
    final String callee;
    final String site;

    Call(String caller, Matcher call) {
      callee = call.group(2);
      decision = call.group(3).strip();
      site = simple(caller) + '@' + call.group(1) + ' ' + simple(callee);
    }

    boolean matches(Pattern pattern) {
      return pattern.matcher(decision).find();
    }

    String method() {
      return simple(callee);
    }

    /** Returns the method without the library's package or a lambda's address. */
    private static String simple(String method) {
      return method.replace(PACKAGE, "").replaceAll("/0x\\w+", "");
    }
  }

  /* --------------- Measured JVM --------------- */

  /** Warms the operation under the profile and prints the bytes per call on resident entries. */
  @SuppressWarnings("deprecation")
  private static void measure(String name, String config, String profile, int seconds) {
    if (profile.equals("fill")) {
      fill(new Target(name, config, FILL));
    }
    var targets = new ArrayList<Target>();
    targets.add(Target.resident(name, config));
    if (profile.equals("types")) {
      for (String other : new String[] {"size", "write", "access", "stats", "weakKeys"}) {
        if (!other.equals(config)) {
          targets.add(Target.resident(name, other));
        }
      }
    }
    for (int i = 0; i < WARMUPS; i++) {
      var target = targets.get(i % targets.size());
      boolean miss = profile.equals("miss") && ((i & 15) == 0);
      if (miss) {
        target.cache.invalidate(target.lookups[i & (KEYS - 1)]);
      }
      loop(target.operation, target.lookups);
      if (miss) {
        target.populate(target.keys);
      }
    }
    var target = targets.get(0);
    for (int i = 0; i < WARMUPS; i++) {
      loop(target.operation, target.lookups);
    }

    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    if (!threads.isThreadAllocatedMemoryEnabled()) {
      throw new IllegalStateException("Thread allocation counters are disabled");
    }
    long self = Thread.currentThread().getId();
    long before = threads.getThreadAllocatedBytes(self);
    for (int i = 0; i < ROUNDS; i++) {
      loop(target.operation, target.lookups);
    }
    long allocated = threads.getThreadAllocatedBytes(self) - before;
    System.out.printf(Locale.ROOT, "%n%.1f%n", allocated / ((double) ROUNDS * KEYS));

    // Continue for a profiler to sample
    long end = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
    while ((System.nanoTime() - end) < 0) {
      loop(target.operation, target.lookups);
    }
  }

  /** Runs the operation on an empty cache until it holds every key, so it is compiled on misses. */
  private static void fill(Target target) {
    var random = new SplittableRandom(1);
    var lookups = new Integer[KEYS];
    for (int i = 0; i < WARMUPS; i++) {
      // Exercise equals on repeat lookups. Weak keys share the same instances.
      var sample = ((i & 1) == 0) ? target.keys : target.lookups;
      for (int j = 0; j < KEYS; j++) {
        lookups[j] = sample[random.nextInt(FILL)];
      }
      loop(target.operation, lookups);
      target.populate(lookups);
    }
  }

  /** Consumes each result by identity, which neither publishes it nor reads its fields. */
  private static void loop(Function<Integer, Object> operation, Integer[] lookups) {
    int found = 0;
    for (int i = 0; i < KEYS; i++) {
      if (operation.apply(lookups[i]) == ABSENT) {
        found++;
      }
    }
    matches += found;
  }

  /** A cache, its keys and the operation under test. */
  private static final class Target {
    final CompletableFuture<Integer> future = CompletableFuture.completedFuture(1);
    final CompletableFuture<Integer> other = CompletableFuture.completedFuture(2);
    final Integer[] lookups;
    final Integer[] keys;
    final AsyncCache<Integer, Integer> async;
    final Cache<Integer, Integer> cache;
    final Function<Integer, Object> operation;
    final Integer value = 1;
    int writes;

    Target(String name, String config, int size) {
      var builder = builder(config, size);
      boolean loading = name.contains("loading") || config.equals("refresh");
      if (name.startsWith("async")) {
        async = loading ? builder.buildAsync(key -> key) : builder.buildAsync();
        cache = async.synchronous();
      } else {
        async = null;
        cache = loading ? builder.build(key -> key) : builder.build();
      }
      keys = new Integer[size];
      lookups = new Integer[size];
      for (int i = 0; i < size; i++) {
        keys[i] = Integer.valueOf(i + 1_000_000);
        // An equal key exercises the map's equality check, but a weak key is matched by identity
        lookups[i] = config.equals("weakKeys") ? keys[i] : Integer.valueOf(i + 1_000_000);
      }
      operation = operation(name);
    }

    /** Returns a cache that holds each key and that records its reads. */
    static Target resident(String name, String config) {
      var target = new Target(name, config, KEYS);
      for (int i = 0; i < 6 * KEYS; i++) {
        target.cache.put(i, target.value); // reads are recorded once the sketch is initialized
      }
      target.cache.invalidateAll();
      target.populate(target.keys);
      return target;
    }

    /** Returns another value in each pass, as the cache skips work if an entry keeps its value. */
    Integer nextValue() {
      return ((writes++ / KEYS) & 1) + 1;
    }

    /** Returns another completed future in each pass. */
    CompletableFuture<Integer> nextFuture() {
      return (((writes++ / KEYS) & 1) == 0) ? future : other;
    }

    void populate(Integer[] entries) {
      for (Integer key : entries) {
        if (cache.policy().getIfPresentQuietly(key) == null) {
          cache.put(key, value);
        }
      }
    }

    private static Caffeine<Object, Object> builder(String config, int size) {
      var builder = Caffeine.newBuilder().executor(Runnable::run);
      if (!config.equals("unbounded")) {
        // Past half its maximum a filling cache runs maintenance here that traps in a loading read,
        // which C2 would then compile again on hits
        builder.maximumSize(4L * size).ticker(() -> 1_000_000L);
      }
      switch (config) {
        case "unbounded": case "size": return builder;
        case "stats": return builder.recordStats();
        case "weakKeys": return builder.weakKeys();
        case "write": return builder.expireAfterWrite(Duration.ofDays(1));
        case "access": return builder.expireAfterAccess(Duration.ofDays(1));
        case "refresh": return builder.refreshAfterWrite(Duration.ofDays(1));
        case "variable":
          var day = Duration.ofDays(1);
          return builder.expireAfter(Expiry.accessing((key, value) -> day));
        default: throw new IllegalArgumentException(config);
      }
    }

    private Function<Integer, Object> operation(String name) {
      Map<Integer, Integer> map = cache.asMap();
      // Created once, so that the bytes are the cache's own
      Function<Integer, Integer> load = key -> key;
      BiFunction<Integer, Integer, Integer> replace = (key, oldValue) -> nextValue();
      BiFunction<Integer, CompletableFuture<Integer>, CompletableFuture<Integer>> replaceFuture =
          (key, oldValue) -> nextFuture();
      Function<Integer, CompletableFuture<Integer>> loadFuture = key -> future;
      BiFunction<Integer, Executor, CompletableFuture<Integer>> loadAsync = (key, e) -> future;
      switch (name) {
        case "getIfPresent": case "async.sync.getIfPresent": return cache::getIfPresent;
        case "get": case "async.sync.get": return key -> cache.get(key, load);
        case "loading.get": return ((LoadingCache<Integer, Integer>) cache)::get;
        case "put": case "async.sync.put":
          return key -> {
            cache.put(key, nextValue());
            return null;
          };
        case "quiet": return cache.policy()::getIfPresentQuietly;
        case "map.get": case "async.sync.map.get": return map::get;
        case "map.containsKey": case "async.sync.map.containsKey": return map::containsKey;
        case "map.put": return key -> map.put(key, nextValue());
        case "map.putIfAbsent": case "async.sync.map.putIfAbsent":
          return key -> map.putIfAbsent(key, value);
        case "map.computeIfAbsent": case "async.sync.map.computeIfAbsent":
          return key -> map.computeIfAbsent(key, load);
        case "map.computeIfPresent": return key -> map.computeIfPresent(key, (k, v) -> v);
        case "map.compute": return key -> map.compute(key, replace);
        case "map.merge":
          return key -> map.merge(key, nextValue(), (oldValue, newValue) -> newValue);
        case "map.replace": return key -> map.replace(key, nextValue());
        case "map.replaceIf": return key -> map.replace(key, value, value);
        case "async.getIfPresent": return async::getIfPresent;
        case "async.get": return key -> async.get(key, load);
        case "async.getFuture": return key -> async.get(key, loadAsync);
        case "async.loading.get": return ((AsyncLoadingCache<Integer, Integer>) async)::get;
        case "async.put":
          return key -> {
            async.put(key, nextFuture());
            return null;
          };
        case "async.map.get": return async.asMap()::get;
        case "async.map.put": return key -> async.asMap().put(key, nextFuture());
        case "async.map.replace": return key -> async.asMap().replace(key, nextFuture());
        case "async.map.compute": return key -> async.asMap().compute(key, replaceFuture);
        case "async.map.putIfAbsent": return key -> async.asMap().putIfAbsent(key, future);
        case "async.map.computeIfAbsent":
          return key -> async.asMap().computeIfAbsent(key, loadFuture);
        case "control": // allocates an adapter that only a miss publishes
          return key -> {
            Function<Integer, Integer> adapter = k -> key;
            var present = cache.getIfPresent(key);
            return (present == null) ? cache.get(key, adapter) : present;
          };
        default: throw new IllegalArgumentException(name);
      }
    }
  }
}
