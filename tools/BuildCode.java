import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import jdk.jshell.ExpressionSnippet;
import jdk.jshell.JShell;
import jdk.jshell.Snippet;
import jdk.jshell.SnippetEvent;
import jdk.jshell.SourceCodeAnalysis;
import jdk.jshell.VarSnippet;

/**
 * Checks and prepares all course code before the slides are rendered.
 *
 * For every lecture folder code/NN-name/ it
 *  1. compiles all *.java files (javac --release 25 -Xlint:all) into _build/classes/NN-name:
 *     those of the folder itself (the unnamed package) and those of package folders such as
 *     cloakroom/Locker.java (package cloakroom;),
 *  2. runs every program that has an input file X.in or a "// @run" marker and
 *     writes the console transcript to _build/out/NN-name/X.txt (cloakroom/X.txt for a package),
 *  3. evaluates every *.jsh file with JShell and writes a jshell-style transcript
 *     to _build/out/NN-name/X.jsh.txt,
 *  4. checks that every file in broken/ really fails to compile and writes the
 *     compiler message to _build/out/NN-name/broken/X.txt (warnings/: compiles with a warning);
 *     broken/ and warnings/ may have package folders, too (broken/security/X.java),
 *  5. takes screenshots of JavaFX programs (see FxShots.java) if the lecture has a screenshots.txt,
 * and finally writes course.code-workspace (one VS Code project per lecture folder).
 *
 * Steps 1 to 4 and 5 run on demand: a lecture is built again only when its code (or this tool) changed
 * (_build/stamps/NN-name.txt), a screenshot only when its program, the classes it uses or its line in
 * screenshots.txt changed (images/NN-name/screenshots/screenshots.sha, committed with the images).
 * COURSE_CLEAN=1 (build.ps1 -Clean) deletes the build output and takes everything again.
 *
 * Markers in Java files: "// @run" (run without input), "// @args a b" (run with these
 * command-line arguments), "// @expect-exception" (run; a non-zero exit is the point of the
 * example). In .jsh files: "// @expect-error". Files in warnings/ must compile with a warning.
 *
 * Usage (in the course folder): java _extensions/se-slides/tools/BuildCode.java [lecture ...]
 *        (default: all lectures)
 * Quarto calls it as pre-render script and passes the files being rendered in
 * QUARTO_PROJECT_INPUT_FILES; only the matching lectures are built then.
 *
 * Export for students: java BuildCode.java --export-code DIR [lecture ...]
 *        (default: the lectures in release.txt, or all if there is none) copies the git-tracked
 *        files of code/NN-name/ to DIR/code/NN-name/ and writes DIR/course.code-workspace and
 *        DIR/.gitignore; nothing is compiled.
 */
public class BuildCode {

    static final Path ROOT = Path.of("").toAbsolutePath();
    static final Path CODE = ROOT.resolve("code");
    static final Path BUILD = ROOT.resolve("_build");
    /** Folder of this tool; set by prerender.ts, defaults to the extension inside the course. */
    static final Path TOOLS = Path.of(System.getenv().getOrDefault("SE_SLIDES_TOOLS",
            ROOT.resolve("_extensions").resolve("se-slides").resolve("tools").toString()));
    static final int RELEASE = 25;
    static final int RUN_TIMEOUT_SECONDS = 20;

    static final boolean CLEAN = System.getenv("COURSE_CLEAN") != null;
    static final boolean STRICT = System.getenv("COURSE_STRICT") != null;

    static int errors = 0;
    static int warnings = 0;

    public static void main(String[] args) throws Exception {
        if (Runtime.version().feature() < RELEASE) {
            System.err.println("BuildCode needs JDK " + RELEASE + "+, running on " + Runtime.version()
                    + ". Run _extensions/se-slides/tools/bootstrap.ps1 or set COURSE_JAVA.");
            System.exit(2);
        }
        // Same results on every machine (jshell snippets run inside this JVM)
        Locale.setDefault(Locale.US);
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/Berlin"));
        if (args.length > 0 && args[0].equals("--export-code")) {
            if (args.length < 2) {
                System.err.println("Usage: BuildCode.java --export-code DIR [lecture ...]");
                System.exit(2);
            }
            List<String> wanted = List.of(args).subList(2, args.length);
            exportCode(Path.of(args[1]).toAbsolutePath(),
                    wanted.isEmpty() ? releasedLectures() : matchLectures(allLectures(), wanted));
            return;
        }
        List<String> lectures = selectLectures(args);
        if (CLEAN) {
            for (String d : List.of("classes", "out", "stamps", "fxclasses")) deleteTree(BUILD.resolve(d));
        }
        Path tools = compileTools();
        for (String lecture : lectures) {
            buildLecture(lecture, tools);
            takeScreenshots(lecture);
        }
        writeWorkspace();
        System.out.printf("BuildCode: %d lecture(s), %d warning(s), %d error(s)%n",
                lectures.size(), warnings, errors);
        if (errors > 0) System.exit(1);
    }

    // ---------------------------------------------------------------- selection

    static List<String> allLectures() throws IOException {
        if (!Files.isDirectory(CODE)) return List.of();
        try (Stream<Path> s = Files.list(CODE)) {
            return s.filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.matches("\\d\\d[a-z]?-.*"))
                    .sorted().toList();
        }
    }

    static List<String> selectLectures(String[] args) throws IOException {
        List<String> all = allLectures();
        List<String> wanted = new ArrayList<>(List.of(args));
        String inputs = System.getenv("QUARTO_PROJECT_INPUT_FILES");
        boolean renderAll = System.getenv("QUARTO_PROJECT_RENDER_ALL") != null;
        if (wanted.isEmpty() && inputs != null && !renderAll) {
            for (String line : inputs.split("\\R")) {
                String name = Path.of(line.trim()).getFileName().toString().replaceFirst("\\.qmd$", "");
                wanted.add(name);
            }
        }
        if (wanted.isEmpty()) return all;
        return matchLectures(all, wanted);
    }

    /** The lectures matching the names: "05-loops" or just "05". */
    static List<String> matchLectures(List<String> all, List<String> wanted) {
        return all.stream().filter(l -> wanted.stream().anyMatch(w -> l.equals(w) || l.startsWith(w + "-"))).toList();
    }

    /**
     * The code folders of the lectures in release.txt (one name per line, # comments), or all
     * if the course has no release.txt. A line that matches no deck and no code folder is an error.
     */
    static List<String> releasedLectures() throws IOException {
        List<String> all = allLectures();
        Path file = ROOT.resolve("release.txt");
        if (!Files.exists(file)) return all;
        List<String> decks = new ArrayList<>(all);
        Path lectures = ROOT.resolve("lectures");
        if (Files.isDirectory(lectures)) {
            try (Stream<Path> s = Files.list(lectures)) {
                s.map(p -> p.getFileName().toString()).filter(n -> n.matches("\\d.*\\.qmd"))
                 .forEach(n -> decks.add(n.replaceFirst("\\.qmd$", "")));
            }
        }
        List<String> wanted = new ArrayList<>();
        for (String line : Files.readAllLines(file)) {
            String name = line.replaceFirst("#.*", "").trim();
            if (name.isEmpty()) continue;
            if (matchLectures(decks, List.of(name)).isEmpty()) {
                System.err.println("release.txt: no lecture matches '" + name + "'");
                System.exit(1);
            }
            wanted.add(name);
        }
        return matchLectures(all, wanted);
    }

    // ---------------------------------------------------------------- per lecture

    /** Builds a lecture, or replays the messages of the last build if nothing changed. */
    static void buildLecture(String lecture, Path tools) throws Exception {
        Path stamp = BUILD.resolve("stamps").resolve(lecture + ".txt");
        String hash = inputHash(lecture);
        if (Files.exists(stamp) && Files.isDirectory(BUILD.resolve("classes").resolve(lecture))
                && Files.isDirectory(BUILD.resolve("out").resolve(lecture))) {
            // line 1: hash, line 2: number of warnings, then the messages of that build
            String[] parts = Files.readString(stamp).split("\n", 3);
            if (parts[0].equals(hash)) {
                System.out.print(parts.length > 2 ? parts[2] : "");
                warnings += Integer.parseInt(parts[1]);
                System.out.println("BuildCode: " + lecture + " is up to date");
                return;
            }
        }
        Files.deleteIfExists(stamp);
        int errorsBefore = errors;
        int warningsBefore = warnings;
        PrintStream console = System.out;
        ByteArrayOutputStream messages = new ByteArrayOutputStream();
        System.setOut(new PrintStream(new TeeOutputStream(console, messages), true, StandardCharsets.UTF_8));
        try {
            buildLectureNow(lecture, tools);
        } finally {
            System.setOut(console);
        }
        if (errors == errorsBefore) {
            Files.createDirectories(stamp.getParent());
            Files.writeString(stamp, hash + "\n" + (warnings - warningsBefore) + "\n"
                    + messages.toString(StandardCharsets.UTF_8));
        }
    }

    static void buildLectureNow(String lecture, Path tools) throws Exception {
        Path src = CODE.resolve(lecture);
        Path classes = BUILD.resolve("classes").resolve(lecture);
        Path out = BUILD.resolve("out").resolve(lecture);
        deleteTree(classes);
        deleteTree(out);
        Files.createDirectories(classes);
        Files.createDirectories(out);

        List<Path> javaFiles = sourceFiles(src);
        if (!javaFiles.isEmpty()) {
            boolean ok = compile(javaFiles, classes, lecture, true);
            if (ok) {
                for (Path f : javaFiles) runIfWanted(f, src, classes, tools, out);
            }
        }
        for (Path jsh : listFiles(src, ".jsh")) runJShell(jsh, out.resolve(jsh.getFileName() + ".txt"));
        for (String dir : List.of("broken", "warnings")) {
            Path from = src.resolve(dir);
            for (Path f : javaFiles(from, Set.of())) {
                Path to = out.resolve(dir).resolve(from.relativize(f.getParent()));
                Files.createDirectories(to);
                checkBroken(f, to, dir.equals("warnings"), classes);
            }
        }
    }

    /** Hash of everything the build of a lecture depends on. */
    static String inputHash(String lecture) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        Path src = CODE.resolve(lecture);
        for (Path dir : List.of(src, src.resolve("broken"), src.resolve("warnings"))) {
            List<Path> files = new ArrayList<>();
            for (Path f : javaFiles(dir, dir.equals(src) ? NOT_PACKAGES : Set.of())) {
                files.add(f);
                Path in = f.resolveSibling(baseName(f) + ".in");
                if (Files.exists(in)) files.add(in);
            }
            files.addAll(listFiles(dir, ".jsh"));
            for (Path f : files) addToHash(md, ROOT.relativize(f).toString().replace('\\', '/'), f);
        }
        addToHash(md, "BuildCode", TOOLS.resolve("BuildCode.java"));
        addToHash(md, "EchoRunner", TOOLS.resolve("EchoRunner.java"));
        md.update(Runtime.version().toString().getBytes(StandardCharsets.UTF_8));
        return java.util.HexFormat.of().formatHex(md.digest());
    }

    /** Adds name and text of a file; line endings do not matter (git may convert them). */
    static void addToHash(MessageDigest md, String name, Path file) throws IOException {
        md.update((name + "\n").getBytes(StandardCharsets.UTF_8));
        md.update(Files.readString(file).replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8));
        md.update((byte) 0);
    }

    /** Writes to two streams. */
    static class TeeOutputStream extends java.io.OutputStream {
        private final java.io.OutputStream a, b;
        TeeOutputStream(java.io.OutputStream a, java.io.OutputStream b) { this.a = a; this.b = b; }
        @Override public void write(int c) throws IOException { a.write(c); b.write(c); }
        @Override public void write(byte[] buf, int off, int len) throws IOException { a.write(buf, off, len); b.write(buf, off, len); }
        @Override public void flush() throws IOException { a.flush(); b.flush(); }
    }

    static List<Path> listFiles(Path dir, String ext) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.toString().endsWith(ext)).sorted().toList();
        }
    }

    /** Subfolders of a lecture folder that hold no packages of its programs. */
    static final Set<String> NOT_PACKAGES = Set.of("broken", "warnings", "fx");

    /** The programs of a lecture: the folder itself and its package folders, without broken/, warnings/ and fx/. */
    static List<Path> sourceFiles(Path src) throws IOException {
        return javaFiles(src, NOT_PACKAGES);
    }

    /**
     * The .java files of a source folder: those at its top level (the unnamed package) and those in
     * subfolders whose files declare the package of their folder (cloakroom/Locker.java with
     * "package cloakroom;"). Other subfolders (build output, resources, hidden folders and the
     * folders in skip) are left out.
     */
    static List<Path> javaFiles(Path root, Set<String> skip) throws IOException {
        List<Path> files = new ArrayList<>(listFiles(root, ".java"));
        if (!Files.isDirectory(root)) return files;
        List<Path> dirs;
        try (Stream<Path> s = Files.list(root)) {
            dirs = s.filter(Files::isDirectory)
                    .filter(d -> !skip.contains(d.getFileName().toString()) && !d.getFileName().toString().startsWith("."))
                    .sorted().toList();
        }
        for (Path dir : dirs) {
            try (Stream<Path> s = Files.walk(dir)) {
                for (Path f : s.filter(p -> p.toString().endsWith(".java") && Files.isRegularFile(p)).sorted().toList()) {
                    String folder = root.relativize(f.getParent()).toString().replace(File.separatorChar, '.');
                    if (packageOf(f).equals(folder)) files.add(f);
                }
            }
        }
        return files;
    }

    private static final Pattern PACKAGE = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");

    /** The package a Java file declares, "" for the unnamed package. */
    static String packageOf(Path file) throws IOException {
        Matcher m = PACKAGE.matcher(Files.readString(file));
        return m.find() ? m.group(1) : "";
    }

    // ---------------------------------------------------------------- compiling

    static boolean compile(List<Path> files, Path classes, String label, boolean report) throws IOException {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = javac.getStandardFileManager(diags, Locale.ENGLISH, StandardCharsets.UTF_8)) {
            List<String> options = List.of("--release", String.valueOf(RELEASE), "-Xlint:all", "-g",
                    "-encoding", "UTF-8", "-d", classes.toString());
            boolean ok = javac.getTask(null, fm, diags, options, null,
                    fm.getJavaFileObjectsFromPaths(files)).call();
            if (report) {
                for (Diagnostic<? extends JavaFileObject> d : diags.getDiagnostics()) {
                    String where = d.getSource() == null ? label
                            : ROOT.relativize(Path.of(d.getSource().toUri())) + ":" + d.getLineNumber();
                    String kind = d.getKind() == Diagnostic.Kind.ERROR ? "error" : "warning";
                    System.out.println(where + ": " + kind + ": " + d.getMessage(Locale.ENGLISH));
                    if (d.getKind() == Diagnostic.Kind.ERROR) errors++;
                    else if (d.getKind() == Diagnostic.Kind.WARNING || d.getKind() == Diagnostic.Kind.MANDATORY_WARNING) warnings++;
                }
            }
            return ok;
        }
    }

    static Path compileTools() throws IOException {
        Path out = BUILD.resolve("tools");
        Path src = TOOLS.resolve("EchoRunner.java");
        Path cls = out.resolve("EchoRunner.class");
        if (!Files.exists(cls) || Files.getLastModifiedTime(cls).compareTo(Files.getLastModifiedTime(src)) < 0) {
            Files.createDirectories(out);
            if (!compile(List.of(src), out, "tools", true)) throw new IllegalStateException("cannot compile EchoRunner");
        }
        return out;
    }

    /**
     * Files in broken/ demonstrate compiler errors: they must fail, and the message is recorded.
     * Files in warnings/ (warnings = true) must compile with at least one -Xlint:all warning.
     * The lecture's compiled classes are on the classpath, so the file may use them.
     */
    static void checkBroken(Path file, Path out, boolean warnings, Path classes) throws IOException {
        Path tmp = Files.createTempDirectory("broken");
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        boolean ok;
        try (StandardJavaFileManager fm = javac.getStandardFileManager(diags, Locale.ENGLISH, StandardCharsets.UTF_8)) {
            List<String> options = warnings
                    ? List.of("--release", String.valueOf(RELEASE), "-Xlint:all", "-encoding", "UTF-8",
                            "-cp", classes.toString(), "-d", tmp.toString())
                    : List.of("--release", String.valueOf(RELEASE), "-encoding", "UTF-8",
                            "-cp", classes.toString(), "-d", tmp.toString());
            ok = javac.getTask(null, fm, diags, options,
                    null, fm.getJavaFileObjectsFromPaths(List.of(file))).call();
        }
        deleteTree(tmp);
        String rel = ROOT.relativize(file).toString().replace('\\', '/');
        if (!warnings && ok) {
            System.out.println(rel + ": error: expected a compile error, but the file compiles");
            errors++;
            return;
        }
        if (warnings && !ok) {
            System.out.println(rel + ": error: files in warnings/ must compile");
            errors++;
            return;
        }
        Diagnostic.Kind wanted = warnings ? Diagnostic.Kind.WARNING : Diagnostic.Kind.ERROR;
        String word = warnings ? "warning" : "error";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Diagnostic<? extends JavaFileObject> d : diags.getDiagnostics()) {
            Diagnostic.Kind kind = d.getKind() == Diagnostic.Kind.MANDATORY_WARNING ? Diagnostic.Kind.WARNING : d.getKind();
            if (kind != wanted) continue;
            count++;
            sb.append(file.getFileName()).append(':').append(d.getLineNumber()).append(": ").append(word).append(": ")
              .append(d.getMessage(Locale.ENGLISH)).append('\n');
            String line = sourceLine(file, (int) d.getLineNumber());
            if (line != null) {
                sb.append(line).append('\n');
                sb.append(" ".repeat((int) Math.max(0, d.getColumnNumber() - 1))).append("^\n");
            }
        }
        if (warnings && count == 0) {
            System.out.println(rel + ": error: expected a compiler warning (-Xlint:all), but there is none");
            errors++;
            return;
        }
        sb.append(count).append(' ').append(word).append(count == 1 ? "\n" : "s\n");
        Files.writeString(out.resolve(file.getFileName().toString().replaceFirst("\\.java$", ".txt")), sb.toString());
    }

    static String sourceLine(Path file, int n) throws IOException {
        List<String> lines = Files.readAllLines(file);
        return n >= 1 && n <= lines.size() ? lines.get(n - 1) : null;
    }

    // ---------------------------------------------------------------- running

    static void runIfWanted(Path file, Path src, Path classes, Path tools, Path out) throws Exception {
        String text = Files.readString(file);
        String name = file.getFileName().toString().replaceFirst("\\.java$", "");
        String pkg = packageOf(file);
        String className = pkg.isEmpty() ? name : pkg + "." + name;
        Path transcriptFile = out.resolve(src.relativize(file).toString().replaceFirst("\\.java$", ".txt"));
        Path input = file.resolveSibling(name + ".in");
        boolean hasInput = Files.exists(input);
        List<String> programArgs = argsMarker(text);
        boolean expectException = text.contains("// @expect-exception");
        if (!hasInput && !text.contains("// @run") && programArgs == null && !expectException) return;
        if (!text.contains("static void main")) {
            System.out.println(ROOT.relativize(file) + ": error: marked for running but has no main method");
            errors++;
            return;
        }
        String java = ProcessHandle.current().info().command().orElse("java");
        List<String> cmd = new ArrayList<>(List.of(java,
                "-Duser.language=en", "-Duser.country=US", "-Duser.timezone=Europe/Berlin",
                "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-cp", classes + File.pathSeparator + tools, "EchoRunner", className));
        if (programArgs != null) cmd.addAll(programArgs);
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.redirectInput(hasInput ? ProcessBuilder.Redirect.from(input.toFile())
                : ProcessBuilder.Redirect.from(new File(System.getProperty("os.name").startsWith("Windows") ? "NUL" : "/dev/null")));
        Process p = pb.start();
        byte[] bytes;
        try (var in = p.getInputStream()) {
            bytes = in.readAllBytes();
        }
        if (!p.waitFor(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            System.out.println(ROOT.relativize(file) + ": error: did not finish within " + RUN_TIMEOUT_SECONDS + " s");
            errors++;
            return;
        }
        String transcript = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n");
        Files.createDirectories(transcriptFile.getParent());
        Files.writeString(transcriptFile, transcript);
        int exit = p.exitValue();
        if (exit != 0 && !expectException) {
            System.out.println(ROOT.relativize(file) + ": error: exit code " + exit + "\n" + indent(transcript));
            errors++;
        } else if (exit == 0 && expectException) {
            System.out.println(ROOT.relativize(file) + ": error: marked @expect-exception but finished normally");
            errors++;
        }
    }

    /**
     * Command-line arguments from a "// @args a b "c d"" marker (double quotes group words),
     * or null without a marker.
     */
    static List<String> argsMarker(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*//\\s*@args\\b(.*)$").matcher(text);
        if (!m.find()) return null;
        List<String> args = new ArrayList<>();
        java.util.regex.Matcher w = java.util.regex.Pattern.compile("\"([^\"]*)\"|(\\S+)").matcher(m.group(1));
        while (w.find()) args.add(w.group(1) != null ? w.group(1) : w.group(2));
        return args;
    }

    // ---------------------------------------------------------------- jshell

    static void runJShell(Path file, Path outFile) throws IOException {
        String source = Files.readString(file).replace("\r\n", "\n");
        boolean expectError = source.contains("// @expect-error");
        ByteArrayOutputStream programOut = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(programOut, true, StandardCharsets.UTF_8);
        StringBuilder transcript = new StringBuilder();
        int failures = 0;
        try (JShell js = JShell.builder().out(ps).err(ps).executionEngine("local").build()) {
            // the imports of jshell's DEFAULT startup, evaluated silently
            for (String pkg : List.of("java.io", "java.math", "java.net", "java.nio.file", "java.util",
                    "java.util.concurrent", "java.util.function", "java.util.prefs", "java.util.regex", "java.util.stream")) {
                js.eval("import " + pkg + ".*;");
            }
            SourceCodeAnalysis sca = js.sourceCodeAnalysis();
            // Like interactive jshell: read line by line, evaluate as soon as a snippet is complete.
            List<String> snippets = new ArrayList<>();
            String buffer = "";
            for (String line : source.split("\n", -1)) {
                buffer += line + "\n";
                while (!buffer.isBlank()) {
                    SourceCodeAnalysis.CompletionInfo ci = sca.analyzeCompletion(buffer);
                    if (ci.completeness() == SourceCodeAnalysis.Completeness.EMPTY) {
                        buffer = "";
                    } else if (ci.completeness().isComplete()) {
                        snippets.add(ci.source());
                        buffer = ci.remaining();
                    } else {
                        break; // needs more lines
                    }
                }
            }
            if (!buffer.isBlank()) {
                transcript.append("|  Error: incomplete input at end of file\n");
                failures++;
            }
            for (String snippet : snippets) {
                String trimmed = stripComments(snippet).strip();
                if (trimmed.isEmpty()) continue;
                transcript.append(prompt(trimmed));
                programOut.reset();
                // the local execution engine runs snippets in this JVM, so capture System.out/err
                PrintStream savedOut = System.out;
                PrintStream savedErr = System.err;
                List<SnippetEvent> events;
                System.setOut(ps);
                System.setErr(ps);
                try {
                    events = js.eval(snippet);
                } finally {
                    System.setOut(savedOut);
                    System.setErr(savedErr);
                }
                for (SnippetEvent ev : events) {
                    ps.flush();
                    transcript.append(programOut.toString(StandardCharsets.UTF_8));
                    programOut.reset();
                    if (ev.causeSnippet() != null) continue;
                    Snippet s = ev.snippet();
                    if (ev.status() == Snippet.Status.REJECTED) {
                        failures++;
                        js.diagnostics(s).forEach(d -> transcript.append("|  Error:\n|  ")
                                .append(d.getMessage(Locale.ENGLISH).replace("\n", "\n|  ")).append('\n'));
                    } else if (ev.exception() != null) {
                        failures++;
                        // user exceptions arrive wrapped in EvalException; show the real class like jshell does
                        String name = ev.exception() instanceof jdk.jshell.EvalException ee
                                ? ee.getExceptionClassName() : ev.exception().getClass().getName();
                        transcript.append("|  Exception ").append(name);
                        if (ev.exception().getMessage() != null) transcript.append(": ").append(ev.exception().getMessage());
                        transcript.append('\n');
                    } else if (s instanceof VarSnippet v && ev.value() != null) {
                        transcript.append(v.name()).append(" ==> ").append(ev.value()).append('\n');
                    } else if (s instanceof ExpressionSnippet e && ev.value() != null) {
                        transcript.append(e.name()).append(" ==> ").append(ev.value()).append('\n');
                    } else if (s.kind() == Snippet.Kind.METHOD) {
                        transcript.append("|  created method ").append(((jdk.jshell.MethodSnippet) s).name()).append("()\n");
                    } else if (s.kind() == Snippet.Kind.TYPE_DECL) {
                        transcript.append("|  created ").append(((jdk.jshell.TypeDeclSnippet) s).name()).append('\n');
                    }
                }
            }
        }
        Files.writeString(outFile, transcript.toString());
        String rel = ROOT.relativize(file).toString();
        if (failures > 0 && !expectError) {
            System.out.println(rel + ": error: jshell reported " + failures + " problem(s)\n" + indent(transcript.toString()));
            errors++;
        } else if (failures == 0 && expectError) {
            System.out.println(rel + ": error: marked @expect-error but all snippets succeeded");
            errors++;
        }
    }

    static String prompt(String snippet) {
        String[] lines = snippet.split("\n");
        StringBuilder sb = new StringBuilder("jshell> ").append(lines[0]).append('\n');
        for (int i = 1; i < lines.length; i++) sb.append("   ...> ").append(lines[i]).append('\n');
        return sb.toString();
    }

    /** Removes whole-line // comments (used for markers and explanations in .jsh files). */
    static String stripComments(String snippet) {
        StringBuilder sb = new StringBuilder();
        for (String line : snippet.split("\n")) {
            if (!line.strip().startsWith("//")) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- screenshots

    /**
     * Screenshots of the JavaFX programs of a lecture, listed in code/NN-name/screenshots.txt (format:
     * see FxShots.java). Only stale shots are taken again. JavaFX comes from the lecture's Gradle project
     * (task javafxModules copies the jars to build/javafx) or from $PATH_TO_FX (lib folder of an SDK).
     */
    static void takeScreenshots(String lecture) throws Exception {
        Path src = CODE.resolve(lecture);
        Path spec = src.resolve("screenshots.txt");
        if (!Files.exists(spec)) return;
        Path outDir = ROOT.resolve("images").resolve(lecture).resolve("screenshots");
        Path shaFile = outDir.resolve("screenshots.sha");
        Map<String, String> recorded = new LinkedHashMap<>();
        if (Files.exists(shaFile) && !CLEAN) {
            for (String line : Files.readAllLines(shaFile)) {
                String[] kv = line.split(" ", 2);
                if (kv.length == 2) recorded.put(kv[0], kv[1]);
            }
        }
        // sources by class name: this folder and fx/
        Map<String, Path> sources = new TreeMap<>();
        for (Path f : listFiles(src, ".java")) sources.put(baseName(f), f);
        for (Path f : listFiles(src.resolve("fx"), ".java")) sources.put(baseName(f), f);
        Map<String, String> wanted = new LinkedHashMap<>();   // shot name -> hash
        List<String> stale = new ArrayList<>();
        for (String line : Files.readAllLines(spec)) {
            line = line.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] words = line.split("\\s+");
            Path main = sources.get(words[1]);
            if (main == null) {
                System.out.println(ROOT.relativize(spec) + ": error: no class " + words[1] + " for shot " + words[0]);
                errors++;
                continue;
            }
            String hash = shotHash(line, main, sources, src);
            wanted.put(words[0], hash);
            if (!hash.equals(recorded.get(words[0])) || !Files.exists(outDir.resolve(words[0] + ".png"))) stale.add(words[0]);
        }
        if (stale.isEmpty()) {
            System.out.println("BuildCode: screenshots of " + lecture + " are up to date");
            return;
        }
        System.out.println("BuildCode: " + stale.size() + " screenshot(s) of " + lecture + " to take");

        List<Path> jars = javafxJars(src);
        if (jars.isEmpty()) {
            System.out.println(ROOT.relativize(spec) + ": " + (STRICT ? "error" : "warning")
                    + ": cannot take screenshots: no JavaFX. Run gradlew javafxModules in code/" + lecture
                    + " or set PATH_TO_FX to the lib folder of a JavaFX SDK");
            if (STRICT) errors++; else warnings++;
            return;
        }
        String modulePath = jars.get(0).getParent().toString();
        List<String> modules = new ArrayList<>();
        for (Path jar : jars) {
            Matcher m = Pattern.compile("javafx-(\\w+?)-.*\\.jar").matcher(jar.getFileName().toString());
            if (m.matches() && !m.group(1).equals("base") && !m.group(1).equals("graphics")) modules.add("javafx." + m.group(1));
        }
        String addModules = String.join(",", modules);

        // compile this folder, fx/ and FxShots together (this also checks the JavaFX code)
        Path classes = BUILD.resolve("fxclasses").resolve(lecture);
        deleteTree(classes);
        Files.createDirectories(classes);
        List<Path> files = new ArrayList<>(sourceFiles(src));
        files.addAll(listFiles(src.resolve("fx"), ".java"));
        files.add(TOOLS.resolve("FxShots.java"));
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        boolean ok;
        try (StandardJavaFileManager fm = javac.getStandardFileManager(diags, Locale.ENGLISH, StandardCharsets.UTF_8)) {
            ok = javac.getTask(null, fm, diags, List.of("--release", String.valueOf(RELEASE), "-Xlint:all", "-g",
                    "-encoding", "UTF-8", "--module-path", modulePath, "--add-modules", addModules,
                    "-d", classes.toString()), null, fm.getJavaFileObjectsFromPaths(files)).call();
        }
        for (Diagnostic<? extends JavaFileObject> d : diags.getDiagnostics()) {
            if (d.getKind() == Diagnostic.Kind.NOTE || d.getKind() == Diagnostic.Kind.OTHER) continue;
            String where = d.getSource() == null ? lecture
                    : ROOT.relativize(Path.of(d.getSource().toUri())) + ":" + d.getLineNumber();
            boolean error = d.getKind() == Diagnostic.Kind.ERROR;
            System.out.println(where + ": " + (error ? "error" : "warning") + ": " + d.getMessage(Locale.ENGLISH));
            if (error) errors++; else warnings++;
        }
        if (!ok) return;
        for (String resources : List.of("images", "media")) {
            Path from = src.resolve("fx").resolve(resources);
            if (Files.isDirectory(from)) copyTree(from, classes.resolve(resources));
        }

        List<String> cmd = new ArrayList<>(List.of(
                ProcessHandle.current().info().command().orElse("java"),
                "-Dprism.order=sw", "--enable-native-access=javafx.graphics", "-Dfile.encoding=UTF-8",
                "-Dstdout.encoding=UTF-8", "-Duser.language=en", "-Duser.country=US",
                "--module-path", modulePath, "--add-modules", addModules,
                "-cp", classes.toString(), "FxShots", spec.toString(), outDir.toString()));
        cmd.addAll(stale);
        Files.createDirectories(outDir);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        byte[] bytes;
        try (var in = p.getInputStream()) {
            bytes = in.readAllBytes();
        }
        p.waitFor(1, TimeUnit.MINUTES);
        String log = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n");
        List<String> taken = new ArrayList<>();
        int shotErrors = 0;
        for (String line : log.split("\n")) {
            if (line.startsWith("shot ")) taken.add(line.substring(5).strip());
            else if (line.contains(": error:")) {
                System.out.println(ROOT.relativize(spec) + ": error: " + line);
                shotErrors++;
            }
        }
        if (shotErrors == 0 && taken.size() < stale.size()) {
            System.out.println(ROOT.relativize(spec) + ": error: FxShots failed\n" + indent(log));
            shotErrors++;
        }
        errors += shotErrors;
        // record what is in order now: the up-to-date shots and the ones just taken
        StringBuilder sha = new StringBuilder();
        for (Map.Entry<String, String> e : wanted.entrySet()) {
            if (!stale.contains(e.getKey()) || taken.contains(e.getKey())) {
                sha.append(e.getKey()).append(' ').append(e.getValue()).append('\n');
            }
        }
        Files.writeString(shaFile, sha.toString());
        System.out.println("BuildCode: took " + taken.size() + " screenshot(s) into " + ROOT.relativize(outDir));
    }

    static String baseName(Path f) {
        return f.getFileName().toString().replaceFirst("\\.java$", "");
    }

    /** JavaFX jars: from the lecture's Gradle build (made on demand) or from $PATH_TO_FX. */
    static List<Path> javafxJars(Path src) throws Exception {
        Path dir = src.resolve("build").resolve("javafx");
        if (jarsIn(dir).isEmpty()) {
            boolean windows = System.getProperty("os.name").startsWith("Windows");
            Path gradlew = src.resolve(windows ? "gradlew.bat" : "gradlew");
            if (Files.exists(gradlew)) {
                System.out.println("BuildCode: gradlew javafxModules in " + ROOT.relativize(src));
                // no daemon: on Windows it inherits our output handle and keeps it open, and Quarto then
                // waits for the end of our output forever
                Path out = Files.createTempFile("gradlew", ".log");
                ProcessBuilder pb = new ProcessBuilder(gradlew.toString(), "javafxModules", "-q", "--no-daemon")
                        .directory(src.toFile()).redirectErrorStream(true).redirectOutput(out.toFile());
                // Gradle on the JDK of this build (tool cache or CI), not on whatever JAVA_HOME or PATH
                // names: a computer set up with bootstrap.ps1 alone may have no other JDK
                pb.environment().put("JAVA_HOME", System.getProperty("java.home"));
                Process p = pb.start();
                if (p.waitFor() != 0) System.out.println(indent(Files.readString(out, StandardCharsets.UTF_8)));
                Files.deleteIfExists(out);
            }
        }
        List<Path> jars = jarsIn(dir);
        String sdk = System.getenv("PATH_TO_FX");
        return jars.isEmpty() && sdk != null ? jarsIn(Path.of(sdk)) : jars;
    }

    static List<Path> jarsIn(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(f -> f.getFileName().toString().matches("javafx-.*\\.jar")).sorted().toList();
        }
    }

    /**
     * Hash of a screenshot: its line in screenshots.txt, the program, every class of the lecture it
     * uses (directly or through other classes), the images and media in fx/, and the engine.
     */
    static String shotHash(String line, Path main, Map<String, Path> sources, Path src) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(line.getBytes(StandardCharsets.UTF_8));
        Map<String, Path> used = new TreeMap<>();
        List<Path> todo = new ArrayList<>(List.of(main));
        used.put(baseName(main), main);
        while (!todo.isEmpty()) {
            String text = Files.readString(todo.remove(todo.size() - 1));
            for (Map.Entry<String, Path> e : sources.entrySet()) {
                if (!used.containsKey(e.getKey()) && Pattern.compile("\\b" + e.getKey() + "\\b").matcher(text).find()) {
                    used.put(e.getKey(), e.getValue());
                    todo.add(e.getValue());
                }
            }
        }
        for (Map.Entry<String, Path> e : used.entrySet()) addToHash(md, e.getKey(), e.getValue());
        for (String resources : List.of("images", "media")) {
            Path dir = src.resolve("fx").resolve(resources);
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> s = Files.walk(dir)) {
                for (Path f : s.filter(Files::isRegularFile).sorted().toList()) {
                    md.update(dir.relativize(f).toString().getBytes(StandardCharsets.UTF_8));
                    md.update(Files.readAllBytes(f));
                }
            }
        }
        addToHash(md, "FxShots", TOOLS.resolve("FxShots.java"));
        return java.util.HexFormat.of().formatHex(md.digest());
    }

    static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path f : s.toList()) {
                Path target = to.resolve(from.relativize(f).toString());
                if (Files.isDirectory(f)) Files.createDirectories(target);
                else Files.copy(f, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    // ---------------------------------------------------------------- course-wide checks

    /**
     * Writes course.code-workspace: one VS Code workspace folder (= one Java project) per lecture,
     * so that lectures may reuse class names (Circle in lecture 08 and in lecture 09).
     * broken/ and warnings/ are source folders of their own: their files are in the default
     * package, as checkBroken compiles them, so VS Code shows their compiler messages.
     */
    static void writeWorkspace() throws IOException {
        writeWorkspace(ROOT.resolve("course.code-workspace"), allLectures(), false);
    }

    /** The course's workspace has the slides folder as well; the students' one only the code. */
    static void writeWorkspace(Path file, List<String> lectures, boolean student) throws IOException {
        List<String> folders = new ArrayList<>();
        if (!student) folders.add("    { \"name\": \"slides\", \"path\": \".\" }");
        for (String lecture : lectures) {
            folders.add("    { \"name\": \"" + lecture + "\", \"path\": \"code/" + lecture + "\" }");
        }
        String json = """
            {
              // Generated by BuildCode.java: open this file in VS Code (File > Open Workspace from File).
              // Each lecture's code folder is its own Java project.
              "folders": [
            %s
              ],
              "settings": {
                "java.project.sourcePaths": [".", "broken", "warnings"],
                "files.exclude": { %s"bin": true },
                "files.associations": { "*.jsh": "java" }
              },
              "launch": {
                "version": "0.2.0",
                "configurations": [
                  { "type": "java", "name": "Debug current file", "request": "launch",
                    "mainClass": "${file}", "console": "integratedTerminal" }
                ]
              },
              "extensions": { "recommendations": ["vscjava.vscode-java-pack"%s] }
            }
            """.formatted(String.join(",\n", folders),
                    student ? "" : "\"_build\": true, \"_site\": true, \".quarto\": true, \"code\": true, ",
                    student ? "" : ", \"quarto.quarto\"");
        if (!Files.exists(file) || !Files.readString(file).equals(json)) Files.writeString(file, json);
    }

    /**
     * Copies the git-tracked files of the lectures' code folders to out/code/ (never build output
     * or local files), with a workspace and a .gitignore for the students.
     */
    static void exportCode(Path out, List<String> lectures) throws Exception {
        for (String lecture : lectures) {
            Process p = new ProcessBuilder("git", "ls-files", "-z", "code/" + lecture)
                    .directory(ROOT.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            String files = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() != 0) {
                System.err.println("git ls-files failed for code/" + lecture);
                System.exit(1);
            }
            for (String f : files.split("\0")) {
                if (f.isEmpty()) continue;
                Path target = out.resolve(f);
                Files.createDirectories(target.getParent());
                Files.copy(ROOT.resolve(f), target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
        writeWorkspace(out.resolve("course.code-workspace"), lectures, true);
        Files.writeString(out.resolve(".gitignore"), """
            # build output of VS Code and Gradle
            bin/
            build/
            .gradle/
            *.class
            """);
        System.out.printf("BuildCode: exported %d lecture(s) to %s: %s%n", lectures.size(), out, String.join(" ", lectures));
    }

    // ---------------------------------------------------------------- helpers

    static String indent(String s) {
        return s.lines().map(l -> "    " + l).reduce("", (a, b) -> a + b + "\n");
    }

    static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) Files.delete(p);
        }
    }
}
