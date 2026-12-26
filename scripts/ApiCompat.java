import japicmp.cmp.JApiCmpArchive;
import japicmp.cmp.JarArchiveComparator;
import japicmp.cmp.JarArchiveComparatorOptions;
import japicmp.config.Options;
import japicmp.filter.ClassFilter;
import japicmp.model.AccessModifier;
import japicmp.model.JApiBehavior;
import japicmp.model.JApiClass;
import japicmp.model.JApiCompatibility;
import japicmp.model.JApiCompatibilityChange;
import japicmp.model.JApiField;
import japicmp.model.JApiParameter;
import japicmp.output.OutputFilter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The binary-compatibility check (#1315): each published module's jar against the same module's jar of the last
 * release on Maven Central, with japicmp. Fails on a change that breaks binary compatibility unless {@code
 * api-changes.txt} lists it, with a reason.
 *
 * <pre>
 * java -cp &lt;japicmp and its dependencies&gt; scripts/ApiCompat.java
 *     --baseline &lt;version&gt; --allowed &lt;api-changes.txt&gt;
 *     [--module &lt;name&gt; --old &lt;jar&gt; --new &lt;jar&gt;
 *      --old-classpath &lt;path&gt; --new-classpath &lt;path&gt;]...
 *     [--new-module &lt;name&gt;]... [--removed-module &lt;name&gt;]...
 * </pre>
 *
 * A module's classpaths (the platform's path separator between entries) are what its classes refer to, at each version.
 * {@code --new-module} names a module the baseline release didn't have, which has nothing to compare; {@code
 * --removed-module} one it had that this build doesn't publish, a change named by the module ({@code fornax-x}). Only
 * public and protected members of public and protected classes are API, and not {@code *.internal} packages, which
 * say they are not API (internal plumbing between Fornax4j's own modules).
 *
 * <p>Each change is named by the element it changes: a class ({@code org.fornax4j.x.Foo}, nested {@code Foo$Bar}), a
 * method ({@code org.fornax4j.x.Foo#bar(java.lang.String,int)}), a constructor ({@code org.fornax4j.x.Foo#<init>(int)})
 * or a field ({@code org.fornax4j.x.Foo#BAR}); a change to a class's superclass or interfaces is the class's.
 *
 * <p>{@code api-changes.txt}: a line starting with {@code #} is a comment; a line {@code baseline <version>} names the
 * release its entries break against; each other line is an element, as above, then its reason. An entry allows every
 * change to its element. When the file's baseline isn't the check's, its entries are ignored, and the check says so:
 * once a release has published those changes, they are no longer changes against the baseline. An entry that matches
 * no change fails, so a mistyped one is caught.
 *
 * <p>Exits 0 when every change is listed, 1 when one isn't or an entry matches none, 2 for a mistake in the arguments
 * or the file.
 */
public class ApiCompat {
    /** A change that breaks binary compatibility: the element it changes, and how. */
    record Change(String module, String element, String type) {}

    /** A module to compare. */
    record Module(String name, File oldJar, File newJar, List<String> oldClasspath, List<String> newClasspath) {}

    public static void main(String[] args) throws IOException {
        String baseline = null;
        Path allowedFile = null;
        List<Module> modules = new ArrayList<>();
        List<String> newModules = new ArrayList<>();
        List<String> removedModules = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--baseline" -> baseline = value(args, ++i);
                case "--allowed" -> allowedFile = Path.of(value(args, ++i));
                case "--new-module" -> newModules.add(value(args, ++i));
                case "--removed-module" -> removedModules.add(value(args, ++i));
                case "--module" -> {
                    String name = value(args, ++i);
                    Map<String, String> m = new LinkedHashMap<>();
                    for (String key : List.of("--old", "--new", "--old-classpath", "--new-classpath")) {
                        if (!key.equals(value(args, ++i))) usage("--module " + name + " takes " + key + " next");
                        m.put(key, value(args, ++i));
                    }
                    modules.add(new Module(name, new File(m.get("--old")), new File(m.get("--new")),
                            path(m.get("--old-classpath")), path(m.get("--new-classpath"))));
                }
                default -> usage("unknown argument " + args[i]);
            }
        }
        if (baseline == null || allowedFile == null) usage("--baseline and --allowed are required");
        for (Module m : modules)
            for (File f : List.of(m.oldJar(), m.newJar()))
                if (!f.isFile()) usage("no " + f + " (" + m.name() + ")");

        System.out.println("Binary compatibility against Fornax4j " + baseline + " on Maven Central, each published "
                + "module's API (public and protected, not *.internal)");
        Allowed allowed = Allowed.read(allowedFile, baseline);

        List<Change> changes = new ArrayList<>();
        for (Module m : modules) changes.addAll(compare(m));
        for (String n : removedModules) changes.add(new Change(n, n, "MODULE_REMOVED"));
        Set<String> used = new LinkedHashSet<>();
        List<Change> unlisted = new ArrayList<>();
        Map<String, List<Change>> byModule = changes.stream()
                .collect(Collectors.groupingBy(Change::module, TreeMap::new, Collectors.toList()));
        List<String> names = new ArrayList<>(modules.stream().map(Module::name).toList());
        names.addAll(removedModules);
        for (String name : names) {
            List<Change> found = byModule.getOrDefault(name, List.of());
            if (found.isEmpty()) {
                System.out.println(name + ": no changes that break binary compatibility");
                continue;
            }
            System.out.println(name + ": " + found.size() + " change" + (found.size() == 1 ? "" : "s")
                    + " that break" + (found.size() == 1 ? "s" : "") + " binary compatibility");
            for (Change c : found) {
                String reason = allowed.entries().get(c.element());
                if (reason != null) {
                    used.add(c.element());
                    System.out.println("  allowed  " + c.element() + "  " + c.type()
                            + "  (api-changes.txt: " + reason + ")");
                } else {
                    unlisted.add(c);
                    System.out.println("  BREAKS   " + c.element() + "  " + c.type());
                }
            }
        }
        for (String n : newModules) System.out.println(n + ": not in " + baseline + ", nothing to compare");

        List<String> unused = allowed.entries().keySet().stream().filter(e -> !used.contains(e)).toList();
        boolean actions = "true".equals(System.getenv("GITHUB_ACTIONS"));
        for (Change c : unlisted)
            if (actions) System.out.println("::error title=Binary-incompatible change::" + c.module() + ": " + c.element()
                    + " " + c.type() + ", not listed in api-changes.txt");
        for (String e : unused) {
            System.out.println("api-changes.txt lists " + e + ", which no change matches: correct it, or take it out");
            if (actions)
                System.out.println("::error title=api-changes.txt::" + e + " matches no change against " + baseline);
        }
        if (!unlisted.isEmpty()) {
            System.out.println(unlisted.size() + " change" + (unlisted.size() == 1 ? "" : "s") + " that break"
                    + (unlisted.size() == 1 ? "s" : "") + " binary compatibility with " + baseline + ". Keep the old "
                    + "element (deprecate it, and have it call the new one), or list it in api-changes.txt with the reason "
                    + "(CONTRIBUTING.md, \"Binary compatibility\")");
        }
        if (!unlisted.isEmpty() || !unused.isEmpty()) System.exit(1);
        System.out.println("Binary compatibility with " + baseline + ": "
                + (changes.isEmpty() ? "no changes" : "every change is listed in api-changes.txt"));
    }

    /** The changes in {@code m} that break binary compatibility, by element. */
    static List<Change> compare(Module m) {
        var options = new JarArchiveComparatorOptions();
        options.setAccessModifier(AccessModifier.PROTECTED);
        options.setIncludeSynthetic(false);
        options.setClassPathMode(JarArchiveComparatorOptions.ClassPathMode.TWO_SEPARATE_CLASSPATHS);
        options.setOldClassPath(m.oldClasspath());
        options.setNewClassPath(m.newClasspath());
        options.getFilters().getExcludes().add((ClassFilter) c -> internal(c.getPackageName()));
        List<JApiClass> classes = new JarArchiveComparator(options).compare(
                new JApiCmpArchive(m.oldJar(), "old"), new JApiCmpArchive(m.newJar(), "new"));
        // The comparison takes in every class and member; the API is what's public or protected in either version (a
        // package-private constructor's removal breaks nobody), as japicmp's own report decides it
        var output = Options.newDefault();
        output.setAccessModifier(AccessModifier.PROTECTED);
        output.setIncludeSynthetic(false);
        new OutputFilter(output).filter(classes);
        List<Change> changes = new ArrayList<>();
        for (JApiClass c : classes) {
            String cls = c.getFullyQualifiedName();
            int before = changes.size();
            add(changes, m.name(), cls, c);
            add(changes, m.name(), cls, c.getSuperclass());
            c.getInterfaces().forEach(i -> add(changes, m.name(), cls, i));
            c.getConstructors().forEach(k -> add(changes, m.name(), cls + "#<init>" + parameters(k), k));
            c.getMethods().forEach(k -> add(changes, m.name(), cls + "#" + k.getName() + parameters(k), k));
            for (JApiField f : c.getFields()) add(changes, m.name(), cls + "#" + f.getName(), f);
            // a class japicmp calls incompatible for a reason none of the above carries is still named
            if (changes.size() == before && !c.isBinaryCompatible())
                changes.add(new Change(m.name(), cls, "CLASS_INCOMPATIBLE"));
        }
        return changes;
    }

    static void add(List<Change> changes, String module, String element, JApiCompatibility e) {
        for (JApiCompatibilityChange c : e.getCompatibilityChanges())
            if (!c.isBinaryCompatible()) {
                Change change = new Change(module, element, c.getType().name());
                if (!changes.contains(change)) changes.add(change);
            }
    }

    static String parameters(JApiBehavior b) {
        return b.getParameters().stream().map(JApiParameter::getType).collect(Collectors.joining(",", "(", ")"));
    }

    /** Whether {@code pkg} is, or is in, a package named internal: not API. */
    static boolean internal(String pkg) {
        return pkg != null && Arrays.asList(pkg.split("\\.")).contains("internal");
    }

    /** api-changes.txt: its entries for {@code baseline}, element to reason. */
    record Allowed(Map<String, String> entries) {
        static Allowed read(Path file, String baseline) throws IOException {
            if (!Files.isRegularFile(file)) usage("no " + file);
            String fileBaseline = null;
            Map<String, String> entries = new LinkedHashMap<>();
            int n = 0;
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                n++;
                String line = raw.strip();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\\s+", 2);
                if (parts[0].equals("baseline")) {
                    if (fileBaseline != null || parts.length < 2) usage(file + ":" + n + ": one baseline <version> line");
                    fileBaseline = parts[1];
                } else if (parts.length < 2) {
                    usage(file + ":" + n + ": " + parts[0] + " has no reason: write it after the element");
                } else if (entries.put(parts[0], parts[1]) != null) {
                    usage(file + ":" + n + ": " + parts[0] + " is listed twice");
                }
            }
            if (!entries.isEmpty() && fileBaseline == null) usage(file + ": entries but no baseline <version> line");
            if (!entries.isEmpty() && !fileBaseline.equals(baseline)) {
                System.out.println(file.getFileName() + " lists " + entries.size() + " change"
                        + (entries.size() == 1 ? "" : "s")
                        + " against " + fileBaseline + ", not the baseline " + baseline + ": ignored. Once a release has"
                        + " published them, take them out of the file.");
                return new Allowed(Map.of());
            }
            return new Allowed(entries);
        }
    }

    static List<String> path(String s) {
        return s.isEmpty() ? List.of() : List.of(s.split(File.pathSeparator));
    }

    static String value(String[] args, int i) {
        if (i >= args.length) usage(args[i - 1] + " needs a value");
        return args[i];
    }

    static void usage(String problem) {
        System.err.println("ApiCompat: " + problem);
        System.err.println("usage: java -cp <japicmp> scripts/ApiCompat.java --baseline <version> --allowed <file> "
                + "[--module <name> --old <jar> --new <jar> --old-classpath <path> --new-classpath <path>]... "
                + "[--new-module <name>]... [--removed-module <name>]...");
        System.exit(2);
    }
}
