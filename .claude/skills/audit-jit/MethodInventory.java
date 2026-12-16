import java.io.File;
import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.jar.JarFile;

/**
 * Lists the methods in a library jar that C2 does not inline even at a hot call. Given an older jar
 * as well, lists only those that have grown past the limit of a hot or of a cold call since then.
 */
public final class MethodInventory {
  /** FreqInlineSize, the most bytecodes that C2 inlines at a hot call. */
  private static final int HOT = 325;
  /** MaxInlineSize, the most that it inlines at a cold one. */
  private static final int COLD = 35;

  private MethodInventory() {}

  public static void main(String[] args) throws IOException {
    if ((args.length != 1) && (args.length != 2)) {
      throw new IllegalArgumentException(
          "Usage: java MethodInventory.java <library.jar> [older.jar]");
    }
    var sizes = sizes(args[0]);
    var older = (args.length == 2) ? sizes(args[1]) : new TreeMap<String, Integer>();
    System.out.println("older\tbytes\tmethod");
    sizes.forEach((method, bytes) -> {
      int before = older.getOrDefault(method, largestOverload(older, method));
      boolean hot = (before <= HOT) && (bytes > HOT);
      // A constructor has the hot limit at every call
      boolean cold = (before > 0) && (before <= COLD) && (bytes > COLD) && !method.contains(".<");
      if (hot || cold) {
        System.out.printf("%d\t%d\t%s%n", before, bytes, method);
      }
    });
  }

  /** Returns the size of the largest method with the name, as its signature may have changed. */
  private static int largestOverload(NavigableMap<String, Integer> sizes, String method) {
    String name = method.substring(0, method.indexOf('(') + 1);
    return sizes.subMap(name, name + Character.MAX_VALUE).values().stream()
        .mapToInt(Integer::intValue).max().orElse(0);
  }

  /** Returns the bytecode sizes of the methods, including generated and synthetic ones. */
  private static NavigableMap<String, Integer> sizes(String path) throws IOException {
    var sizes = new TreeMap<String, Integer>();
    try (var jar = new JarFile(new File(path), true, JarFile.OPEN_READ, Runtime.version())) {
      for (var entry : jar.versionedStream().filter(e -> e.getName().endsWith(".class")).toList()) {
        try (var input = jar.getInputStream(entry)) {
          var type = ClassFile.of().parse(input.readAllBytes());
          for (var method : type.methods()) {
            // javac numbers the lambdas anew in each build
            String name = method.methodName().stringValue()
                .replaceAll("^(lambda\\$.*)\\$\\d+$", "$1");
            method.findAttribute(Attributes.code())
                .ifPresent(code -> sizes.merge(type.thisClass().asInternalName() + '.' + name
                    + method.methodType().stringValue(), code.codeLength(), Math::max));
          }
        }
      }
    }
    if (sizes.isEmpty()) {
      throw new IllegalArgumentException("No methods with code in " + path);
    }
    return sizes;
  }
}
