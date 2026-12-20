package org.fornax4j.server;

import org.fornax4j.LocalRuntime;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.PullListener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * For a plugin's integration tests: a server whose {@code /v1} routes run as on a server with models, through the
 * server's own runtime and everything that holds it to its rules (the plugins' {@code Identifier},
 * {@code AccessPolicy} and {@code UsageRecorder}, and the allowed-models file), over an engine that loads nothing and
 * needs no native library. The engine gives canned replies: a chat's is "Hi.", and each other use's is as small (an
 * embedding of one number, a 1x1 image, a sample of speech).
 *
 * <pre>{@code
 * // in the test's build: testImplementation(testFixtures("org.fornax4j:fornax-server:VERSION"))
 * var server = TestEngines.builder(dir, "qwen3-0.6b").port(0).plugins(pluginsFile).build().start();
 * try {
 *     // POST /v1/chat/completions with "model": "qwen3-0.6b": the plugin's policy decides it, its recorder records it
 * } finally {
 *     server.close();
 * }
 * }</pre>
 *
 * <p>Each model named is written to {@code dir}, laid out as the Hugging Face cache lays out a download: its files
 * only a GGUF header, at their catalogue commit, each in a blob named by its catalogue SHA-256. So the server lists it,
 * and its policy decides on it, by its catalogue id and with its main file's SHA-256, as on a server that has
 * downloaded the model; an allowed-models file may name either.
 *
 * <p>The engines are made here with settings of their own, so that a test runs the same on any machine: models loaded
 * as a request asks for them, none at start, no downloads, a 1 GiB budget with half of it for pins, each model's own
 * context, one request at a time per model, and no model unloaded for being idle. So the builder's {@code model},
 * {@code hub}, {@code allowDownloads}, {@code loading}, budget, pin cap, context, {@code parallel},
 * {@code fullWindowCache}, idle timeout, {@code languageEngine} and {@code pullListener} settings don't apply to them,
 * and {@code /health} says the engines' own loading and budget; {@code build()} refuses a {@code standIn}, which the
 * plugins would never be served, as they are served the engines' models. Everything else applies (the plugins,
 * {@code callerFrom}, {@code decisionFrom}, {@code recordFrom}, {@code allowedModels}, keys, port, data directory,
 * the server's log). The server closes the engines when it closes. This is for tests only: a production server has no
 * such engine.
 */
public final class TestEngines {
    private static final System.Logger LOG = System.getLogger("org.fornax4j.server");
    /** The snapshot commit of a file the catalogue names at a branch, not a commit. */
    private static final String NO_COMMIT = "0".repeat(40);

    private TestEngines() {}

    /**
     * {@link FornaxServer#builder()}, with engines that give canned replies, over the catalogue models {@code models},
     * written to {@code dir} (a folder of the test's own, such as a JUnit {@code @TempDir}) as described above. The
     * engines say so in a warning as they are made, and log their loads, to the {@code System.Logger}
     * {@code org.fornax4j.server} (the server's log by default).
     *
     * @param dir    where the models are written, as a Hugging Face cache
     * @param models catalogue ids ({@code fornax pull}'s names), such as {@code qwen3-0.6b}
     * @throws IllegalArgumentException for a name that isn't in the catalogue
     * @throws UncheckedIOException     where the models can't be written
     */
    public static FornaxServer.Builder builder(Path dir, String... models) {
        Objects.requireNonNull(dir, "dir");
        for (String model : models) write(dir, ModelCatalog.require(Objects.requireNonNull(model, "model")));
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir).modelFolders(ModelFolders.none()).offline(true).build();
        Consumer<String> log = s -> LOG.log(System.Logger.Level.INFO, s);
        var settings = new LocalRuntime.Settings(hub, 1L << 30, null, 0, 1, List.of(), false, LocalRuntime.EMBEDDINGS,
                LocalRuntime.EMBEDDING_SHA256, ProviderEngines.WORDING, PullListener.NONE, log);
        var engines = new ProviderEngines(settings, FornaxServer.LanguageEngine.LLAMA_CPP,
                List.of((config, shared) -> new Fake(shared)));
        LOG.log(System.Logger.Level.WARNING, "TestEngines: this server's models give canned replies and load nothing; "
                + "for tests only");
        return FornaxServer.builder().engines(engines);
    }

    /** Each part's file, as the Hub's cache keeps a download: {@code blobs/<sha256>}, linked from its snapshot. */
    private static void write(Path dir, ModelSet set) {
        byte[] header = header();
        try {
            for (ModelSet.Part part : set.parts()) {
                ModelSet.Source s = part.primary();
                Path repo = dir.resolve("models--" + s.repo().replace("/", "--"));
                boolean atCommit = s.revision() != null && s.revision().matches("[0-9a-f]{40}");
                String commit = atCommit ? s.revision() : NO_COMMIT;
                Path blob = Files.createDirectories(repo.resolve("blobs"))
                        .resolve(s.sha256() != null ? s.sha256() : sha256(header));
                Files.write(blob, header);
                Path link = repo.resolve("snapshots").resolve(commit).resolve(s.file());
                Files.createDirectories(link.getParent());
                Files.deleteIfExists(link);
                Files.createSymbolicLink(link, link.getParent().relativize(blob));
                Path ref = Files.createDirectories(repo.resolve("refs"))
                        .resolve(atCommit || s.revision() == null ? "main" : s.revision());
                Files.createDirectories(ref.getParent());
                Files.writeString(ref, commit);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("can't write " + set.id() + " to " + dir, e);
        }
    }

    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** A GGUF header with no tensors, as llama.cpp's gguf writer lays one out: a small Qwen3 model's metadata. */
    private static byte[] header() {
        var out = new ByteArrayOutputStream();
        out.writeBytes("GGUF".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(le(4).putInt(3).array());   // version 3
        out.writeBytes(le(8).putLong(0).array());   // no tensors
        out.writeBytes(le(8).putLong(5).array());   // five keys
        text(out, "general.architecture", "qwen3");
        text(out, "tokenizer.ggml.model", "gpt2");
        string(out, "tokenizer.ggml.tokens");
        out.writeBytes(le(4).putInt(9).array());   // an array
        out.writeBytes(le(4).putInt(8).array());   // of strings
        out.writeBytes(le(8).putLong(2).array());
        string(out, "a");
        string(out, "b");
        int32(out, "qwen3.embedding_length", 1024);
        int32(out, "qwen3.context_length", 32768);
        return out.toByteArray();
    }

    private static void text(ByteArrayOutputStream out, String key, String value) {
        string(out, key);
        out.writeBytes(le(4).putInt(8).array());
        string(out, value);
    }

    private static void int32(ByteArrayOutputStream out, String key, int value) {
        string(out, key);
        out.writeBytes(le(4).putInt(5).array());
        out.writeBytes(le(4).putInt(value).array());
    }

    private static void string(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeBytes(le(8).putLong(b.length).array());
        out.writeBytes(b);
    }

    private static ByteBuffer le(int n) { return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN); }
}
