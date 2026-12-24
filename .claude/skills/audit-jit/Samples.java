import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.FutureTask;

import instructive.agent.CodeKind;
import instructive.agent.Sampler;

/**
 * Runs a main class and writes where the Instructive profiler found its compiled code executing, as
 * lines of the method, compile id, instruction address and number of samples.
 * <p>
 * usage: Samples {@code <output file> <seconds to skip> <main class> [arguments]}
 */
public final class Samples {

  private Samples() {}

  /** Samples from the end of the delay until the target returns. */
  public static void main(String[] args) throws Exception {
    if (!Sampler.codeCacheAvailable() || !Sampler.methodTrackingAvailable()) {
      throw new IllegalStateException("Missing code cache metadata or method tracking");
    }
    var start = new FutureTask<>(() -> {
      try {
        Thread.sleep(1_000 * Long.parseLong(args[1]));
      } catch (InterruptedException e) {
        return false;
      }
      return Sampler.start();
    });
    boolean stopped;
    var starter = new Thread(start);
    starter.start();
    try {
      Class.forName(args[2]).getMethod("main", String[].class)
          .invoke(null, (Object) Arrays.copyOfRange(args, 3, args.length));
    } finally {
      starter.interrupt();
      starter.join();
      stopped = Sampler.stop();
    }
    if (!start.get() || !stopped) {
      throw new IllegalStateException("No sampling window. Check the delay and agent settings.");
    }

    var counts = Sampler.kindCounts();
    long total = counts.values().stream().mapToLong(Long::longValue).sum();
    System.err.printf("%d CPU samples, %.1f%% in compiled code%n",
        total, (100.0 * counts.getOrDefault(CodeKind.COMPILED, 0L)) / Math.max(1, total));

    var rows = new StringBuilder();
    Sampler.forEachMethod(profile -> {
      // Linked stub samples already count at the call in the compiled method
      if (profile.isStub() || (profile.total() == 0)) {
        return;
      }
      var method = profile.snapshot();
      for (int offset = 0; offset < method.profileLength(); offset += method.bytesPerCount()) {
        int count = method.count(offset);
        if (count > 0) {
          rows.append(method.name()).append('\t').append(method.compileId()).append('\t')
              .append(method.address() + offset).append('\t').append(count).append('\n');
        }
      }
    });
    if (rows.isEmpty()) {
      throw new IllegalStateException("No compiled instruction samples to export");
    }
    Files.writeString(Path.of(args[0]), rows);
  }
}
