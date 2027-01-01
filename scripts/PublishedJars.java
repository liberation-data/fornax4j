import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Fails when a jar or distribution the build publishes holds something only the tests may have (#1261): the
 * {@code META-INF/services} file that declares a stand-in for the account's home
 * ({@code org.fornax4j.api.internal.AccountHome$Source}), or any class a test's {@code META-INF/services} file names
 * (every {@code <module>/src/test/resources/META-INF/services/*} under the repository), with its nested classes. A
 * jar with either would let the tests' stand-in decide where every app's shared server is.
 *
 * <pre>
 * java scripts/PublishedJars.java --root &lt;repository&gt; &lt;jar, zip or folder&gt;...
 * </pre>
 *
 * A folder is searched for jars and zips; a jar inside a zip (a distribution's lib/) is read too. Exits 0 when none
 * holds any, 1 naming each that does, 2 for a mistake in the arguments or an archive it can't read.
 */
public class PublishedJars {
    /** The services file only the tests declare. */
    static final String SOURCE_SERVICE = "META-INF/services/org.fornax4j.api.internal.AccountHome$Source";

    public static void main(String[] args) throws IOException {
        if (args.length < 3 || !args[0].equals("--root")) {
            System.err.println("usage: java scripts/PublishedJars.java --root <repository> <jar, zip or folder>...");
            System.exit(2);
        }
        Set<String> testClasses = testClasses(Path.of(args[1]));
        List<String> found = new ArrayList<>();
        int archives = 0;
        for (int i = 2; i < args.length; i++) {
            Path p = Path.of(args[i]);
            if (!Files.exists(p)) {
                System.err.println("PublishedJars: no " + p);
                System.exit(2);
            }
            List<Path> files;
            try (Stream<Path> s = Files.isDirectory(p) ? Files.walk(p) : Stream.of(p)) {
                files = s.filter(f -> Files.isRegularFile(f) && archive(f.toString())).sorted().toList();
            }
            for (Path f : files) {
                archives++;
                try (InputStream in = Files.newInputStream(f)) {
                    scan(f.toString(), in, testClasses, found);
                } catch (IOException e) {
                    System.err.println("PublishedJars: can't read " + f + ": " + e.getMessage());
                    System.exit(2);
                }
            }
        }
        for (String f : found) System.out.println(f);
        if (!found.isEmpty()) {
            System.out.println(found.size() + " test-only entr" + (found.size() == 1 ? "y" : "ies") + " in what the build "
                    + "publishes: a test's provider or its services file is in main sources or resources, or a jar task "
                    + "takes the test output");
            System.exit(1);
        }
        System.out.println("PublishedJars: " + archives + " archives, none with a test-only entry");
    }

    static boolean archive(String name) { return name.endsWith(".jar") || name.endsWith(".zip"); }

    /** The top-level classes named by every test's services file under {@code root}, as entry names ({@code a/b/C}). */
    static Set<String> testClasses(Path root) throws IOException {
        Set<String> classes = new TreeSet<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path m : modules.filter(Files::isDirectory).toList()) {
                Path services = m.resolve("src/test/resources/META-INF/services");
                if (!Files.isDirectory(services)) continue;
                try (Stream<Path> files = Files.list(services)) {
                    for (Path f : files.filter(Files::isRegularFile).toList())
                        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                            String c = line.replaceAll("#.*", "").strip();
                            if (c.isEmpty()) continue;
                            int nested = c.indexOf('$');   // a nested provider: its outer class, and all in it
                            classes.add((nested < 0 ? c : c.substring(0, nested)).replace('.', '/'));
                        }
                }
            }
        }
        return classes;
    }

    /** Adds to {@code found} each test-only entry of the archive {@code name}, read from {@code in}, nested ones too. */
    static void scan(String name, InputStream in, Set<String> testClasses, List<String> found) throws IOException {
        var zip = new ZipInputStream(in);
        for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
            String entry = e.getName();
            if (entry.equals(SOURCE_SERVICE)) found.add(name + ": " + entry + ", the tests' account-home services file");
            if (entry.endsWith(".class")) {
                String cls = entry.substring(0, entry.length() - ".class".length());
                int nested = cls.indexOf('$');
                if (testClasses.contains(nested < 0 ? cls : cls.substring(0, nested)))
                    found.add(name + ": " + entry + ", a test's provider class");
            }
            if (!e.isDirectory() && archive(entry)) scan(name + "!" + entry, zip, testClasses, found);
        }
    }
}
