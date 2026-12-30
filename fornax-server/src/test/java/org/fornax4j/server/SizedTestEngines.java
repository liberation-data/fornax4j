package org.fornax4j.server;

import org.fornax4j.LocalRuntime;
import org.fornax4j.MemoryReader;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.PullListener;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

/**
 * For Studio's tests, which see this module's test classes: {@link TestEngines#builder}'s server, its models written to
 * {@code dir} as a Hugging Face cache, but each model it loads taking {@code bytesEach} of its 1 GiB budget besides its
 * files, so that a test can fill the budget; and on a made-up machine of 16 GiB with 6 GiB free (a floor of 4 GiB), so
 * that what its loads do doesn't hang on the memory free where the test runs. Not a fixture for others: the published
 * one is {@link TestEngines}.
 */
public final class SizedTestEngines {
    private SizedTestEngines() {}

    /**
     * The builder, with these engines, logging to {@code log}.
     *
     * @param dir       where the models are written, as a Hugging Face cache, and the made-up machine's files
     * @param bytesEach what each model loaded takes of the budget besides its files
     * @param models    catalogue ids, such as {@code qwen3-0.6b}
     */
    public static FornaxServer.Builder builder(Path dir, long bytesEach, Consumer<String> log, String... models) {
        for (String model : models) TestEngines.write(dir, ModelCatalog.require(model));
        Path meminfo = dir.resolve("machine/proc/meminfo");
        try {
            Files.createDirectories(meminfo.getParent());
            Files.writeString(meminfo, "MemTotal: " + (16L << 20) + " kB\nMemAvailable: " + (6L << 20) + " kB\n");
        } catch (IOException e) { throw new UncheckedIOException(e); }
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir).modelFolders(ModelFolders.none()).offline(true).build();
        var settings = new LocalRuntime.Settings(hub, 1L << 30, null, 0, 1, List.of(), false, LocalRuntime.EMBEDDINGS,
                LocalRuntime.EMBEDDING_SHA256, ProviderEngines.WORDING, PullListener.NONE, log);
        var engines = new ProviderEngines(settings, FornaxServer.LanguageEngine.LLAMA_CPP, List.of((config, shared) -> {
            var fake = new Fake(shared);
            fake.extra = f -> bytesEach;
            return fake;
        }), MemoryReader.linux(dir.resolve("machine")));
        return FornaxServer.builder().engines(engines).log(log);
    }
}
