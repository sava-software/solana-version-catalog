import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Dependency-free tests: runs of the helper as a process, and one test that sets its stop flag from inside.
 * Add --gradle /existing/bin/gradle for offline integration.
 */
class PropagationTests {

  static final String OLD = "25.1.0";
  static final String TARGET = "25.1.1";
  /**
   * Text that quotes a secret where its end is not plain, each with what the masking is to make of it. A
   * backslash before a quote reads two ways, as an escape that keeps the quote inside the value and as the
   * value's last character; so does a comma or a semicolon in a value without quotes, as its end and as
   * part of it. Each value is read each way on its own, and what any reading hides stays hidden. The word
   * after each value stays, so that hiding the rest of the line does not pass.
   */
  static final List<List<String>> MASKING = List.of(
      // A quote escaped inside a value stays inside it, in a plain value and in one quoted within a string.
      List.of("password=\"ab\\\"in-quote-tail\" kept", "password=[redacted] kept"),
      List.of("{\\\"password\\\":\\\"cd\\\\\\\"in-nested-tail\\\"} and", "{\\\"password\\\":[redacted]} and"),
      // Each value on its own: the first ends in a backslash, which is no escape, and the second holds an escaped quote.
      List.of("password=\"in-first\\\" and token=\"ab\\\"in-mixed-tail\" kept", "password=[redacted] kept"),
      // The search for the next name goes on from the end the escape gives too: only from there is the last name one.
      List.of("password=\"a\\\" token=\"b password=\"in-escape-end kept\" more", "password=[redacted] more"),
      // An escaped backslash does not hide the quote that closes the value, nor does an escaped opening one a plain close.
      List.of("password=\"in-backslash\\\\\" shown", "password=[redacted] shown"),
      List.of("{\\\"password\\\":\\\"in-plain-close\" kept", "{\\\"password\\\":[redacted] kept"),
      // Read the other way, the quote closes the value and a secret of its own follows, by name or after a scheme word.
      List.of("password=\"x\\\" and token=\"in-other-reading\" or", "password=[redacted] or"),
      List.of("password=\"p\\\" Bearer \"in-scheme-reading\" end", "password=[redacted] end"),
      // What looks like prose after a scheme word is none where its end lies inside a value.
      List.of("Bearer token\":\",in-prose-view\" last", "Bearer [redacted] last"),
      // A credential after a scheme word runs on through a masked value: where the readings agree, where only
      // the other reading takes the value for one, and where only the escape reading takes all of it.
      List.of("Bearer k=token=\"a b\"in-view-tail last", "Bearer [redacted] last"),
      List.of("password=\"q\\\" Bearer k=token=\"c d\"in-other-view-tail more", "password=[redacted] more"),
      List.of("Bearer k=token=\"e\\\" f\"in-escape-view-tail last", "Bearer [redacted] last"),
      // Masking an address keeps the backslashes that end it, or the quote after them would close the value.
      List.of("password=\"https://h.example/x?q=in-url-query\\\"in-url-tail\" after", "password=[redacted] after"),
      List.of("{\\\"token\\\":\\\"https://h.example/a\\\\\\\"in-nested-url\\\"} done", "{\\\"token\\\":[redacted]} done"),
      List.of("password=\"https://h.example/a\\b\\\"in-mid-tail\" after", "password=[redacted] after"),
      // A single quote opens a value as a double one does.
      List.of("password='in-single in-quoted' after", "password=[redacted] after"),
      // A value without quotes runs on through commas and semicolons to white space.
      List.of("token=in-unquoted, then", "token=[redacted] then"),
      List.of("password=in-comma,in-rest;in-more next", "password=[redacted] next"),
      // Read the other way, the comma or semicolon ends the value and a secret of its own follows, by name or
      // after a scheme word, with or without a value before the comma.
      List.of("password=b,token=\"in-after in-comma\" next", "password=[redacted] next"),
      List.of("password=c;Bearer in-after-semicolon next", "password=[redacted] [redacted] next"),
      // And the search goes on from the end at white space too: only from there is the last name one.
      List.of("password=e,token=\"x password=\"in-space-end kept\" more", "password=[redacted] more"),
      List.of("token= ,password=\"in-retry in-quoted\" done", "token= [redacted] done"),
      // Read as part of the value, the comma takes a scheme word in with it and leaves the next one bare.
      List.of("password=d,basic Bearer in-swallowed next", "password=[redacted] [redacted] [redacted] next"),
      // The two combine: a quote that closes early leaves a value without quotes, whose comma is read both ways.
      List.of("password=\"r\\\" token=s\"in-one,in-two next", "password=[redacted] next"));
  /**
   * Run beside the helper's source, which the launcher compiles with it. No signal can be timed to arrive
   * between two child processes, so this sets the helper's stop flag at a chosen moment and calls the
   * helper's own methods. It prints what the helper answers and, for a child that had started, what became
   * of it.
   */
  static final String STOP_CHECKS = """
      import java.lang.reflect.Proxy;
      import java.nio.file.Path;
      import java.util.List;
      import java.util.concurrent.TimeUnit;

      class StopChecks {

        public static void main(final String[] args) throws Exception {
          final var work = Path.of(args[1]);
          switch (args[0]) {
            case "gradle" -> {
              PropagateCatalog.stopping = true;
              try {
                PropagateCatalog.runCommand(List.of("/bin/sh", "-c", "touch child-ran"), work, work.resolve("x.log"), null);
                System.out.println("ran to the end");
              } catch (final InterruptedException stop) {
                System.out.println(stop.getMessage());
              }
            }
            case "git" -> {
              PropagateCatalog.stopping = true;
              try {
                PropagateCatalog.gitRaw(work, "status");
                System.out.println("ran to the end");
              } catch (final InterruptedException stop) {
                System.out.println(stop.getMessage());
              }
            }
            case "starting" -> {
              // The helper names the log in its progress line and in each stop check, so the third naming
              // belongs to the check that follows the start of the child: the stop arrives exactly there.
              final var log = work.resolve("x.log");
              final int[] named = {0};
              final Process[] started = {null};
              final var naming = (Path) Proxy.newProxyInstance(null, new Class<?>[]{Path.class}, (proxy, method, arguments) -> {
                if (method.getName().equals("getFileName") && ++named[0] == 3) {
                  started[0] = PropagateCatalog.running;
                  PropagateCatalog.stopping = true;
                }
                return method.invoke(log, arguments);
              });
              try {
                PropagateCatalog.runCommand(List.of("/bin/sh", "-c", "exec sleep 5"), work, naming, null);
                System.out.println("ran to the end");
              } catch (final InterruptedException stop) {
                System.out.println(stop.getMessage());
                System.out.println("child started: " + (started[0] != null));
                // Ended by the helper, not by running out its five seconds: a signal shows in the exit value.
                System.out.println("child stopped: " + (started[0] != null && started[0].waitFor(10, TimeUnit.SECONDS)
                    && started[0].exitValue() > 128));
              }
            }
            default -> {
              PropagateCatalog.stopping = true;
              PropagateCatalog.main(new String[]{"--version", args[3], "--workspace", args[2],
                  "--registry", Path.of(args[2], "consumers.properties").toString(), "--report-dir", work.resolve("report").toString()});
            }
          }
        }
      }
      """;
  /**
   * Text that needs the guards of the masking, with what the masking is to make of it: a word after a scheme
   * word that is too long to be read as prose, and a line of secrets without white space, which an unguarded
   * search would read both ways at every comma, for minutes or far longer. The fake Gradle follows it with
   * scheme words by the hundred thousand inside one value that never closes.
   */
  static final List<String> LONG = List.of("Bearer " + "x".repeat(300) + " kept " + "password=in-many,".repeat(2000) + " next",
      "Bearer [redacted] kept password=[redacted] next");
  /** How many of those cases one failure text holds: the summary quotes no more than 600 characters of a reason. */
  static final int MASKING_AT_ONCE = 8;
  static final Path SOURCE = Path.of(System.getProperty("jdk.launcher.sourcefile", "scripts/PropagationTests.java")).toAbsolutePath();
  static final Path HELPER = SOURCE.resolveSibling("PropagateCatalog.java");
  static final String JAVA = Path.of(System.getProperty("java.home"), "bin/java").toString();
  static Path gradle;
  static int passed;
  static int failed;
  interface Check {

    void run() throws Exception;
  }

  record Result(int code, String summary, String diagnostics) {
  }

  public static void main(final String[] args) throws Exception {
    if (args.length > 0 && args[0].equals("--fake-gradle")) {
      fakeGradle(args);
      return;
    }
    for (int i = 0; i < args.length; i++) {
      if (args[i].equals("--gradle") && i + 1 < args.length) {
        gradle = Path.of(args[++i]).toAbsolutePath();
      } else {
        throw new IllegalArgumentException("Usage: java scripts/PropagationTests.java [--gradle /existing/bin/gradle]");
      }
    }
    if (gradle != null && !Files.isExecutable(gradle)) {
      throw new IllegalArgumentException("Gradle executable missing: " + gradle);
    }
    test("preview and apply preserve exact pin formatting", () -> {
      try (final var f = new Fixture(false)) {
        final var original = Files.readString(f.pin);
        f.commit("input");
        final var preview = f.run("preview", false, TARGET);
        expect(preview, 0, "WOULD UPDATE");
        contains(preview.summary, "fixture:leaf");
        equal(original, Files.readString(f.pin));
        equal("", f.git("status", "--porcelain"));
        final var applied = f.run("apply", true, TARGET);
        expect(applied, 0, "UPDATED");
        contains(applied.summary, "Consumers in this report: 1 of 1.\n");
        equal(original.replace("solanaBOMVersion \t= " + OLD, "solanaBOMVersion \t= " + TARGET), Files.readString(f.pin));
        equal("gradle/sava.properties", f.git("diff", "--name-only"));
        require(Files.exists(f.repo.resolve("build/validation-ran")), "registered validation did not run");
      }
    });
    test("unused constraints do not affect actual graph", () -> {
      try (final var f = new Fixture(false)) {
        f.boms("1");
        f.commit();
        expect(f.run("unused", true, TARGET), 0, "UNAFFECTED");
        equal("", f.git("status", "--porcelain"));
      }
    });
    test("dirty checkout preserved", () -> {
      try (final var f = new Fixture(false)) {
        f.commit();
        Files.writeString(f.repo.resolve("keep.txt"), "keep");
        expect(f.run("dirty", true, TARGET), 1, "BLOCKED");
        contains(Files.readString(f.pin), OLD);
        equal("keep", Files.readString(f.repo.resolve("keep.txt")));
      }
    });
    test("newer pin never downgraded", () -> {
      try (final var f = new Fixture(false)) {
        f.commit();
        expect(f.run("newer", true, "25.0.9"), 0, "NEWER");
        equal("", f.git("status", "--porcelain"));
      }
    });
    test("failed validation retains target for repair", () -> {
      try (final var f = new Fixture(false)) {
        f.config.setProperty("validationFail", "true");
        f.saveConfig();
        f.commit();
        final var result = f.run("failed", true, TARGET);
        expect(result, 1, "NEEDS REPAIR");
        contains(Files.readString(f.pin), "solanaBOMVersion \t= " + TARGET);
        // Gradle's own reason, on one line and without the credentials it quoted.
        contains(result.summary, "Command exited 1: Execution failed for task ':check'. boom https://repo.example/x?redacted"
            + " Authorization: [redacted] {\"token\":[redacted]} sent Bearer [redacted] over Basic authentication."
            + " Basic [redacted] or Bearer [redacted] with password=[redacted] and {\\\"token\\\":[redacted]}"
            + " and password = [redacted] or password=[redacted] then {\"token\":[redacted]} done; inspect ");
        final var console = Files.readString(f.root.resolve("failed.log"));
        contains(console, "NEEDS REPAIR [main @ ");
        for (final var secret : List.of("in-address", "in-query", "in-header", "in-json", "after-scheme",
            "dXNlckxpbmVhcg", "in-quotes", "in-tail", "in-escaped", "in spaces", "in-apostrophe")) {
          require(!result.summary.contains(secret) && !console.contains(secret),
              secret + " reached the summary or the console:\n" + result.summary + console);
        }
      }
    });
    test("a secret is masked through escaped quotes, commas and semicolons", () -> {
      for (int from = 0; from < MASKING.size(); from += MASKING_AT_ONCE) {
        final var cases = MASKING.subList(from, Math.min(from + MASKING_AT_ONCE, MASKING.size()));
        try (final var f = new Fixture(false)) {
          f.config.setProperty("validationFail", "masking");
          f.config.setProperty("maskingFrom", Integer.toString(from));
          f.saveConfig();
          f.commit();
          final var result = f.run("masking", true, TARGET);
          expect(result, 1, "NEEDS REPAIR");
          contains(result.summary, "Command exited 1: Execution failed for task ':check'. " + join(cases, List::getLast) + "; inspect ");
          final var console = Files.readString(f.root.resolve("masking.log"));
          for (final var secret : secrets(cases)) {
            require(!result.summary.contains(secret) && !console.contains(secret),
                secret + " reached the summary or the console:\n" + result.summary + console);
          }
        }
      }
    });
    test("a long failure text is masked in good time", () -> {
      try (final var f = new Fixture(false)) {
        f.config.setProperty("validationFail", "long");
        f.saveConfig();
        f.commit();
        // Scheme words by the hundred thousand follow in a value that never closes: the run's time limit is the test.
        final var result = f.run("long", true, TARGET);
        expect(result, 1, "NEEDS REPAIR");
        contains(result.summary, "Command exited 1: Execution failed for task ':check'. " + LONG.getLast() + " password=[redacted]; inspect ");
        final var console = Files.readString(f.root.resolve("long.log"));
        for (final var secret : List.of("in-many", "in-value")) {
          require(!result.summary.contains(secret) && !console.contains(secret), secret + " reached the summary or the console");
        }
      }
    });
    test("already-current apply revalidates", () -> {
      try (final var f = new Fixture(false)) {
        f.commit();
        expect(f.run("current", true, OLD), 0, "CURRENT");
        require(Files.exists(f.repo.resolve("build/validation-ran")), "current pin was not validated");
      }
    });
    test("missing and duplicate pins rejected", () -> {
      for (final var pin : List.of(
          "other=1\n",
          "solanaBOMVersion=" + OLD + "\nsolanaBOMVersion=" + TARGET + "\n",
          // Java properties accept an indented key and keep the last assignment.
          "solanaBOMVersion=" + OLD + "\n  solanaBOMVersion=" + TARGET + "\n",
          // The same value again: the build would go on reading it after the first line is edited.
          "solanaBOMVersion=" + OLD + "\nsolanaBOMVersion:" + OLD + "\n",
          "solanaBOMVersion: " + OLD + "\n")) {
        try (final var f = new Fixture(false)) {
          Files.writeString(f.pin, pin);
          f.commit();
          expect(f.run("bad-pin", true, TARGET), 1, "BLOCKED");
          equal(pin, Files.readString(f.pin));
        }
      }
    });
    test("inherited and malformed BOMs rejected", () -> {
      for (final var pom : List.of("<project>", Fixture.pom("software.sava", "solana-version-catalog", OLD, "<parent><groupId>x</groupId><artifactId>x</artifactId><version>1</version></parent>", "pom"))) {
        try (final var f = new Fixture(false)) {
          Files.writeString(f.pom(OLD), pom);
          f.commit();
          expect(f.run("bad-pom", true, TARGET), 1, "BLOCKED");
        }
      }
    });
    test("catalog-only library change affects used module", () -> {
      try (final var f = new Fixture(false)) {
        f.boms("1");
        f.config.setProperty("catalogLeafTarget", "2");
        f.saveConfig();
        f.commit();
        expect(f.run("catalog-only", false, TARGET), 0, "WOULD UPDATE");
      }
    });
    test("a changed catalog entry moves the pin only where a build file uses the catalog", () -> {
      try (final var f = new Fixture(false)) {
        f.boms("1");
        f.config.setProperty("shapeChange", "versionAlias.tool");
        f.saveConfig();
        f.commit();
        final var unread = f.run("unread", true, TARGET);
        expect(unread, 0, "UNAFFECTED");
        contains(unread.summary, "; no build file here mentions a version catalog, published catalog changed: versionAlias tool: 1 → 2 |");
        contains(Files.readString(f.pin), "solanaBOMVersion \t= " + OLD);
        f.write("gradle/tool.gradle", "println savaCatalog.versions.tool.get()\n");
        f.commit();
        final var read = f.run("read", false, TARGET);
        expect(read, 0, "WOULD UPDATE");
        contains(read.summary, "| WOULD UPDATE | published catalog changed: versionAlias tool: 1 → 2; version catalog mentioned in gradle/tool.gradle |");
      }
    });
    test("changed, added and removed catalog entries are told apart", () -> {
      final var catalogs = new Properties();
      for (final var entry : Map.of(
          "current.shape.versionAlias.same", "1", "target.shape.versionAlias.same", "1",
          "current.shape.versionAlias.tool", "1", "target.shape.versionAlias.tool", "2",
          "current.shape.bundle.old", "fixture:leaf", "target.shape.plugin.new", "fixture:1").entrySet()) {
        catalogs.setProperty(entry.getKey(), entry.getValue());
      }
      equal("bundle old: fixture:leaf → removed; plugin new: absent → fixture:1; versionAlias tool: 1 → 2",
          PropagateCatalog.describe(PropagateCatalog.changedEntries(catalogs)));
    });
    test("build files that use a version catalog are found", () -> {
      try (final var f = new Fixture(false)) {
        final var users = new TreeMap<String, String>();
        users.put("build.gradle.kts", "with(savaCatalog) { dependencies { implementation(bundles.all) } }");
        users.put("gradle/own.gradle", "dependencyResolutionManagement { versionCatalogs { libs { from(published) } } }");
        users.put("buildSrc/src/main/kotlin/Catalogs.kt", "fun Project.shared() = extensions.getByType<VersionCatalogsExtension>().named(name)");
        users.put("buildSrc/src/main/java/Tool.java", "String tool(LibrariesForShared l) { return l.getVersions().getTool().get(); }");
        users.put("buildSrc/src/main/groovy/Tool.groovy", "project.extensions.versionCatalogs.named('shared').findVersion('tool')");
        for (final var user : users.entrySet()) {
          f.write(user.getKey(), user.getValue() + "\n");
        }
        // A byte that is no UTF-8, as an older source file can hold.
        Files.write(f.repo.resolve("buildSrc/src/main/java/Tool.java"), new byte[]{'/', '/', (byte) 0xE9, '\n'}, StandardOpenOption.APPEND);
        // A catalog of the build's own, the published BOM as a platform, and a file that is no build code.
        f.write("sub/build.gradle.kts", "implementation(libs.versions.tool)\nimplementation(platform(\"software.sava:solana-version-catalog:1\"))\n");
        f.write("NOTES.md", "savaCatalog.versions.tool\n");
        f.commit();
        equal(List.copyOf(users.keySet()), PropagateCatalog.catalogUsers(f.repo));
      }
    });
    test("catalogs are read once per consumer, from a build that could import them", () -> {
      // fixture:tool is used by the nested build alone, which reads no catalog, and changes in the catalog alone.
      try (final var f = new Fixture(false)) {
        f.boms("1");
        f.nested("skipped", "nested,.");
        f.commit();
        final var result = f.run("standalone", false, TARGET);
        expect(result, 0, "WOULD UPDATE");
        contains(result.summary, "| WOULD UPDATE | catalog version for fixture:tool: 1 → 2 |");
        equal("skipped", load(f.root.resolve("standalone/fixture/baseline-0.properties")).getProperty("catalogs"));
      }
      try (final var f = new Fixture(false)) {
        f.boms("1");
        f.nested("differs", ".,nested");
        f.commit();
        final var result = f.run("disagreeing", true, TARGET);
        expect(result, 1, "BLOCKED");
        contains(result.summary, "Registered builds read different published catalogs");
        contains(Files.readString(f.pin), OLD);
      }
    });
    test("concurrent tracked edits preserved during inspection and validation", () -> {
      for (final var phase : List.of("baseline", "validation")) {
        try (final var f = new Fixture(false)) {
          f.config.setProperty("mutate", phase);
          f.saveConfig();
          f.commit();
          expect(f.run("concurrent", phase.equals("validation"), TARGET), 1, phase.equals("validation") ? "NEEDS REPAIR" : "BLOCKED");
          equal("concurrent edit\n", Files.readString(f.repo.resolve("tracked.txt")));
          contains(Files.readString(f.pin), "solanaBOMVersion \t= " + (phase.equals("validation") ? TARGET : OLD));
        }
      }
    });
    test("cold validation isolates settings and passes credentials in environment", () -> {
      // The caller's Gradle home is selected by the variable, or by a system property, which outranks the variable.
      for (final var selectedBy : List.of("variable", "property")) {
        try (final var f = new Fixture(false)) {
          final var home = f.root.resolve("gradle-home");
          Files.createDirectories(home);
          final var original = new Properties();
          original.setProperty("org.gradle.java.installations.paths", "/fixture/jdk-\u00e9");
          original.setProperty("org.gradle.java.installations.auto-download", "false");
          original.setProperty("savaGithubPackagesUsername", "fixture-user");
          original.setProperty("savaGithubPackagesPassword", "fixture-secret");
          original.setProperty("savaBuildLocalRepo", "/fixture/local");
          original.setProperty("org.gradle.jvmargs", "-Dlocal=true");
          store(original, home.resolve("gradle.properties"));
          f.config.setProperty("checkCold", "true");
          f.saveConfig();
          f.registry.setProperty("consumer.fixture.coldResolve", "true");
          f.saveRegistry();
          // Gradle keeps the last of a repeated key, so the cold step must accept one too.
          Files.writeString(home.resolve("gradle.properties"), "org.gradle.jvmargs=-Dlocal=true\n", StandardOpenOption.APPEND);
          if (selectedBy.equals("property")) {
            f.environment.put("GRADLE_OPTS", "-Dgradle.user.home=" + home);
            f.environment.put("GRADLE_USER_HOME", f.root.resolve("variable-home").toString());
          }
          f.environment.put("GRADLE_RO_DEP_CACHE", f.root.resolve("read-only-cache").toString());
          f.commit();
          expect(f.run("cold", true, TARGET), 0, "UPDATED");
          equal(original, load(home.resolve("gradle.properties")));
          require(Files.exists(f.root.resolve("cold-probe")), "cold probe did not run: home selected by the " + selectedBy);
          require(Files.exists(f.root.resolve("cold-validation")), "cold validation did not run: home selected by the " + selectedBy);
        }
      }
    });
    test("a cold probe that Gradle ran in another home is not a cold validation", () -> {
      try (final var f = new Fixture(false)) {
        // A Gradle that keeps the home its system property names, whatever the cold command asks for.
        f.config.setProperty("ignoreHomeOption", "true");
        f.saveConfig();
        f.environment.put("GRADLE_OPTS", "-Dgradle.user.home=" + f.root.resolve("gradle-home"));
        // The other home exists, as a caller's does: the helper has to tell two directories apart.
        Files.createDirectories(f.root.resolve("gradle-home"));
        f.registry.setProperty("consumer.fixture.coldResolve", "true");
        f.saveRegistry();
        f.commit();
        final var result = f.run("elsewhere", true, TARGET);
        expect(result, 1, "NEEDS REPAIR");
        contains(result.summary, "The cold probe of build . ran in another Gradle home: " + f.root.resolve("gradle-home"));
        contains(Files.readString(f.pin), "solanaBOMVersion \t= " + TARGET);
      }
    });
    test("unknown consumer rejected", () -> {
      try (final var f = new Fixture(false)) {
        f.commit();
        final var result = f.run("unknown", false, TARGET, "--consumer", "missing");
        equal(2, result.code);
        contains(result.diagnostics, "Unknown consumer");
        equal("", f.git("status", "--porcelain"));
      }
    });
    test("registry mistakes are rejected", () -> {
      final var mistakes = new LinkedHashMap<Map<String, String>, String>();
      mistakes.put(Map.of("consumer.fixture.coldresolve", "true"), "Unknown registry key: consumer.fixture.coldresolve");
      mistakes.put(Map.of("consumer.other.path", "elsewhere"), "Unknown registry key: consumer.other.path");
      mistakes.put(Map.of("consumer.fixture.build", ".,nested", "consumer.fixture.builds", "nested"),
          "Unknown registry key: consumer.fixture.build");
      mistakes.put(Map.of("consumer.fixture.validation.2", "./gradlew check"), "validation indexes must start at 0 with no gaps");
      mistakes.put(Map.of("consumer.fixture.validation.1", "gradle check"), "validation must contain literal ./gradlew");
      mistakes.put(Map.of("consumer.fixture.enabled", "false"), "a disabled consumer needs notes");
      mistakes.put(Map.of("consumer.fixture.builds", "nested"), "builds must include the root build");
      mistakes.put(Map.of("consumer.fixture.branch", " "), "branch must not be blank");
      mistakes.put(Map.of("consumers", "fixture,twin", "consumer.twin.path", "./consumer", "consumer.twin.validation.0", "./gradlew check"),
          "Duplicate consumer path");
      for (final var mistake : mistakes.entrySet()) {
        try (final var f = new Fixture(false)) {
          mistake.getKey().forEach(f.registry::setProperty);
          f.saveRegistry();
          f.commit();
          final var result = f.run("registry", true, TARGET);
          equal(2, result.code);
          contains(result.diagnostics, mistake.getValue());
          contains(Files.readString(f.pin), OLD);
        }
      }
      try (final var f = new Fixture(false)) {
        Files.writeString(f.root.resolve("consumers.properties"), "version=1\n", StandardOpenOption.APPEND);
        f.commit();
        final var result = f.run("registry", true, TARGET);
        equal(2, result.code);
        contains(result.diagnostics, "Duplicate property key: version");
      }
    });
    test("excluded consumers carry their reason and a report directory is never reused", () -> {
      try (final var f = new Fixture(false)) {
        f.registry.setProperty("consumer.fixture.enabled", "false");
        f.registry.setProperty("consumer.fixture.notes", "Retired fixture");
        f.saveRegistry();
        f.commit();
        final var all = f.run("all", true, TARGET);
        expect(all, 0, "EXCLUDED");
        contains(all.summary, "Retired fixture");
        expect(f.run("named", true, TARGET, "--consumer", "fixture"), 1, "EXCLUDED");
        final var reused = f.run("all", true, TARGET);
        equal(2, reused.code);
        contains(reused.diagnostics, "Already exists");
        contains(Files.readString(f.pin), OLD);
      }
    });
    test("probe findings reach the summary", () -> {
      try (final var f = new Fixture(false)) {
        // Relayed as the probe wrote them: it masks what it quotes, and its coordinates must stay readable.
        f.config.setProperty("probeErrors", "savaBuildLocalRepo is set: published plugin resolution cannot be certified\n"
            + ":runtimeClasspath: unresolved io.jsonwebtoken:jjwt-api:0.12.6");
        f.saveConfig();
        f.commit();
        final var result = f.run("findings", true, TARGET);
        expect(result, 1, "BLOCKED");
        contains(result.summary, "| BLOCKED | :runtimeClasspath: unresolved io.jsonwebtoken:jjwt-api:0.12.6"
            + "; savaBuildLocalRepo is set: published plugin resolution cannot be certified; inspect ");
        contains(Files.readString(f.pin), OLD);
      }
    });
    test("graphs without a published module are not called unaffected", () -> {
      try (final var f = new Fixture(false)) {
        f.config.setProperty("noModules", "true");
        f.saveConfig();
        f.commit();
        final var result = f.run("empty", true, TARGET);
        expect(result, 1, "BLOCKED");
        contains(result.summary, "No published module in any inspected graph");
        contains(Files.readString(f.pin), OLD);
      }
    });
    test("summary records the checkout and a registered branch is enforced", () -> {
      try (final var f = new Fixture(false)) {
        f.commit();
        // A tag named like the branch makes its short name ambiguous to git; the checkout is on main all the same.
        f.git("tag", "main");
        final var head = f.git("rev-parse", "HEAD").substring(0, 10);
        final var preview = f.run("unregistered", false, TARGET);
        expect(preview, 0, "WOULD UPDATE");
        contains(preview.summary, "| fixture | main @ " + head + " | " + OLD + " | WOULD UPDATE |");
        f.registry.setProperty("consumer.fixture.branch", "release");
        f.saveRegistry();
        // A preview enforces the branch too.
        final var other = f.run("other-branch", false, TARGET);
        expect(other, 1, "BLOCKED");
        contains(other.summary, "Checkout is on main; the registry expects release");
        f.registry.setProperty("consumer.fixture.branch", "main");
        f.saveRegistry();
        f.git("checkout", "-q", "--detach");
        final var detached = f.run("detached", true, TARGET);
        expect(detached, 1, "BLOCKED");
        contains(detached.summary, "| detached @ " + head + " |");
        contains(detached.summary, "Checkout is on a detached HEAD; the registry expects main");
        contains(Files.readString(f.pin), OLD);
        f.git("checkout", "-q", "main");
        expect(f.run("registered-branch", true, TARGET), 0, "UPDATED");
      }
    });
    test("an interrupted apply would leave a report of its pin edit", () -> {
      try (final var f = new Fixture(false)) {
        f.config.setProperty("snapshotSummary", "apply");
        f.saveConfig();
        f.commit();
        expect(f.run("apply", true, TARGET), 0, "UPDATED");
        final var during = Files.readString(f.root.resolve("summary-during-validation.md"));
        contains(during, "| " + OLD + " | IN PROGRESS | Pin edit and validation had started");
        contains(during, "The run had not finished when this report was written.");
      }
    });
    test("the console and every report time the Gradle commands that have ended, a failed one too, and the run", () -> {
      try (final var f = new Fixture(false)) {
        f.config.setProperty("snapshotSummary", "timed");
        f.saveConfig();
        f.commit();
        final var time = "(?:[0-9]+m )?[0-9]+s";
        final var total = "(?m)^Elapsed since the run started: " + time + "\\.$";
        final var validation = "(?m)^  consumer: Gradle took " + time + " \\(validation-0\\.log\\)$";
        final var applied = f.run("timed", true, TARGET);
        expect(applied, 0, "UPDATED");
        for (final var log : List.of("baseline-0", "target-0", "validation-0")) {
          matches(applied.summary, "(?m)^\\| fixture/" + log + "\\.log \\| " + time + " \\|$");
          matches(applied.diagnostics, "(?m)^  consumer: Gradle took " + time + " \\(" + log + "\\.log\\)$");
        }
        matches(applied.summary, total);
        matches(applied.diagnostics, "(?m)^Elapsed: " + time + "$");
        // Written before the pin edit: the probe of the baseline had ended, nothing after it had started.
        final var during = Files.readString(f.root.resolve("summary-during-validation.md"));
        matches(during, "(?m)^\\| fixture/baseline-0\\.log \\| " + time + " \\|$");
        matches(during, total);
        require(!during.contains("target-0.log") && !during.contains("validation-0.log"),
            "a command that had not ended was timed:\n" + during);
        f.config.remove("snapshotSummary");
        f.config.setProperty("validationFail", "true");
        f.saveConfig();
        final var failed = f.run("timed-failure", true, TARGET);
        expect(failed, 1, "NEEDS REPAIR");
        matches(failed.summary, "(?m)^\\| fixture/validation-0\\.log \\| " + time + " \\|$");
        matches(failed.summary, total);
        matches(failed.diagnostics, validation);
      }
    });
    test("a terminated apply stops its Gradle child and leaves the report of its pin edit", () -> {
      try (final var f = new Fixture(false)) {
        f.config.setProperty("validationHang", "true");
        f.saveConfig();
        f.commit();
        final var marker = f.root.resolve("validation.pid");
        final var helper = f.start("terminated", true, TARGET);
        final var children = new ArrayList<ProcessHandle>();
        try {
          for (int i = 0; i < 600 && !Files.exists(marker) && helper.isAlive(); i++) {
            Thread.sleep(100);
          }
          require(Files.exists(marker), "validation never started:\n" + Files.readString(f.root.resolve("terminated.log")));
          ProcessHandle.of(Long.parseLong(Files.readString(marker).strip())).ifPresent(children::add);
          require(!children.isEmpty() && children.getFirst().isAlive(), "validation child is not running");
          helper.destroy();
          require(helper.waitFor(30, TimeUnit.SECONDS), "helper ignored the termination request");
          for (int i = 0; i < 100 && children.getFirst().isAlive(); i++) {
            Thread.sleep(100);
          }
          require(!children.getFirst().isAlive(), "the Gradle child outlived the helper");
          // The child the helper stopped is not a failed check: the report keeps the edit as in progress.
          final var summary = Files.readString(f.root.resolve("terminated/summary.md"));
          contains(summary, "| " + OLD + " | IN PROGRESS | Pin edit and validation had started");
          contains(summary, "The run had not finished when this report was written.");
          require(!summary.contains("Command exited"), "the stopped child was reported as a failed check:\n" + summary);
          final var console = Files.readString(f.root.resolve("terminated.log"));
          contains(console, "Error: Stopped during validation-0.log");
          // Nor is it a command that ended by itself: the probes before it are timed, and it is not.
          contains(console, "Gradle took");
          require(!Pattern.compile("Gradle took .*validation-0\\.log").matcher(console).find(),
              "the stopped child was timed:\n" + console);
          contains(Files.readString(f.pin), "solanaBOMVersion \t= " + TARGET);
        } finally {
          helper.descendants().forEach(ProcessHandle::destroyForcibly);
          helper.destroyForcibly();
          children.forEach(ProcessHandle::destroyForcibly);
        }
      }
    });
    test("a termination during a git check is a stop, not a result", () -> {
      // The status check after validation either outlasts the termination and then succeeds, or is ended by a
      // signal just before the helper learns of its own, as when a terminal interrupts the whole process group.
      final var endings = Map.of(
          "outlasts", "sleep 3",
          "signalled", "(sleep 0.2; kill -TERM $PPID) > /dev/null 2>&1 &\n    kill -KILL $$");
      for (final var ending : endings.entrySet()) {
        try (final var f = new Fixture(false)) {
          f.config.setProperty("slowGit", "true");
          f.saveConfig();
          f.commit();
          final var marker = f.root.resolve("git.pid");
          final var wrapper = Files.createDirectories(f.root.resolve("bin")).resolve("git");
          Files.writeString(wrapper, "#!/bin/sh\nif [ -f " + quote(f.root.resolve("git.slow").toString()) + " ]; then\n"
              + "  case \" $* \" in *\" status \"*)\n    echo $$ > " + quote(marker + ".tmp") + " && mv " + quote(marker + ".tmp") + " " + quote(marker.toString())
              + "\n    " + ending.getValue() + ";;\n  esac\nfi\nexec " + quote(executable("git").toString()) + " \"$@\"\n");
          wrapper.toFile().setExecutable(true, true);
          final var helper = f.start("stopped", true, TARGET);
          try {
            for (int i = 0; i < 600 && !Files.exists(marker) && helper.isAlive(); i++) {
              Thread.sleep(100);
            }
            require(Files.exists(marker), ending.getKey() + ": the git check never started:\n" + Files.readString(f.root.resolve("stopped.log")));
            if (ending.getKey().equals("outlasts")) {
              helper.destroy();
            }
            require(helper.waitFor(30, TimeUnit.SECONDS), ending.getKey() + ": helper ignored the termination request");
            contains(Files.readString(f.root.resolve("stopped.log")), "Error: Stopped during git status");
            final var summary = Files.readString(f.root.resolve("stopped/summary.md"));
            contains(summary, "| " + OLD + " | IN PROGRESS | Pin edit and validation had started");
            contains(summary, "The run had not finished when this report was written.");
            contains(Files.readString(f.pin), "solanaBOMVersion \t= " + TARGET);
          } finally {
            helper.descendants().forEach(ProcessHandle::destroyForcibly);
            helper.destroyForcibly();
          }
        }
      }
    });
    test("a stop between child processes starts no other, and just after a start ends that child", () -> {
      try (final var f = new Fixture(false)) {
        f.commit();
        final var source = Files.createDirectories(f.root.resolve("stop-checks"));
        Files.copy(HELPER, source.resolve(HELPER.getFileName()));
        Files.writeString(source.resolve("StopChecks.java"), STOP_CHECKS);
        // A git that leaves a mark, ahead of the real one for the driver alone.
        final var bin = Files.createDirectories(f.root.resolve("stop-bin"));
        Files.writeString(bin.resolve("git"), "#!/bin/sh\ntouch " + quote(f.root.resolve("git-ran").toString()) + "\n");
        bin.resolve("git").toFile().setExecutable(true, true);
        final var work = Files.createDirectories(f.root.resolve("stop-work"));
        equal(List.of("Stopped before running x.log"), stopCheck(f, "gradle"));
        require(!Files.exists(work.resolve("child-ran")), "A Gradle command started after the stop");
        equal(List.of("Stopped before git status"), stopCheck(f, "git"));
        require(!Files.exists(f.root.resolve("git-ran")), "A git command started after the stop");
        // A child that started just as the stop arrived, which the shutdown hook would not have seen, is stopped.
        equal(List.of("Stopped while starting x.log", "child started: true", "child stopped: true"), stopCheck(f, "starting"));
        equal(List.of("Error: Stopped before fixture"), stopCheck(f, "consumer"));
        require(!Files.exists(f.root.resolve("git-ran")), "A consumer was inspected after the stop");
      }
    });
    test("a rerun continues from the pin edit a failed apply left in place", () -> {
      for (final var autocrlf : List.of("false", "input")) {
        try (final var f = new Fixture(false)) {
          f.config.setProperty("validationFail", "true");
          f.saveConfig();
          f.commit(autocrlf);
          expect(f.run("failed", true, TARGET), 1, "NEEDS REPAIR");
          final var edited = Files.readString(f.pin);
          // A preview never continues from an edit.
          expect(f.run("preview", false, TARGET), 1, "BLOCKED");
          // Nor does an apply to some other version.
          expect(f.run("other-target", true, "25.1.2"), 1, "BLOCKED");
          equal(edited, Files.readString(f.pin));
          final var again = f.run("failed-again", true, TARGET);
          expect(again, 1, "NEEDS REPAIR");
          contains(again.summary, "local pin edit retained");
          f.config.setProperty("validationFail", "false");
          f.config.setProperty("snapshotSummary", "retry");
          f.saveConfig();
          final var retry = f.run("retry", true, TARGET);
          expect(retry, 0, "UPDATED");
          contains(retry.summary, "| " + OLD + " | UPDATED | Validated the pin edit an earlier run left in place");
          contains(Files.readString(f.root.resolve("summary-during-validation.md")),
              "| " + OLD + " | IN PROGRESS | Validation of the pin edit an earlier run left in place had started");
          equal(edited, Files.readString(f.pin));
          equal("gradle/sava.properties", f.git("diff", "--name-only"));
        }
      }
    });
    test("only the helper's own pin edit is continued", () -> {
      final var bumped = "solanaBOMVersion \t= " + TARGET;
      for (final var state : List.of("second dirty file", "another line of the pin file", "staged", "a version other than the target", "file mode",
          "a downgrade of the committed pin")) {
        try (final var f = new Fixture(false)) {
          final var committed = state.equals("a downgrade of the committed pin") ? "25.1.2" : OLD;
          Files.writeString(f.pin, Files.readString(f.pin).replace("solanaBOMVersion \t= " + OLD, "solanaBOMVersion \t= " + committed));
          f.commit();
          var pin = Files.readString(f.pin).replace("solanaBOMVersion \t= " + committed, bumped);
          switch (state) {
            case "second dirty file" -> Files.writeString(f.repo.resolve("tracked.txt"), "someone's work\n");
            case "another line of the pin file" -> pin = pin.replace("otherVersion=" + OLD, "otherVersion=" + TARGET);
            case "a version other than the target" -> pin = pin.replace(bumped, "solanaBOMVersion \t= 25.1.2");
            default -> {
            }
          }
          Files.writeString(f.pin, pin);
          if (state.equals("staged")) {
            f.git("add", "gradle/sava.properties");
          }
          if (state.equals("file mode")) {
            f.pin.toFile().setExecutable(true, true);
          }
          final var result = f.run("not-ours", true, TARGET);
          require(result.code == 1 && result.summary.contains("BLOCKED") && result.summary.contains("Checkout has local changes"),
              state + " was continued:\n" + result.summary);
          equal(pin, Files.readString(f.pin));
          require(!Files.exists(f.repo.resolve("build/validation-ran")), state + ": validation ran");
        }
      }
    });
    test("failed validation of an already-current pin needs repair", () -> {
      try (final var f = new Fixture(false)) {
        f.config.setProperty("validationFail", "true");
        f.saveConfig();
        f.commit();
        final var result = f.run("current-failed", true, OLD);
        expect(result, 1, "NEEDS REPAIR");
        contains(result.summary, "the pin was already at the target and this run edited nothing");
        equal("", f.git("status", "--porcelain"));
      }
    });
    if (gradle != null) {
      integration();
    }
    System.out.printf("%d passed, %d failed%n", passed, failed);
    if (failed != 0) {
      System.exit(1);
    }
  }

  static void integration() throws Exception {
    test("Gradle: transitive preview/apply with strict checksums", () -> {
      try (final var f = new Fixture(true)) {
        f.commit();
        expect(f.run("preview", false, TARGET), 0, "WOULD UPDATE");
        equal("", f.git("status", "--porcelain"));
        final var result = f.run("apply", true, TARGET);
        expect(result, 0, "UPDATED");
        contains(result.summary, "fixture:leaf");
        equal("gradle/sava.properties", f.git("diff", "--name-only"));
        contains(Files.readString(f.root.resolve("apply/fixture/validation-0.log")), "BUILD SUCCESSFUL");
      }
    });
    test("Gradle: cold validation runs in a Gradle home of its own, whatever selects the caller's", () -> {
      try (final var f = new Fixture(true)) {
        // A system property outranks GRADLE_USER_HOME, so the variable alone would leave the cold runs in this home.
        final var ambient = f.root.resolve("property-home");
        f.environment.put("GRADLE_OPTS", "-Dgradle.user.home=" + ambient);
        f.environment.put("GRADLE_RO_DEP_CACHE", f.root.resolve("read-only-cache").toString());
        Files.writeString(f.repo.resolve("build.gradle"), """
          def home = gradle.gradleUserHomeDir
          tasks.named('check') {
              doLast {
                  def line = [home.canonicalPath, System.getenv('GRADLE_RO_DEP_CACHE') ?: 'none', System.getenv('GRADLE_USER_HOME')].join('|')
                  new File(System.getenv('CATALOG_TEST_FIXTURE'), 'homes.txt') << line + System.lineSeparator()
              }
          }
          """, StandardOpenOption.APPEND);
        f.registry.setProperty("consumer.fixture.coldResolve", "true");
        f.saveRegistry();
        f.commit();
        expect(f.run("cold", true, TARGET), 0, "UPDATED");
        // The registered check, as Gradle itself saw it: once in the caller's home, once in the cold one.
        final var checks = Files.readAllLines(f.root.resolve("homes.txt"));
        equal(2, checks.size());
        equal(ambient + "|" + f.root.resolve("read-only-cache") + "|" + f.root.resolve("gradle-home"), checks.get(0));
        final var check = List.of(checks.get(1).split("\\|"));
        final var cold = Path.of(check.get(0));
        require(cold.getFileName().toString().startsWith("catalog-cold-"), "The cold check ran in " + cold);
        equal("none", check.get(1));
        // The variable names the cold home as the helper created it, which Gradle reports in its canonical form.
        equal(cold.getFileName(), Path.of(check.get(2)).getFileName());
        // The probes report the home they ran in.
        equal(ambient.toString(), load(f.root.resolve("cold/fixture/target-0.properties")).getProperty("gradle_user_home"));
        equal(cold.toString(), load(f.root.resolve("cold/fixture/cold-0.properties")).getProperty("gradle_user_home"));
        require(Files.isDirectory(ambient.resolve("caches")), "The caller's home was not the one in use");
        require(!Files.exists(f.root.resolve("gradle-home")), "The variable selected a home although the property outranks it");
        require(!Files.exists(cold), "The cold home was left behind");
      }
    });
    test("Gradle: unused constraint ignored", () -> {
      try (final var f = new Fixture(true)) {
        f.boms("1");
        f.commit();
        expect(f.run("unused", true, TARGET), 0, "UNAFFECTED");
        equal("", f.git("status", "--porcelain"));
      }
    });
    test("Gradle: missing artifact blocks", () -> {
      try (final var f = new Fixture(true)) {
        Files.delete(f.maven.resolve("fixture/leaf/1/leaf-1.jar"));
        f.commit();
        expect(f.run("missing", true, TARGET), 1, "BLOCKED");
        equal("", f.git("status", "--porcelain"));
      }
    });
    test("Gradle: checksum mismatch blocks", () -> {
      try (final var f = new Fixture(true)) {
        Files.writeString(f.maven.resolve("fixture/leaf/1/leaf-1.jar"), "tampered", StandardOpenOption.APPEND);
        f.commit();
        expect(f.run("checksum", true, TARGET), 1, "BLOCKED");
        equal("", f.git("status", "--porcelain"));
      }
    });
    test("Gradle: external sibling composite blocks", () -> {
      try (final var f = new Fixture(true)) {
        final var sibling = f.root.resolve("replacement");
        Files.createDirectories(sibling);
        Files.writeString(sibling.resolve("settings.gradle"), "rootProject.name='leaf'\n");
        Files.writeString(sibling.resolve("build.gradle"), "plugins { id 'java-library' }\ngroup='fixture'\nversion='1'\n");
        Files.writeString(f.repo.resolve("settings.gradle"), "includeBuild('../replacement')\n", StandardOpenOption.APPEND);
        f.commit();
        final var result = f.run("sibling", true, TARGET);
        expect(result, 1, "BLOCKED");
        contains(result.summary, "External included build");
        equal("", f.git("status", "--porcelain"));
      }
    });
    // The registered jmh and soak builds declare repositories in their build scripts only:
    // a soak build's settings name the build and include the root, and a jmh build's add
    // plugin repositories. Neither can resolve a settings-level catalog import.
    final var nestedSettings = Map.of(
        "soak", "rootProject.name='nested'\nincludeBuild('..')\n",
        "jmh", "pluginManagement { repositories { maven { url=uri('../../maven') } } }\nrootProject.name='nested'\nincludeBuild('..')\n");
    for (final var shape : List.of("soak", "jmh")) {
      test("Gradle: nested " + shape + "-shaped build traversed without compilation", () -> {
        try (final var f = new Fixture(true)) {
          final var nested = f.repo.resolve("nested");
          Files.createDirectories(nested.resolve("gradle"));
          Files.writeString(nested.resolve("settings.gradle"), nestedSettings.get(shape));
          Files.writeString(nested.resolve("build.gradle"), "plugins { id 'java-library' }\nrepositories { maven { url=uri('../../maven') } }\ndependencies { implementation 'fixture:offline-consumer:1' }\n");
          Files.copy(f.repo.resolve("gradle/verification-metadata.xml"), nested.resolve("gradle/verification-metadata.xml"));
          Files.writeString(f.repo.resolve("build.gradle"), "group='fixture'\nversion='1'\ntasks.named('compileJava') { doFirst { throw new GradleException('must not compile') } }\n", StandardOpenOption.APPEND);
          final var source = f.repo.resolve("src/main/java/Fixture.java");
          Files.createDirectories(source.getParent());
          Files.writeString(source, "public class Fixture {}\n");
          f.registry.setProperty("consumer.fixture.builds", ".,nested");
          f.saveRegistry();
          f.commit();
          final var result = f.run("nested", false, TARGET);
          expect(result, 0, "WOULD UPDATE");
          final var report = load(f.root.resolve("nested/fixture/baseline-1.properties"));
          contains(report.getProperty("modules", ""), "fixture:leaf");
          require(!Files.exists(f.repo.resolve("build/classes")), "preview compiled project output");
          equal("", f.git("status", "--porcelain"));
        }
      });
    }
    test("Gradle: catalogs unreadable without any settings repositories", () -> {
      try (final var f = new Fixture(true)) {
        Files.writeString(f.repo.resolve("settings.gradle"), "rootProject.name='offline-consumer'\n");
        f.commit();
        final var result = f.run("no-settings-repositories", true, TARGET);
        expect(result, 1, "BLOCKED");
        contains(result.summary, "No registered build declares settings repositories");
        equal("skipped", load(f.root.resolve("no-settings-repositories/fixture/baseline-0.properties")).getProperty("catalogs"));
        equal("", f.git("status", "--porcelain"));
      }
    });
    test("Gradle: settings repositories added by a later callback come too late for the catalogs", () -> {
      try (final var f = new Fixture(true)) {
        Files.writeString(f.repo.resolve("settings.gradle"), "rootProject.name='offline-consumer'\n"
            + "gradle.settingsEvaluated { it.dependencyResolutionManagement.repositories.maven { url=uri('../maven') } }\n");
        f.commit();
        final var result = f.run("late", true, TARGET);
        expect(result, 1, "BLOCKED");
        contains(result.summary, "settings repositories added after the probe's settings hook ran");
        equal("late", load(f.root.resolve("late/fixture/baseline-0.properties")).getProperty("catalogs"));
        equal("", f.git("status", "--porcelain"));
      }
    });
    test("Gradle: a resolution failure that quotes credentials is masked in the probe report", () -> {
      try (final var f = new Fixture(true)) {
        // Read from a file, so that no Groovy string literal stands between this text and the exception.
        Files.writeString(f.repo.resolve("message.txt"), "refused Bearer in-probe_1 with \"token\":\"in-json\" "
            + join(MASKING, List::getFirst) + " " + LONG.getFirst() + " at https://user:in-address@repo.example/x?key=in-query");
        Files.writeString(f.repo.resolve("build.gradle"), "def refusal = file('message.txt').text\n"
            + "configurations.runtimeClasspath.incoming.beforeResolve {\n    throw new GradleException(refusal)\n}\n",
            StandardOpenOption.APPEND);
        f.commit();
        final var result = f.run("masked", true, TARGET);
        expect(result, 1, "BLOCKED");
        // The probe masks what it quotes from an exception, by the helper's rules; the helper relays that text as written.
        final var errors = load(f.root.resolve("masked/fixture/baseline-0.properties")).getProperty("errors");
        final var masked = "refused Bearer [redacted] with \"token\":[redacted] " + join(MASKING, List::getLast)
            + " " + LONG.getLast() + " at https://repo.example/x?redacted";
        contains(errors, masked);
        contains(result.summary, masked);
        final var secrets = new ArrayList<>(List.of("in-probe_1", "in-json", "in-address", "in-query", "in-many"));
        secrets.addAll(secrets(MASKING));
        for (final var secret : secrets) {
          require(!errors.contains(secret) && !result.summary.contains(secret), secret + " was not masked:\n" + errors);
        }
        equal("", f.git("status", "--porcelain"));
      }
    });
    test("Gradle: local plugin repository and BOM property overrides block", () -> {
      final var overrides = Map.of(
          "-PsavaBuildLocalRepo=/nonexistent", "savaBuildLocalRepo is set",
          "-PsolanaBOMVersion=" + TARGET, "Effective solanaBOMVersion " + TARGET + " differs from requested current version " + OLD);
      for (final var override : overrides.entrySet()) {
        try (final var f = new Fixture(true)) {
          f.registry.setProperty("consumer.fixture.gradleArgs", override.getKey());
          f.saveRegistry();
          f.commit();
          final var result = f.run("override", true, TARGET);
          expect(result, 1, "BLOCKED");
          contains(result.summary, override.getValue());
          equal("", f.git("status", "--porcelain"));
        }
      }
    });
    test("Gradle: subprojects traversed although the build asks for parallel execution", () -> {
      try (final var f = new Fixture(true)) {
        // The root becomes an aggregator without repositories; the dependencies move to a subproject.
        final var build = Files.readString(f.repo.resolve("build.gradle"));
        Files.writeString(f.repo.resolve("build.gradle"), "plugins { id 'base' }\n");
        Files.createDirectories(f.repo.resolve("sub"));
        Files.writeString(f.repo.resolve("sub/build.gradle"), build
            .replace("file('gradle/sava.properties')", "rootProject.file('gradle/sava.properties')")
            .replace("uri('../maven')", "uri('../../maven')")
            + "configurations { lazyTool { canBeConsumed = false } }\n");
        Files.writeString(f.repo.resolve("settings.gradle"), "include 'sub'\n", StandardOpenOption.APPEND);
        // Either setting alone defeats a probe that does not switch it off.
        Files.writeString(f.repo.resolve("gradle.properties"), "org.gradle.parallel=true\norg.gradle.configureondemand=true\n");
        f.commit();
        final var preview = f.run("preview", false, TARGET);
        expect(preview, 0, "WOULD UPDATE");
        contains(preview.summary, "fixture:leaf: 1 → 2");
        final var report = load(f.root.resolve("preview/fixture/baseline-0.properties"));
        contains(report.getProperty("configurations", ""), ":sub:project:runtimeClasspath");
        contains(report.getProperty("skipped_configurations", ""), ":sub:lazyTool (no declared dependencies)");
        expect(f.run("apply", true, TARGET), 0, "UPDATED");
        equal("gradle/sava.properties", f.git("diff", "--name-only"));
      }
    });
    test("Gradle: a catalog change outside the libraries updates a build that uses the catalog", () -> {
      try (final var f = new Fixture(true)) {
        f.boms("1");
        for (final var version : List.of(OLD, TARGET)) {
          final var catalog = Path.of(f.pom(version).toString().replace(".pom", ".toml"));
          Files.writeString(catalog, "[versions]\ntool = \"" + (version.equals(OLD) ? "1" : "2") + "\"\n"
              + "[bundles]\nall = [\"leaf\", \"unused\"]\n"
              + "[plugins]\nfixture = { id = \"fixture.plugin\", version = \"1\" }\n", StandardOpenOption.APPEND);
        }
        f.verification();
        f.commit();
        final var unread = f.run("unread", false, TARGET);
        expect(unread, 0, "UNAFFECTED");
        contains(unread.summary, "; no build file here mentions a version catalog, published catalog changed: versionAlias tool: 1 → 2 |");
        // The consumer's own import, as sava-build's settings plugin makes one, and a read through its accessor.
        Files.writeString(f.repo.resolve("settings.gradle"), "dependencyResolutionManagement { versionCatalogs { savaCatalog {"
            + " from(\"software.sava:solana-version-catalog:" + OLD + "\") } } }\n", StandardOpenOption.APPEND);
        Files.writeString(f.repo.resolve("build.gradle"), "println 'tool ' + savaCatalog.versions.tool.get()\n", StandardOpenOption.APPEND);
        f.commit();
        final var result = f.run("shape", false, TARGET);
        expect(result, 0, "WOULD UPDATE");
        contains(result.summary, "| WOULD UPDATE | published catalog changed: versionAlias tool: 1 → 2; version catalog mentioned in build.gradle, settings.gradle |");
        contains(Files.readString(f.root.resolve("shape/fixture/baseline-0.log")), "tool 1");
        final var report = load(f.root.resolve("shape/fixture/baseline-0.properties"));
        equal("1", report.getProperty("current.shape.versionAlias.tool"));
        equal("2", report.getProperty("target.shape.versionAlias.tool"));
        equal("fixture:leaf,fixture:unused", report.getProperty("current.shape.bundle.all"));
        equal("fixture.plugin:1", report.getProperty("target.shape.plugin.fixture"));
        equal("", f.git("status", "--porcelain"));
      }
    });
    test("Gradle: an artifact missing only from the target graph surfaces after the edit, and a rerun continues", () -> {
      try (final var f = new Fixture(true)) {
        final var artifact = f.maven.resolve("fixture/leaf/2/leaf-2.jar");
        final var aside = f.root.resolve("leaf-2.jar");
        Files.move(artifact, aside);
        f.commit();
        expect(f.run("preview", false, TARGET), 0, "WOULD UPDATE");
        final var failed = f.run("apply", true, TARGET);
        expect(failed, 1, "NEEDS REPAIR");
        contains(failed.summary, "local pin edit retained");
        contains(Files.readString(f.pin), "solanaBOMVersion \t= " + TARGET);
        Files.move(aside, artifact);
        final var retry = f.run("retry", true, TARGET);
        expect(retry, 0, "UPDATED");
        contains(retry.summary, "| " + OLD + " | UPDATED | Validated the pin edit an earlier run left in place");
        equal("gradle/sava.properties", f.git("diff", "--name-only"));
      }
    });
  }

  static class Fixture implements AutoCloseable {

    final Path root = Files.createTempDirectory("catalog-java-tests-").toRealPath();
    final Path repo = root.resolve("consumer");
    final Path maven = root.resolve("maven");
    final Path pin = repo.resolve("gradle/sava.properties");
    final Properties config = new Properties();
    final Properties registry = new Properties();
    /** Set for the helper after the defaults, GRADLE_OPTS included. */
    final Map<String, String> environment = new HashMap<>();
    final boolean real;

    Fixture(final boolean real) throws Exception {
      this.real = real;
      Files.createDirectories(pin.getParent());
      Files.writeString(pin, "# retain me\r\nsolanaBOMVersion \t= " + OLD + "\r\notherVersion=" + OLD + "\r\n");
      Files.writeString(repo.resolve(".gitignore"), ".gradle/\nbuild/\n");
      Files.writeString(repo.resolve("tracked.txt"), "original\n");
      Files.writeString(repo.resolve("settings.gradle"), settings("../maven"));
      final var invocation = real ? quote(gradle.toString()) + " --offline" : quote(JAVA) + " " + quote(SOURCE.toString()) + " --fake-gradle";
      Files.writeString(repo.resolve("gradlew"), "#!/bin/sh\nexec " + invocation + " \"$@\"\n");
      repo.resolve("gradlew").toFile().setExecutable(true, true);
      Files.writeString(repo.resolve("build.gradle"), """
        plugins { id 'java-library' }
        def pins = new Properties()
        file('gradle/sava.properties').withInputStream { pins.load(it) }
        repositories { maven { url = uri('../maven') } }
        dependencies {
            implementation platform("software.sava:solana-version-catalog:${pins.solanaBOMVersion}")
            implementation 'fixture:used'
        }
        tasks.named('check') { doLast { configurations.runtimeClasspath.files } }
        """);
      registry.setProperty("version", "1");
      registry.setProperty("consumers", "fixture");
      registry.setProperty("consumer.fixture.path", "consumer");
      registry.setProperty("consumer.fixture.pin", "gradle/sava.properties");
      registry.setProperty("consumer.fixture.builds", ".");
      registry.setProperty("consumer.fixture.enabled", "true");
      registry.setProperty("consumer.fixture.validation.0", "./gradlew --offline --no-daemon check");
      saveRegistry();
      saveConfig();
      publish("fixture", "used", "1", "<dependencies><dependency><groupId>fixture</groupId><artifactId>leaf</artifactId></dependency></dependencies>", "jar");
      publish("fixture", "leaf", "1", "", "jar");
      publish("fixture", "leaf", "2", "", "jar");
      boms("2");
    }

    String settings(final String relative) {
      return "rootProject.name='offline-consumer'\ndependencyResolutionManagement { repositories { maven { url=uri('" + relative + "') } } }\n";
    }

    void saveConfig() throws IOException {
      store(config, root.resolve("fake.properties"));
    }

    /** Registers a second build whose fake probe report takes the given shape. */
    void nested(final String shape, final String builds) throws IOException {
      config.setProperty("nested", shape);
      saveConfig();
      Files.createDirectories(repo.resolve("nested"));
      Files.writeString(repo.resolve("nested/settings.gradle"), "rootProject.name='nested'\n");
      registry.setProperty("consumer.fixture.builds", builds);
      saveRegistry();
    }

    void saveRegistry() throws IOException {
      store(registry, root.resolve("consumers.properties"));
    }

    Path pom(final String version) {
      return maven.resolve("software/sava/solana-version-catalog/" + version + "/solana-version-catalog-" + version + ".pom");
    }

    void boms(final String leafTarget) throws Exception {
      config.setProperty("leafTarget", leafTarget);
      saveConfig();
      for (final var version : List.of(OLD, TARGET)) {
        final var leaf = version.equals(OLD) ? "1" : leafTarget;
        final var unused = version.equals(OLD) ? "1" : "2";
        var constraints = "";
        for (final var entry : Map.of("used", "1", "leaf", leaf, "unused", unused).entrySet()) {
          constraints += "<dependency><groupId>fixture</groupId><artifactId>" + entry.getKey() + "</artifactId><version>" + entry.getValue() + "</version></dependency>";
        }
        final var stem = publish("software.sava", "solana-version-catalog", version, "<dependencyManagement><dependencies>" + constraints + "</dependencies></dependencyManagement>", "pom");
        Files.writeString(Path.of(stem + ".toml"), "[libraries]\nleaf={ module=\"fixture:leaf\", version=\"" + leaf + "\" }\nunused={ module=\"fixture:unused\", version=\"" + unused + "\" }\n");
        var constraintsJson = "";
        for (final var entry : Map.of("used", "1", "leaf", leaf, "unused", unused).entrySet()) {
          if (!constraintsJson.isEmpty()) {
            constraintsJson += ",";
          }
          constraintsJson += "{\"group\":\"fixture\",\"module\":\"" + entry.getKey() + "\",\"version\":{\"requires\":\"" + entry.getValue() + "\"}}";
        }
        final var catalogFile = stem.getFileName() + ".toml";
        var variants = "{\"name\":\"versionCatalogElements\",\"attributes\":{\"org.gradle.category\":\"platform\",\"org.gradle.usage\":\"version-catalog\"},\"files\":[{\"name\":\"" + catalogFile + "\",\"url\":\"" + catalogFile + "\"}]}";
        for (final var usage : List.of("java-api", "java-runtime")) {
          variants += ",{\"name\":\"" + usage + "\",\"attributes\":{\"org.gradle.category\":\"platform\",\"org.gradle.usage\":\"" + usage + "\"},\"dependencyConstraints\":[" + constraintsJson + "]}";
        }
        Files.writeString(Path.of(stem + ".module"), "{\"formatVersion\":\"1.1\",\"component\":{\"group\":\"software.sava\",\"module\":\"solana-version-catalog\",\"version\":\"" + version + "\"},\"variants\":[" + variants + "]}");
        Files.writeString(Path.of(stem + ".pom"), Files.readString(Path.of(stem + ".pom")).replace("</project>", "<!-- do_not_remove: published-with-gradle-metadata --></project>"));
      }
      verification();
    }

    static String pom(final String group, final String name, final String version, final String extra, final String packaging) {
      return "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion><groupId>" + group + "</groupId><artifactId>" + name + "</artifactId><version>" + version + "</version><packaging>" + packaging + "</packaging>" + extra + "</project>";
    }

    Path publish(final String group, final String name, final String version, final String extra, final String packaging) throws Exception {
      final var dir = maven.resolve(group.replace('.', '/')).resolve(name).resolve(version);
      Files.createDirectories(dir);
      final var stem = dir.resolve(name + "-" + version);
      Files.writeString(Path.of(stem + ".pom"), pom(group, name, version, extra, packaging));
      if (packaging.equals("jar")) {
        try (final var zip = new ZipOutputStream(Files.newOutputStream(Path.of(stem + ".jar")))) {
          zip.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
          zip.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
          zip.closeEntry();
        }
      }
      return stem;
    }

    void verification() throws Exception {
      final var xml = new StringBuilder("<verification-metadata xmlns=\"https://schema.gradle.org/dependency-verification\"><configuration><verify-metadata>true</verify-metadata><verify-signatures>false</verify-signatures></configuration><components>");
      try (final var walk = Files.walk(maven)) {
        for (final var pom : walk.filter(p -> p.toString().endsWith(".pom")).sorted().toList()) {
          final var relative = maven.relativize(pom.getParent());
          final int n = relative.getNameCount();
          xml.append("<component group=\"").append(relative.subpath(0, n - 2).toString().replace('/', '.')).append("\" name=\"").append(relative.getName(n - 2)).append("\" version=\"").append(relative.getName(n - 1)).append("\">");
          try (final var files = Files.list(pom.getParent())) {
            for (final var artifact : files.sorted().toList()) {
              xml.append("<artifact name=\"").append(artifact.getFileName()).append("\"><sha256 value=\"").append(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(artifact)))).append("\"/></artifact>");
            }
          }
          xml.append("</component>");
        }
      }
      Files.writeString(repo.resolve("gradle/verification-metadata.xml"), xml.append("</components></verification-metadata>").toString());
    }

    String git(final String... args) throws Exception {
      final var cmd = new ArrayList<>(List.of("git", "-c", "core.hooksPath=/dev/null", "-c", "commit.gpgSign=false", "-C", repo.toString()));
      cmd.addAll(List.of(args));
      final var log = root.resolve("git.log");
      final var error = root.resolve("git.err");
      final var process = new ProcessBuilder(cmd).redirectOutput(log.toFile()).redirectError(error.toFile()).start();
      require(process.waitFor(30, TimeUnit.SECONDS), "Git fixture command timed out");
      final var text = Files.readString(log).trim();
      require(process.exitValue() == 0, Files.readString(error));
      return text;
    }

    void write(final String path, final String text) throws IOException {
      final var file = repo.resolve(path);
      Files.createDirectories(file.getParent());
      Files.writeString(file, text);
    }

    void commit() throws Exception {
      commit("false");
    }

    void commit(final String autocrlf) throws Exception {
      git("init", "-q", "-b", "main");
      git("config", "core.autocrlf", autocrlf);
      git("add", ".");
      git("-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "commit", "-qm", "fixture");
    }

    Process start(final String name, final boolean apply, final String target, final String... extra) throws IOException {
      final var cmd = new ArrayList<>(List.of(JAVA, HELPER.toString(), "--version", target, "--workspace", root.toString(), "--registry", root.resolve("consumers.properties").toString(), "--report-dir", root.resolve(name).toString()));
      if (apply) {
        cmd.add("--apply");
      }
      cmd.addAll(List.of(extra));
      final var builder = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(root.resolve(name + ".log").toFile());
      // The caller's own Gradle overrides must not reach the fixtures.
      builder.environment().keySet().removeIf(key -> key.startsWith("ORG_GRADLE_PROJECT_") || key.equals("GRADLE_OPTS"));
      builder.environment().putAll(Map.of("GRADLE_USER_HOME", root.resolve("gradle-home").toString(), "CATALOG_TEST_FIXTURE", root.toString(), "CATALOG_TEST_KEEP", "fixture-sentinel"));
      builder.environment().putAll(environment);
      if (Files.isDirectory(root.resolve("bin"))) {
        builder.environment().merge("PATH", root.resolve("bin").toString(), (path, bin) -> bin + File.pathSeparator + path);
      }
      return builder.start();
    }

    Result run(final String name, final boolean apply, final String target, final String... extra) throws Exception {
      final var report = root.resolve(name);
      final var log = root.resolve(name + ".log");
      final var process = start(name, apply, target, extra);
      if (!process.waitFor(180, TimeUnit.SECONDS)) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        throw new AssertionError("Timed out: " + name);
      }
      final int code = process.exitValue();
      var diagnostics = Files.readString(log);
      if (Files.exists(report)) {
        try (final var walk = Files.walk(report)) {
          for (final var p : walk.filter(p -> p.toString().endsWith(".log")).sorted().toList()) {
            diagnostics += "\n" + p.getFileName() + ":\n" + Files.readString(p);
          }
        }
      }
      final var summary = report.resolve("summary.md");
      return new Result(code, Files.exists(summary) ? Files.readString(summary) : "", diagnostics);
    }

    public void close() throws IOException {
      try (final var walk = Files.walk(root)) {
        for (final var p : walk.sorted(Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(p);
        }
      }
    }
  }

  static void fakeGradle(final String[] args) throws Exception {
    final var root = Path.of(System.getenv("CATALOG_TEST_FIXTURE"));
    final var config = load(root.resolve("fake.properties"));
    final var values = new HashMap<String, String>();
    for (final var arg : args) {
      if (arg.startsWith("-P") && arg.contains("=")) {
        final int split = arg.indexOf('=');
        values.put(arg.substring(2, split), arg.substring(split + 1));
      }
    }
    final var home = fakeHome(args, config);
    final boolean cold = !home.equals(root.resolve("gradle-home"));
    if (cold && Boolean.parseBoolean(config.getProperty("checkCold"))) {
      require(System.getenv("GRADLE_RO_DEP_CACHE") == null, "A cold run inherited the read-only dependency cache");
      // The variable names the cold home too: the option does not reach a build that a check starts by itself.
      equal(home.toString(), System.getenv("GRADLE_USER_HOME"));
      final var copied = load(home.resolve("gradle.properties"));
      equal(Set.of("org.gradle.java.installations.paths", "org.gradle.java.installations.auto-download"), copied.stringPropertyNames());
      // Read as Gradle reads it, so the copy must be written in the properties file encoding.
      equal("/fixture/jdk-\u00e9", copied.getProperty("org.gradle.java.installations.paths"));
      equal("false", copied.getProperty("org.gradle.java.installations.auto-download"));
      equal("fixture-user", System.getenv("ORG_GRADLE_PROJECT_savaGithubPackagesUsername"));
      equal("fixture-secret", System.getenv("ORG_GRADLE_PROJECT_savaGithubPackagesPassword"));
      equal("fixture-sentinel", System.getenv("CATALOG_TEST_KEEP"));
      Files.writeString(root.resolve(values.containsKey("catalogPropagationOutput") ? "cold-probe" : "cold-validation"), "checked\n");
    }
    final var phase = values.containsKey("catalogPropagationOutput") ? "baseline" : "validation";
    if (phase.equals(config.getProperty("mutate"))) {
      Files.writeString(Path.of("tracked.txt"), "concurrent edit\n");
    }
    if (!values.containsKey("catalogPropagationOutput")) {
      final var marker = Path.of("build/validation-ran");
      Files.createDirectories(marker.getParent());
      Files.writeString(marker, "validated\n");
      if (Boolean.parseBoolean(config.getProperty("slowGit"))) {
        Files.writeString(root.resolve("git.slow"), "from here on\n");
      }
      final var snapshot = config.getProperty("snapshotSummary");
      if (snapshot != null) {
        Files.copy(root.resolve(snapshot).resolve("summary.md"), root.resolve("summary-during-validation.md"));
      }
      if (Boolean.parseBoolean(config.getProperty("validationHang"))) {
        // Moved into place, so that the test never reads a marker still being written.
        final var written = Files.writeString(root.resolve("validation.pid.tmp"), Long.toString(ProcessHandle.current().pid()));
        Files.move(written, root.resolve("validation.pid"), StandardCopyOption.ATOMIC_MOVE);
        Thread.sleep(TimeUnit.MINUTES.toMillis(3));
      }
      if (config.getProperty("validationFail", "false").equals("long")) {
        System.out.print("\nFAILURE: Build failed with an exception.\n\n* What went wrong:\nExecution failed for task ':check'.\n> "
            + LONG.getFirst() + " password=\"" + "Bearer in-value ".repeat(300_000) + "\n\n* Try:\n> Run with --stacktrace option to get the stack trace.\n");
        System.exit(1);
      }
      if (config.getProperty("validationFail", "false").equals("masking")) {
        final int from = Integer.parseInt(config.getProperty("maskingFrom"));
        final var cases = MASKING.subList(from, Math.min(from + MASKING_AT_ONCE, MASKING.size()));
        System.out.print("\nFAILURE: Build failed with an exception.\n\n* What went wrong:\nExecution failed for task ':check'.\n> "
            + join(cases, List::getFirst) + "\n\n* Try:\n> Run with --stacktrace option to get the stack trace.\n");
        System.exit(1);
      }
      if (Boolean.parseBoolean(config.getProperty("validationFail"))) {
        // Shaped like a Gradle failure whose message quotes credentials in the forms the helper must mask.
        System.out.print("""

            FAILURE: Build failed with an exception.

            * What went wrong:
            Execution failed for task ':check'.
            > boom https://user:in-address@repo.example/x?token=in-query Authorization: Bearer in-header.1
               {"token":"in-json"} sent Bearer after-scheme_1 over Basic authentication.
               Basic dXNlckxpbmVhcg or Bearer "in-quotes" with password=ab"in-tail and {\\"token\\":\\"in-escaped\\"}
               and password = "in spaces" or password="it's-in-apostrophe" then {"token":""} done

            * Try:
            > Run with --stacktrace option to get the stack trace.
            """);
        System.exit(1);
      }
      return;
    }
    // A build other than the root: "skipped" reads no catalog and uses a module of its own, "differs" reads another catalog.
    final var nested = Path.of("").toRealPath().equals(root.resolve("consumer")) ? "" : config.getProperty("nested", "");
    final boolean inspected = !nested.equals("skipped");
    final var report = new Properties();
    report.setProperty("schema_version", "3");
    report.setProperty("gradle_user_home", home.toString());
    report.setProperty("catalogs", inspected ? "inspected" : "skipped");
    report.setProperty("modules", Boolean.parseBoolean(config.getProperty("noModules")) ? ""
        : inspected ? "fixture:used\nfixture:leaf" : "fixture:tool");
    report.setProperty("configurations", ":runtimeClasspath");
    report.setProperty("errors", config.getProperty("probeErrors", ""));
    for (final var role : List.of("current", "target")) {
      final var version = values.get("catalogPropagation" + (role.equals("current") ? "Current" : "Target"));
      final var stem = root.resolve("maven/software/sava/solana-version-catalog/" + version + "/solana-version-catalog-" + version);
      report.setProperty(role + "_pom", stem + ".pom");
      report.setProperty(role + "_catalog", stem + ".toml");
      if (inspected) {
        report.setProperty(role + ".library.fixture:leaf", version.equals(OLD) ? "1"
            : nested.equals("differs") ? "9" : config.getProperty("catalogLeafTarget", config.getProperty("leafTarget", "2")));
        report.setProperty(role + ".shape.library.leaf", "fixture:leaf");
        if (config.getProperty("nested", "").equals("skipped")) {
          report.setProperty(role + ".library.fixture:tool", version.equals(OLD) ? "1" : "2");
          report.setProperty(role + ".shape.library.tool", "fixture:tool");
        }
        if (config.containsKey("shapeChange")) {
          report.setProperty(role + ".shape." + config.getProperty("shapeChange"), version.equals(OLD) ? "1" : "2");
        }
      }
    }
    store(report, Path.of(values.get("catalogPropagationOutput")));
    // Like the real probe: the report is stored first, then its findings fail the build.
    if (config.containsKey("probeErrors")) {
      System.exit(1);
    }
  }

  /** The home as Gradle chooses it: the option outranks a gradle.user.home property in GRADLE_OPTS, and that the variable. */
  static Path fakeHome(final String[] args, final Properties config) {
    if (!Boolean.parseBoolean(config.getProperty("ignoreHomeOption"))) {
      for (int i = 0; i + 1 < args.length; i++) {
        if (args[i].equals("--gradle-user-home")) {
          return Path.of(args[i + 1]);
        }
      }
    }
    for (final var option : System.getenv().getOrDefault("GRADLE_OPTS", "").split(" ")) {
      if (option.startsWith("-Dgradle.user.home=")) {
        return Path.of(option.substring("-Dgradle.user.home=".length()));
      }
    }
    return Path.of(System.getenv("GRADLE_USER_HOME"));
  }

  /** Runs the stop driver for one check and returns what it printed, without the helper's progress lines. */
  static List<String> stopCheck(final Fixture f, final String check) throws Exception {
    final var log = f.root.resolve("stop-" + check + ".log");
    final var builder = new ProcessBuilder(JAVA, "StopChecks.java", check, f.root.resolve("stop-work").toString(), f.root.toString(), TARGET)
        .directory(f.root.resolve("stop-checks").toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
    builder.environment().merge("PATH", f.root.resolve("stop-bin").toString(), (path, bin) -> bin + File.pathSeparator + path);
    // Each of these has the JVM announce itself on the console that is compared line for line below.
    builder.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"));
    final var process = builder.start();
    if (!process.waitFor(120, TimeUnit.SECONDS)) {
      process.descendants().forEach(ProcessHandle::destroyForcibly);
      process.destroyForcibly();
      throw new AssertionError("Timed out: stop check " + check);
    }
    return Files.readAllLines(log).stream().filter(line -> !line.startsWith("  ")).toList();
  }

  static String join(final List<List<String>> cases, final Function<List<String>, String> side) {
    return String.join(" ", cases.stream().map(side).toList());
  }

  /** The words of the cases that stand for a secret: those that start with "in-". */
  static List<String> secrets(final List<List<String>> cases) {
    final var words = Pattern.compile("in-[a-z-]+").matcher(join(cases, List::getFirst));
    final var found = new ArrayList<String>();
    while (words.find()) {
      found.add(words.group());
    }
    require(found.size() >= cases.size(), "The cases name too few secrets");
    return found;
  }

  static Properties load(final Path path) throws IOException {
    final var result = new Properties();
    try (final var in = Files.newInputStream(path)) {
      result.load(in);
    }
    return result;
  }

  static void store(final Properties values, final Path path) throws IOException {
    try (final var out = Files.newOutputStream(path)) {
      values.store(out, "test fixture");
    }
  }

  static Path executable(final String name) {
    for (final var directory : System.getenv("PATH").split(File.pathSeparator)) {
      final var candidate = Path.of(directory, name);
      if (Files.isExecutable(candidate)) {
        return candidate;
      }
    }
    throw new AssertionError("Not on PATH: " + name);
  }

  static String quote(final String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  static void require(final boolean condition, final String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  static void equal(final Object expected, final Object actual) {
    require(Objects.equals(expected, actual), "Expected " + expected + ", got " + actual);
  }

  static void contains(final String value, final String expected) {
    require(value.contains(expected), "Missing " + expected + " in:\n" + value);
  }

  static void matches(final String value, final String pattern) {
    require(Pattern.compile(pattern).matcher(value).find(), "Nothing matches " + pattern + " in:\n" + value);
  }

  static void expect(final Result result, final int code, final String status) {
    require(result.code == code && result.summary.contains(status), "Expected exit " + code + "/" + status + ":\n" + result.diagnostics + "\n" + result.summary);
  }

  static void test(final String name, final Check check) {
    try {
      check.run();
      passed++;
      System.out.println("PASS " + name);
    } catch (final Throwable failure) {
      failed++;
      System.err.println("FAIL " + name);
      failure.printStackTrace();
    }
  }
}
