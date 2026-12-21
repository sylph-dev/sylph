package sylph.agent;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import sylph.plugin.SylphPlugin;

/**
 * Compiles a plugin source directory into a loadable jar using the in-process JDK compiler, and
 * scaffolds new plugin projects. Layout of a plugin source dir:
 *
 * <pre>
 *   &lt;id&gt;/plugin.properties        id=..., main=fully.qualified.PluginClass (optional: auto-detected)
 *   &lt;id&gt;/src/**&#47;*.java           sources (compiled against the sylph.plugin API only)
 *   &lt;id&gt;/resources/**             optional resources copied into the jar
 * </pre>
 */
public final class PluginBuilder {
  private PluginBuilder() {}

  /** Classpath entry providing the {@code sylph.plugin} API for compilation. */
  static Path apiClasspath() {
    String root = System.getProperty("sylph.root");
    if (root != null && !root.isBlank()) {
      Path apiJar = Path.of(root, "build", "sylph-plugin-api.jar");
      if (Files.isRegularFile(apiJar)) {
        return apiJar;
      }
    }
    try {
      return Path.of(SylphPlugin.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    } catch (Exception e) {
      throw new IllegalStateException("Cannot locate the sylph.plugin API classes for compilation", e);
    }
  }

  public static Map<String, Object> build(Path srcDir, Path outJar) throws IOException {
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    if (jc == null) {
      throw new IllegalStateException("No system Java compiler available (run Sylph on a JDK, not a JRE)");
    }
    Path sources = Files.isDirectory(srcDir.resolve("src")) ? srcDir.resolve("src") : srcDir;
    List<Path> javaFiles;
    try (Stream<Path> s = Files.walk(sources)) {
      javaFiles = s.filter(p -> p.toString().endsWith(".java"))
          .filter(p -> !p.toString().contains("/build/"))
          .sorted()
          .toList();
    }
    if (javaFiles.isEmpty()) {
      throw new IllegalArgumentException("No .java sources under " + sources);
    }
    Path classes = Files.createTempDirectory("sylph-plugin-build-");
    long t0 = System.nanoTime();
    try {
      DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
      try (StandardJavaFileManager fm = jc.getStandardFileManager(diags, null, StandardCharsets.UTF_8)) {
        Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(javaFiles);
        List<String> opts = List.of(
            "--release", "17",
            "-d", classes.toString(),
            "-cp", apiClasspath().toString(),
            "-encoding", "UTF-8",
            "-Xlint:-options");
        boolean ok = jc.getTask(null, fm, diags, opts, null, units).call();
        if (!ok) {
          StringBuilder sb = new StringBuilder("Plugin compilation failed:\n");
          int n = 0;
          for (Diagnostic<? extends JavaFileObject> d : diags.getDiagnostics()) {
            if (d.getKind() != Diagnostic.Kind.ERROR) continue;
            String file = d.getSource() != null ? Path.of(d.getSource().toUri()).getFileName().toString() : "?";
            sb.append(file).append(':').append(d.getLineNumber()).append(": ").append(d.getMessage(null)).append('\n');
            if (++n >= 30) break;
          }
          throw new IllegalArgumentException(sb.toString().trim());
        }
      }
      Path res = srcDir.resolve("resources");
      if (Files.isDirectory(res)) {
        copyTree(res, classes);
      }
      Properties props = new Properties();
      Path propsFile = srcDir.resolve("plugin.properties");
      if (Files.isRegularFile(propsFile)) {
        try (var r = Files.newBufferedReader(propsFile, StandardCharsets.UTF_8)) {
          props.load(r);
        }
      }
      Path services = classes.resolve("META-INF/services/sylph.plugin.SylphPlugin");
      List<String> mains = new ArrayList<>();
      if (Files.isRegularFile(services)) {
        for (String line : Files.readAllLines(services, StandardCharsets.UTF_8)) {
          if (!line.isBlank() && !line.trim().startsWith("#")) mains.add(line.trim());
        }
      } else {
        String main = props.getProperty("main");
        if (main != null && !main.isBlank()) {
          mains.add(main.trim());
        } else {
          mains.addAll(detectPluginClasses(classes));
        }
        if (mains.isEmpty()) {
          throw new IllegalArgumentException(
              "No SylphPlugin implementation found; add 'main=<class>' to plugin.properties");
        }
        Files.createDirectories(services.getParent());
        Files.writeString(services, String.join("\n", mains) + "\n", StandardCharsets.UTF_8);
      }
      Files.createDirectories(outJar.toAbsolutePath().getParent());
      Path tmpJar = outJar.resolveSibling(outJar.getFileName() + ".tmp");
      Manifest mf = new Manifest();
      mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
      mf.getMainAttributes().putValue("Sylph-Plugin-Classes", String.join(",", mains));
      if (props.getProperty("id") != null) {
        mf.getMainAttributes().putValue("Sylph-Plugin-Id", props.getProperty("id"));
      }
      int entries = 0;
      try (OutputStream os = Files.newOutputStream(tmpJar); JarOutputStream jos = new JarOutputStream(os, mf);
          Stream<Path> walk = Files.walk(classes)) {
        for (Path p : walk.sorted().toList()) {
          if (Files.isDirectory(p)) continue;
          String name = classes.relativize(p).toString().replace('\\', '/');
          if (name.equals("META-INF/MANIFEST.MF")) continue;
          jos.putNextEntry(new JarEntry(name));
          jos.write(Files.readAllBytes(p));
          jos.closeEntry();
          entries++;
        }
      }
      Files.move(tmpJar, outJar, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
          java.nio.file.StandardCopyOption.ATOMIC_MOVE);
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("jar", outJar.toString());
      out.put("sources", javaFiles.size());
      out.put("entries", entries);
      out.put("plugin_classes", mains);
      out.put("build_ms", (System.nanoTime() - t0) / 1_000_000);
      return out;
    } finally {
      try (Stream<Path> walk = Files.walk(classes)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> {
          try {
            Files.deleteIfExists(p);
          } catch (IOException ignored) {
            // temp cleanup
          }
        });
      }
    }
  }

  private static List<String> detectPluginClasses(Path classes) throws IOException {
    List<String> names = new ArrayList<>();
    try (Stream<Path> walk = Files.walk(classes)) {
      for (Path p : walk.filter(f -> f.toString().endsWith(".class") && !f.toString().contains("$")).toList()) {
        names.add(classes.relativize(p).toString().replace('/', '.').replaceFirst("\\.class$", ""));
      }
    }
    List<String> found = new ArrayList<>();
    try (URLClassLoader cl = new URLClassLoader(new URL[] {classes.toUri().toURL()},
        new PluginManager.ApiOnlyParentLoader(SylphPlugin.class.getClassLoader()))) {
      for (String n : names) {
        try {
          Class<?> c = Class.forName(n, false, cl);
          if (SylphPlugin.class.isAssignableFrom(c) && !c.isInterface()
              && !java.lang.reflect.Modifier.isAbstract(c.getModifiers())) {
            found.add(n);
          }
        } catch (Throwable ignored) {
          // not loadable in isolation; skip
        }
      }
    }
    return found;
  }

  private static void copyTree(Path from, Path to) throws IOException {
    try (Stream<Path> walk = Files.walk(from)) {
      for (Path p : walk.toList()) {
        Path dst = to.resolve(from.relativize(p).toString());
        if (Files.isDirectory(p)) {
          Files.createDirectories(dst);
        } else {
          Files.createDirectories(dst.getParent());
          Files.copy(p, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
      }
    }
  }

  /** Creates {@code <pluginsDir>/<id>/} with plugin.properties, a sample plugin class and README. */
  public static Path scaffold(Path pluginsDir, String id) throws IOException {
    if (id == null || !id.matches("[a-z0-9]{1,24}")) {
      throw new IllegalArgumentException("Plugin id must match [a-z0-9]{1,24}");
    }
    Path dir = pluginsDir.resolve(id);
    if (Files.exists(dir)) {
      throw new IllegalStateException("Already exists: " + dir);
    }
    String cls = Character.toUpperCase(id.charAt(0)) + id.substring(1) + "Plugin";
    String pkg = "sylph.plugins." + id;
    Path srcDir = dir.resolve("src").resolve(pkg.replace('.', '/'));
    Files.createDirectories(srcDir);
    Files.writeString(dir.resolve("plugin.properties"),
        "id=" + id + "\nmain=" + pkg + "." + cls + "\n", StandardCharsets.UTF_8);
    String java = """
        package %PKG%;

        import java.util.List;
        import java.util.Map;
        import java.util.Set;
        import sylph.plugin.Capabilities;
        import sylph.plugin.PluginContext;
        import sylph.plugin.PluginPanel;
        import sylph.plugin.PluginTool;
        import sylph.plugin.Panels;
        import sylph.plugin.Schema;
        import sylph.plugin.SylphPlugin;

        /** Sylph plugin '%ID%'. Tools appear as plugin_%ID%_<name>; panels in the web console Panels menu. */
        public final class %CLS% implements SylphPlugin {
          private PluginContext ctx;

          @Override public String id() { return "%ID%"; }
          @Override public String description() { return "Custom Sylph plugin for %ID%"; }
          @Override public Set<String> capabilities() { return Set.of(Capabilities.READ, Capabilities.STEP); }
          @Override public void onLoad(PluginContext ctx) { this.ctx = ctx; ctx.log("hello from %ID%"); }

          @Override
          public List<PluginTool> tools() {
            return List.of(
                PluginTool.of("status", "Frame counter and ROM title (example tool)",
                    args -> Map.of("frame", ctx.frame(), "title", ctx.romTitle())),
                PluginTool.of("wait", "Idle N frames in-process (example of ctx.call)",
                    Schema.object("frames", Schema.prop("integer", 60, "Frames to idle")),
                    args -> ctx.call("sylph_step", Map.of("frames",
                        ((Number) args.getOrDefault("frames", 60)).intValue()))));
          }

          @Override
          public List<PluginPanel> panels() {
            return List.of(PluginPanel.hud("status", "%ID%", () -> Panels.panel(
                Panels.kv("Frame", ctx.frame(), "Tainted", ctx.tainted()))));
          }
        }
        """.replace("%PKG%", pkg).replace("%CLS%", cls).replace("%ID%", id);
    Files.writeString(srcDir.resolve(cls + ".java"), java, StandardCharsets.UTF_8);
    Files.writeString(dir.resolve("README.md"), """
        # Sylph plugin `%ID%`

        Build + (re)load into a running Sylph:  `sylph_plugin(op="build", dir="%ID%")`
        CLI build:  `./sylph plugin build <path-to-this-dir>`

        Tools are exposed as `plugin_%ID%_<tool>`; panels appear in the web console's **Panels** menu.
        Only the `sylph.plugin` API is visible to plugin code (see AGENTS.md -> Plugins).
        """.replace("%ID%", id), StandardCharsets.UTF_8);
    return dir;
  }
}
