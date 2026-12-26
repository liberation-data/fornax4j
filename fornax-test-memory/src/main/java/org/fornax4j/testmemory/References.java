package org.fornax4j.testmemory;

import org.fornax4j.testmemory.Catalogue.File;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.annotation.Annotation;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The strings and Hugging Face files a test's code references, read from its class files with the JDK's class-file API,
 * so that a test says which models it loads by the code that loads them, with no list to keep beside it.
 *
 * <p>From a test method, and from its class's setup (static and instance initialisers, {@code @BeforeAll},
 * {@code @BeforeEach}, {@code @AfterEach}, {@code @AfterAll}, and a parameterized test's {@code @MethodSource}), it
 * follows the calls into its own class, the classes nested in it, and its superclasses compiled beside it, as a call
 * on the test's own instance would dispatch, and their lambdas. It collects:
 * <ul>
 *   <li>every string constant, and the constant parts of a string concatenation;
 *   <li>for an enum constant read ({@code LlamaModel.Weights.QWEN3_4B}), the strings its fields hold: the repo and files
 *       of a {@code Weights} constant;
 *   <li>Hub files: a string that names a model file ({@code .gguf}, {@code .safetensors}, ...) paired with the repo
 *       ({@code org/name}) last named before it in the same method or enum constant, as
 *       {@code HfCache.find("org/name", "file.gguf")} names them.
 * </ul>
 * It doesn't follow calls into other classes: a helper that dispatches on a model's name, as the contract tests'
 * {@code Sides} does, would bring every model it knows in. A model loaded only there isn't seen, so the test's need is
 * unknown, and it runs.
 */
final class References {
    /** What a test references: strings (a catalogue set's names among them), and Hub files. */
    record Found(Set<String> strings, Set<File> files) {}

    private static final Pattern REPO = Pattern.compile("[A-Za-z0-9][\\w.-]*/[\\w.-]+");
    private static final List<String> MODEL_FILES = List.of(".gguf", ".safetensors", ".bin", ".onnx", ".onnx_data", ".pt",
            ".pth", ".ckpt");
    private static final List<String> LIFECYCLE = List.of("org.junit.jupiter.api.BeforeAll", "org.junit.jupiter.api.BeforeEach",
            "org.junit.jupiter.api.AfterEach", "org.junit.jupiter.api.AfterAll");
    private static final String METHOD_SOURCE = "org.junit.jupiter.params.provider.MethodSource";

    private final ClassLoader loader;
    private final Map<String, Optional<ClassModel>> parsed = new HashMap<>();

    /** Reads the class files, and the enum constants they read, through {@code loader}: the tests'. */
    References(ClassLoader loader) { this.loader = loader; }

    /** Whether {@code s} names a model file, by its extension. */
    static boolean isModelFile(String s) {
        String l = s.toLowerCase(Locale.ROOT);
        return MODEL_FILES.stream().anyMatch(l::endsWith) && !l.contains(" ");
    }

    /** Whether {@code s} could be a Hub repo, {@code org/name}, rather than a file. */
    static boolean isRepo(String s) { return REPO.matcher(s).matches() && !isModelFile(s); }

    /** The Hub files in a sequence of strings: each model file with the repo named last before it. */
    static List<File> files(List<String> sequence) {
        List<File> out = new ArrayList<>();
        String repo = null;
        for (String s : sequence) {
            if (isModelFile(s)) { if (repo != null) out.add(new File(repo, s)); }
            else if (isRepo(s)) repo = s;
        }
        return out;
    }

    /** What the setup of {@code testClass} (and of the classes it is nested in) references. */
    Found ofClass(Class<?> testClass) { return walk(testClass, classRoots(testClass)); }

    /** What {@code method}, run on an instance of {@code testClass}, references, its class's setup included. */
    Found ofMethod(Class<?> testClass, Method method) {
        List<Root> roots = classRoots(testClass);
        roots.add(Root.of(method));
        for (Method source : methodSources(testClass, method)) roots.add(Root.of(source));
        return walk(testClass, roots);
    }

    // ---- roots ----

    private record Root(String owner, String name, String descriptor) {
        static Root of(Method m) { return new Root(internal(m.getDeclaringClass()), m.getName(), References.descriptor(m)); }
    }

    /** The classes a test's code is followed into: its class and superclasses compiled beside it, and their enclosing classes. */
    static List<Class<?>> scope(Class<?> testClass) {
        URL here = location(testClass);
        List<Class<?>> out = new ArrayList<>();
        for (Class<?> c = testClass; c != null && Objects.equals(location(c), here); c = c.getSuperclass()) {
            for (Class<?> e = c; e != null; e = e.getEnclosingClass()) if (!out.contains(e)) out.add(e);
        }
        return out;
    }

    private static List<Root> classRoots(Class<?> testClass) {
        List<Root> roots = new ArrayList<>();
        for (Class<?> c : scope(testClass)) {
            roots.add(new Root(internal(c), "<clinit>", null));
            roots.add(new Root(internal(c), "<init>", null));
            for (Method m : c.getDeclaredMethods()) {
                if (LIFECYCLE.stream().anyMatch(a -> annotated(m, a))) roots.add(Root.of(m));
            }
        }
        return roots;
    }

    /** A parameterized test's {@code @MethodSource} factories in its class: by name, or the test's own name when none. */
    private static List<Method> methodSources(Class<?> testClass, Method method) {
        List<Method> out = new ArrayList<>();
        for (Annotation a : method.getAnnotations()) {
            if (!a.annotationType().getName().equals(METHOD_SOURCE)) continue;
            String[] names;
            try { names = (String[]) a.annotationType().getMethod("value").invoke(a); }
            catch (ReflectiveOperationException e) { continue; }
            if (names.length == 0) names = new String[] {method.getName()};
            for (String n : names) {
                for (Class<?> c : scope(testClass))
                    for (Method m : c.getDeclaredMethods()) if (m.getName().equals(n) && m.getParameterCount() == 0) out.add(m);
            }
        }
        return out;
    }

    private static boolean annotated(Method m, String annotation) {
        for (Annotation a : m.getAnnotations()) if (a.annotationType().getName().equals(annotation)) return true;
        return false;
    }

    // ---- the walk ----

    private Found walk(Class<?> testClass, List<Root> roots) {
        List<Class<?>> scope = scope(testClass);
        Set<String> tops = new HashSet<>();
        for (Class<?> c : scope) tops.add(top(internal(c)));
        Set<String> strings = new LinkedHashSet<>();
        Set<File> files = new LinkedHashSet<>();
        Set<String> visited = new HashSet<>();
        var walk = new Object() {
            void method(String owner, String name, String descriptor) {
                for (var target : implementations(testClass, scope, owner, name, descriptor)) {
                    String key = target.owner + "." + target.method.methodName() + target.method.methodType();
                    if (visited.add(key)) code(target.method);
                }
            }

            void code(MethodModel m) {
                List<String> sequence = new ArrayList<>();
                for (CodeElement e : m.code().map(c -> c.elementList()).orElse(List.of())) {
                    switch (e) {
                        case ConstantInstruction c when c.constantValue() instanceof String s -> sequence.add(s);
                        case FieldInstruction f when f.opcode() == Opcode.GETSTATIC -> {
                            // an enum constant gives its own strings, not those of every constant its class makes
                            String owner = f.owner().asInternalName();
                            boolean constant = f.typeSymbol().descriptorString().equals("L" + owner + ";")
                                    && enumConstant(owner, f.name().stringValue());
                            if (!constant && tops.contains(top(owner))) method(owner, "<clinit>", null);
                        }
                        case InvokeInstruction i when tops.contains(top(i.owner().asInternalName())) ->
                                method(i.owner().asInternalName(), i.name().stringValue(), i.typeSymbol().descriptorString());
                        case InvokeDynamicInstruction d -> {
                            for (var arg : d.bootstrapArgs()) {
                                if (arg instanceof String recipe) {
                                    for (String part : recipe.split("[\u0001\u0002]")) if (!part.isEmpty()) sequence.add(part);
                                } else if (arg instanceof DirectMethodHandleDesc h) {
                                    String owner = h.owner().descriptorString();
                                    owner = owner.substring(1, owner.length() - 1);
                                    if (tops.contains(top(owner))) method(owner, h.methodName(), h.lookupDescriptor());
                                }
                            }
                        }
                        default -> {}
                    }
                }
                strings.addAll(sequence);
                files.addAll(files(sequence));
            }

            /** The strings an enum constant's fields hold, in the order they are declared; whether it is one. */
            boolean enumConstant(String owner, String name) {
                try {
                    Class<?> c = Class.forName(owner.replace('/', '.'), false, loader);
                    if (!c.isEnum()) return false;
                    if (!visited.add(owner + "#" + name)) return true;
                    Field field = c.getDeclaredField(name);
                    field.setAccessible(true);
                    Object constant = field.get(null);
                    List<String> sequence = new ArrayList<>();
                    for (Field f : c.getDeclaredFields()) {
                        if (f.getType() != String.class || Modifier.isStatic(f.getModifiers())) continue;
                        f.setAccessible(true);
                        if (f.get(constant) instanceof String s) sequence.add(s);
                    }
                    strings.addAll(sequence);
                    files.addAll(files(sequence));
                    return true;
                } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
                    return false;   // not a constant this can read (a class that won't load or initialise): no strings
                }
            }
        };
        for (Root r : roots) walk.method(r.owner(), r.name(), r.descriptor());
        return new Found(strings, files);
    }

    private record Target(String owner, MethodModel method) {}

    /**
     * The code a call runs, as the JVM would pick it on the test's instance: the most derived declaration in the test
     * class's chain that overrides the owner's, else the owner's own (or its superclass's, for an inherited one).
     * Every declaration of the name when {@code descriptor} is null (constructors and initialisers).
     */
    private List<Target> implementations(Class<?> testClass, List<Class<?>> scope, String owner, String name, String descriptor) {
        List<String> candidates = new ArrayList<>();
        Class<?> ownerClass = scope.stream().filter(c -> internal(c).equals(owner)).findFirst().orElse(null);
        if (descriptor != null && ownerClass != null && !name.startsWith("<")) {
            for (Class<?> c = testClass; c != null && scope.contains(c); c = c.getSuperclass())
                if (ownerClass.isAssignableFrom(c)) candidates.add(internal(c));
        }
        candidates.add(owner);
        if (ownerClass != null && descriptor != null && !name.startsWith("<"))
            for (Class<?> c = ownerClass.getSuperclass(); c != null && scope.contains(c); c = c.getSuperclass()) candidates.add(internal(c));
        List<Target> out = new ArrayList<>();
        for (String c : candidates) {
            var model = parse(c);
            if (model.isEmpty()) continue;
            for (MethodModel m : model.get().methods()) {
                if (!m.methodName().stringValue().equals(name) || m.code().isEmpty()) continue;
                if (descriptor != null && !m.methodType().stringValue().equals(descriptor)) continue;
                out.add(new Target(c, m));
            }
            if (!out.isEmpty()) return out;
        }
        return out;
    }

    private Optional<ClassModel> parse(String internalName) {
        return parsed.computeIfAbsent(internalName, n -> {
            try (InputStream in = loader.getResourceAsStream(n + ".class")) {
                return in == null ? Optional.empty() : Optional.of(ClassFile.of().parse(in.readAllBytes()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    // ---- names ----

    static String internal(Class<?> c) { return c.getName().replace('.', '/'); }

    static String top(String internalName) {
        int d = internalName.indexOf('$');
        return d < 0 ? internalName : internalName.substring(0, d);
    }

    private static URL location(Class<?> c) {
        var source = c.getProtectionDomain().getCodeSource();
        return source == null ? null : source.getLocation();
    }

    static String descriptor(Method m) {
        return java.lang.invoke.MethodType.methodType(m.getReturnType(), m.getParameterTypes()).toMethodDescriptorString();
    }
}
