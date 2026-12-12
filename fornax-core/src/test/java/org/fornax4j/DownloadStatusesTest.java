package org.fornax4j;

import org.fornax4j.hub.FakeHub;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** {@link Downloads#statuses}, read while downloads end (#860). */
class DownloadStatusesTest {
    @TempDir Path dir;

    /**
     * A download that fails as the statuses are read is in them once: as under way or as failed, never both. Both, and
     * a server's listing laid its failure over the "downloading" state, listing a failed model as still downloading.
     */
    @Test void aDownloadEndingAsTheStatusesAreReadIsInThemOnce() throws Exception {
        try (var fake = new FakeHub()) {
            FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).endpoint(fake.endpoint()).token(fake.token)
                    .modelFolders(ModelFolders.none()).offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(1))
                    .catalogue(List.of()).build();
            Downloads downloads = new Downloads(4);
            AtomicBoolean done = new AtomicBoolean();
            AtomicReference<List<Downloads.Status>> twice = new AtomicReference<>();
            Thread reader = Thread.ofPlatform().start(() -> {
                while (!done.get() && twice.get() == null) {
                    List<Downloads.Status> s = downloads.statuses();
                    Set<String> ids = new HashSet<>();
                    for (Downloads.Status st : s) if (!ids.add(st.id())) twice.set(s);
                }
            });
            try {
                List<Downloads.Download> started = new ArrayList<>();
                for (int i = 0; i < 300 && twice.get() == null; i++) {
                    String repo = "test-org/Bad" + i + "-GGUF";
                    fake.corrupt(fake.add(repo, "bad-Q4_K_M.gguf", 64, true));
                    started.add(downloads.start(ModelSet.of("bad" + i, Kind.CHAT, "bad", "test", Part.of("model", repo, "bad-Q4_K_M.gguf")), hub));
                    if (started.size() == 4) {
                        for (var d : started) d.result().handle((r, t) -> null).join();
                        started.clear();
                    }
                }
            } finally {
                done.set(true);
                reader.join();
            }
            assertNull(twice.get(), () -> "listed twice: " + twice.get());
        }
    }
}
