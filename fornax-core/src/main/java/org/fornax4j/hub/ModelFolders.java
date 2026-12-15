package org.fornax4j.hub;

import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Model folders outside the Hugging Face cache, searched after it: a machine that has run ComfyUI already has many of
 * Fornax's weights in {@code ComfyUI/models/}, and can use them where they are instead of downloading or copying tens of
 * gigabytes. Fornax only reads these folders; it never writes to them or deletes from them.
 *
 * <p>For a part whose file is {@code split_files/vae/flux2-vae.safetensors}, a folder {@code D} is searched for:
 * <ol>
 *   <li>{@code D/split_files/vae/flux2-vae.safetensors}, the file at its path in the repo;</li>
 *   <li>{@code D/vae/flux2-vae.safetensors}, the path without Comfy-Org's {@code split_files/} prefix;</li>
 *   <li>{@code D/<folder>/flux2-vae.safetensors} for the ComfyUI folders of the part's role ({@code vae/} for a VAE,
 *       {@code diffusion_models/}, {@code unet/} or {@code checkpoints/} for a diffusion model, ...), then the others.</li>
 * </ol>
 * A folder that has a {@code models/} directory (ComfyUI's own root) is searched there too.
 *
 * <p>Before those, {@code D/<org>/<repo>/<file>} and {@code D/<repo>/<file>}, which say whose file it is
 * (and before them {@code D/<file>}, when D is itself the {@code <repo>} folder). A projector
 * whose name doesn't say which model it is for ({@code mmproj-F16.gguf}, which several repos have) is looked for only
 * there: by its name alone, one model would get another's.
 */
public final class ModelFolders {
    /** The system property, then environment variable, that list model folders, separated by {@link File#pathSeparator}. */
    public static final String PROPERTY = "fornax.modelDirs", ENV = "FORNAX_MODEL_DIRS";
    /** Fornax Studio's earlier names for the same setting, still read. */
    static final String STUDIO_PROPERTY = "fornax.studio.modelDirs", STUDIO_ENV = "FORNAX_STUDIO_MODEL_DIRS";

    /** ComfyUI's folder names under models/, by the role a part has in a {@link ModelSet}. */
    private static final Map<String, List<String>> BY_ROLE = Map.ofEntries(
            Map.entry("diffusion_model", List.of("diffusion_models", "unet", "checkpoints")),
            Map.entry("dit", List.of("diffusion_models", "unet", "checkpoints")),
            Map.entry("model", List.of("diffusion_models", "checkpoints", "unet")),
            Map.entry("gguf", List.of("text_encoders", "clip", "LLM")),
            Map.entry("llm", List.of("text_encoders", "clip", "LLM")),
            Map.entry("lm", List.of("text_encoders", "LLM")),
            Map.entry("text_encoder", List.of("text_encoders", "clip")),
            Map.entry("mmproj", List.of("text_encoders", "clip", "clip_vision", "LLM")),
            Map.entry("vae", List.of("vae")),
            Map.entry("audio_vae", List.of("vae")),
            Map.entry("upscaler", List.of("latent_upscale_models", "upscale_models")),
            Map.entry("lora", List.of("loras")));
    private static final List<String> ALL_FOLDERS = List.of("diffusion_models", "unet", "checkpoints", "text_encoders", "clip",
            "clip_vision", "vae", "loras", "latent_upscale_models", "upscale_models", "LLM");
    /** The folders whose files are parts of a set ({@link #setFolder}): not checkpoints/ or LLM/, which hold whole models. */
    private static final List<String> PART_FOLDERS = ALL_FOLDERS.stream().filter(f -> !f.equals("checkpoints") && !f.equals("LLM")).toList();

    /**
     * The ComfyUI folder ({@code diffusion_models}, {@code vae}, {@code text_encoders}, ...) a file of a repo is in, at
     * any depth ({@code split/vae/x.safetensors}, Comfy-Org's {@code split_files/vae/...}): such a file is one part of a
     * model set, which ComfyUI loads beside the set's other parts, so not a model to run by reference (#889). Empty for
     * a file in no such folder, and in {@code checkpoints/} or {@code LLM/}, whose files are whole models (an all-in-one
     * checkpoint, a language model).
     */
    public static Optional<String> setFolder(String path) { return nearest(path, PART_FOLDERS); }

    /** The folder of {@code folders} nearest to the file that a path in a repo goes through, at any depth. */
    private static Optional<String> nearest(String path, List<String> folders) {
        String[] steps = path.split("/");
        for (int i = steps.length - 2; i >= 0; i--) if (folders.contains(steps[i])) return Optional.of(steps[i]);
        return Optional.empty();
    }

    /**
     * Refuses to download {@code files} of {@code repo} when one is a part of a ComfyUI model set ({@link #setFolder}),
     * before anything is downloaded: alone it can't run, and a diffusion model's file is tens of GB (#889).
     *
     * @throws IllegalArgumentException naming the first such file, why, and what runs such a model instead
     */
    public static void refuseSetParts(String repo, java.util.Collection<String> files) {
        Optional<String> why = setPartRefusal(repo, files);
        if (why.isPresent()) throw new IllegalArgumentException(why.get() + " Nothing was downloaded.");
    }

    /**
     * Why {@code files} of {@code repo} aren't downloaded, as {@link #refuseSetParts} says it but for its last sentence;
     * empty when none is a part of a ComfyUI model set. {@link FornaxHub#refuseSetParts} adds what to run instead.
     */
    static Optional<String> setPartRefusal(String repo, java.util.Collection<String> files) {
        for (String f : files) {
            Optional<String> folder = setFolder(f);
            if (folder.isPresent())
                return Optional.of(repo + " " + f + " is a part of a ComfyUI model set (" + folder.get()
                        + "/), which runs only beside the set's other parts, not as a model of its own. Fornax4j runs image "
                        + "and video models as the sets fornax models lists.");
        }
        return Optional.empty();
    }

    /** A projector's name with nothing of its model in it: mmproj.gguf, mmproj-F16.gguf, mmproj-model-Q8_0.gguf. */
    private static final Pattern NAMELESS_PROJECTOR =
            Pattern.compile("mmproj([-_.](model|bf16|fp?16|fp?32|q\\d+(_(\\d+|x{0,2}[a-z]))*))*\\.gguf", Pattern.CASE_INSENSITIVE);

    private final List<Path> dirs;

    public ModelFolders(List<Path> dirs) { this.dirs = List.copyOf(dirs); }

    /** No folders: only the Hugging Face cache is searched. */
    public static ModelFolders none() { return new ModelFolders(List.of()); }

    /**
     * The folders in {@value #PROPERTY} or {@value #ENV}, and in Fornax Studio's {@value #STUDIO_PROPERTY} or
     * {@value #STUDIO_ENV}, in that order, each list separated by {@link File#pathSeparator}.
     */
    public static ModelFolders configured() {
        Set<Path> out = new LinkedHashSet<>();
        for (String v : new String[] {System.getProperty(PROPERTY), System.getenv(ENV), System.getProperty(STUDIO_PROPERTY), System.getenv(STUDIO_ENV)}) {
            if (v == null || v.isBlank()) continue;
            Arrays.stream(v.split(File.pathSeparator)).map(String::trim).filter(d -> !d.isEmpty()).map(Path::of).forEach(out::add);
        }
        return new ModelFolders(new ArrayList<>(out));
    }

    public List<Path> dirs() { return dirs; }

    /**
     * ComfyUI's folders for a part in {@code role}, as above ({@code vae/} for a VAE, {@code diffusion_models/},
     * {@code unet/} or {@code checkpoints/} for a diffusion model, ...); empty for a role ComfyUI has no folder for. Also
     * how a fine-tune's repo, in ComfyUI's layout, says which of its files is in which role ({@link FineTunes}).
     */
    static List<String> folders(String role) { return BY_ROLE.getOrDefault(role, List.of()); }

    /**
     * The ComfyUI folder a path in a repo is in, at any depth ({@code vae} of {@code split/vae/x.safetensors} and of
     * {@code split_files/vae/x.safetensors}), the nearest to the file where several are; empty for a file in none.
     */
    static Optional<String> folderOf(String path) { return nearest(path, ALL_FOLDERS); }

    /** The first file in these folders that is one of the part's sources, by the search order above. */
    public Optional<Path> find(Part part) {
        for (Source s : part.sources()) {
            Optional<Path> p = find(part.role(), s.repo(), s.file());
            if (p.isPresent()) return p;
        }
        return Optional.empty();
    }

    /** Whether file's name doesn't say which model it is for, so only a folder named for its repo can. */
    public static boolean nameless(String file) {
        return NAMELESS_PROJECTOR.matcher(file.substring(file.lastIndexOf('/') + 1)).matches();
    }

    /** For a message that s is missing: where to put it in these folders, when its name alone doesn't find it; else "". */
    String whereToPut(Source s) {
        return dirs.isEmpty() || !nameless(s.file()) ? "" : " In a model folder, put it at " + s.repo() + "/" + s.file()
                + ": other models' projectors have its name, so that alone doesn't find it.";
    }

    /** The file {@code file} (a path in a repo) for a part in {@code role}, by the search order above, its repo unknown. */
    public Optional<Path> find(String role, String file) { return find(role, null, file); }

    /** The file {@code file} of {@code repo} (null when unknown) for a part in {@code role}, by the search order above. */
    private Optional<Path> find(String role, String repo, String file) {
        List<String> candidates = new ArrayList<>();
        if (repo != null) {
            candidates.add(repo + "/" + file);
            candidates.add(name(repo) + "/" + file);
        }
        if (!nameless(file)) {
            String name = file.substring(file.lastIndexOf('/') + 1);
            candidates.add(file);
            if (file.startsWith("split_files/")) candidates.add(file.substring("split_files/".length()));
            LinkedHashSet<String> folders = new LinkedHashSet<>(BY_ROLE.getOrDefault(role, List.of()));
            folders.addAll(ALL_FOLDERS);
            for (String f : folders) candidates.add(f + "/" + name);
        }
        for (Path d : dirs) {
            boolean itself = repo != null && d.toAbsolutePath().normalize().endsWith(name(repo));   // d may be "."
            if (itself && Files.isRegularFile(d.resolve(file))) return Optional.of(d.resolve(file));
            for (Path base : Files.isDirectory(d.resolve("models")) ? List.of(d, d.resolve("models")) : List.of(d)) {
                for (String c : candidates) {
                    Path p = base.resolve(c);
                    if (Files.isRegularFile(p)) return Optional.of(p);
                }
            }
        }
        return Optional.empty();
    }

    private static String name(String repo) { return repo.substring(repo.lastIndexOf('/') + 1); }
}
