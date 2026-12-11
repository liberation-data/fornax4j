package org.liberationdata.fornax.hub;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.hub.ModelSet.OptionalGroup;
import org.liberationdata.fornax.hub.ModelSet.Part;
import org.liberationdata.fornax.hub.ModelStatus.State;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A set's optional groups (#773): files a set can do without, such as FLUX 3 Image Klein's prompt upsampler. The set
 * as it is plans, pulls and reports without them; {@link ModelSet#including} brings a group in for a pull or an
 * eviction; {@link ModelSet#group} asks whether a group is on disk. Against {@link FakeHub}: nothing leaves localhost.
 */
class OptionalPartsTest {
    static final String REPO = "test-org/Image-GGUF", HELPER = "test-org/Helper-GGUF";

    @TempDir Path dir;
    FakeHub fake;

    @BeforeEach void start() throws Exception { fake = new FakeHub(); }

    @AfterEach void stop() { fake.close(); }

    FornaxHub hub(List<ModelSet> catalogue) {
        return FornaxHub.builder().cacheRoot(dir.resolve("hub")).endpoint(fake.endpoint()).token(fake.token)
                .modelFolders(ModelFolders.none()).offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10))
                .catalogue(catalogue).build();
    }

    static OptionalGroup helper(String name, String file) {
        return new OptionalGroup(name, "A helper", Kind.VISION, "llama.cpp", "Apache-2.0",
                List.of(Part.of(name, HELPER, file), Part.of(name + "-mmproj", HELPER, "mmproj-" + file)));
    }

    static ModelSet image() {
        return ModelSet.of("img", Kind.IMAGE, "Img", "stable-diffusion.cpp", Part.of("diffusion_model", REPO, "dit.gguf"),
                Part.of("vae", REPO, "vae.safetensors")).withOptional(helper("pup", "pup.gguf"));
    }

    void serve() {
        fake.add(REPO, "dit.gguf", 5_000, true);
        fake.add(REPO, "vae.safetensors", 3_000, true);
        fake.add(HELPER, "pup.gguf", 7_000, true);
        fake.add(HELPER, "mmproj-pup.gguf", 2_000, true);
    }

    @Test void theSetAsItIsLeavesItsOptionalGroupsOut() throws Exception {
        serve();
        ModelSet set = image();
        assertEquals(List.of("diffusion_model", "vae"), set.parts().stream().map(Part::role).toList(), "parts are what the engine loads");
        assertEquals(List.of("diffusion_model", "vae", "pup", "pup-mmproj"), set.allParts().stream().map(Part::role).toList());
        FornaxHub hub = hub(List.of(set));

        assertEquals(8_000, hub.plan(set).bytesToDownload(), "a plan (a Download button's size) is the set's alone");
        hub.pull(set, PullListener.NONE);
        assertTrue(hub.status(set).available(), "the set is whole without its optional groups");
        assertEquals(State.MISSING, hub.status(set.group("pup")).state());
        assertFalse(dir.resolve("hub/models--test-org--Helper-GGUF").toFile().exists(), "nothing of the group was downloaded");
    }

    @Test void includingAGroupPullsItWithTheSet() throws Exception {
        serve();
        ModelSet set = image(), with = set.including(List.of("pup"));
        assertEquals("img", with.id(), "the same set, so messages and evictions name it");
        assertEquals(List.of(), with.optional());
        assertEquals(17_000, hub(List.of(set)).plan(with).bytesToDownload());
        var files = hub(List.of(set)).pull(with, PullListener.NONE);
        assertEquals(Set.of("diffusion_model", "vae", "pup", "pup-mmproj"), files.keySet());

        ModelStatus pup = hub(List.of(set)).status(set.group("pup"));
        assertEquals(State.PRESENT, pup.state());
        assertEquals(9_000, pup.bytesOnDisk());
        assertEquals("img+pup", pup.set().id());
        assertEquals(Kind.VISION, pup.set().kind(), "the group's kind and engine, not the set's");
        assertEquals("llama.cpp", pup.set().engine());
    }

    @Test void requireNamesThePullThatBringsAGroupIn() {
        var e = assertThrows(IllegalStateException.class, () -> hub(List.of(image())).require(image().group("pup")));
        assertTrue(e.getMessage().contains("`fornax pull img --with pup`"), e.getMessage());
    }

    @Test void removingTheSetAsItIsKeepsAGroupAndIncludingAllRemovesItToo() throws Exception {
        serve();
        ModelSet set = image();
        FornaxHub hub = hub(List.of(set));
        hub.pull(set.including(List.of("pup")), PullListener.NONE);

        hub.evict(set);
        assertEquals(State.MISSING, hub.status(set).state());
        assertEquals(State.PRESENT, hub.status(set.group("pup")).state(), "only the set's own parts went");

        hub.pull(set, PullListener.NONE);
        Eviction all = hub.evict(set.includingAll());
        assertEquals(17_000, all.bytesFreed());
        assertEquals(State.MISSING, hub.status(set.group("pup")).state());
        assertFalse(dir.resolve("hub/models--test-org--Helper-GGUF").toFile().exists());
    }

    @Test void aFileAnotherSetsPulledGroupUsesIsKept() throws Exception {
        serve();
        ModelSet set = image();
        // another set whose own file is the helper's: removing it keeps the file the image set's pulled group needs
        ModelSet chat = ModelSet.of("chat", Kind.VISION, "Chat", "llama.cpp", Part.of("gguf", HELPER, "pup.gguf"));
        FornaxHub hub = hub(List.of(set, chat));
        hub.pull(set.including(List.of("pup")), PullListener.NONE);
        Eviction e = hub.evict(chat);
        assertEquals(0, e.bytesFreed());
        assertEquals(List.of("gguf"), e.kept().stream().map(Part::role).toList());
        assertEquals(State.PRESENT, hub.status(set.group("pup")).state());
    }

    /**
     * A group's file is kept for the group, not for its set: with the image model on disk but not its helper's other
     * file, removing the helper's GGUF by reference ({@code fornax rm org/name:file}) removes it, as nothing on disk
     * needs it; the set never does.
     */
    @Test void aGroupsFileIsntKeptForItsSetAlone() throws Exception {
        serve();
        ModelSet set = image();
        ModelSet byRef = ModelSet.of(HELPER + ":pup.gguf", Kind.VISION, "pup.gguf", "llama.cpp", Part.of("gguf", HELPER, "pup.gguf"));
        FornaxHub hub = hub(List.of(set));
        hub.pull(set, PullListener.NONE);
        hub.pull(byRef, PullListener.NONE);
        EvictionPlan plan = hub.planEviction(byRef);
        assertEquals(List.of(), plan.kept());
        assertEquals(List.of(), plan.breaks(), "the image set doesn't need it");
        Eviction e = hub.evict(byRef);
        assertEquals(7_000, e.bytesFreed());
        assertEquals(List.of(), e.kept());
        assertTrue(hub.status(set).available());
    }

    /**
     * Removing every file of a pulled group by reference breaks the group, and says so as for a set ({@code fornax rm}
     * asks first); removing the set with its groups ({@link ModelSet#includingAll}) breaks none of its own.
     */
    @Test void removingAGroupsFilesNamesTheGroupItBreaks() throws Exception {
        serve();
        ModelSet set = image();
        ModelSet byRef = ModelSet.of(HELPER, Kind.VISION, "Helper", "llama.cpp", Part.of("gguf", HELPER, "pup.gguf"),
                Part.of("mmproj", HELPER, "mmproj-pup.gguf"));
        FornaxHub hub = hub(List.of(set));
        hub.pull(set.including(List.of("pup")), PullListener.NONE);
        assertEquals(List.of("img+pup"), hub.planEviction(byRef).breaks().stream().map(ModelSet::id).toList());
        assertEquals(List.of(), hub.planEviction(set.includingAll()).breaks());
        assertEquals(List.of(), hub.planEviction(set.includingAll()).kept());
    }

    @Test void anUnknownGroupIsRefusedNamingThoseThereAre() {
        var e = assertThrows(IllegalArgumentException.class, () -> image().including(List.of("upsampler")));
        assertEquals("img has no optional upsampler; it has pup", e.getMessage());
        var none = ModelSet.of("x", Kind.CHAT, "X", "llama.cpp", Part.of("gguf", REPO, "x.gguf"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> none.including(List.of("pup"))).getMessage()
                .endsWith("it has no optional parts"));
        assertThrows(IllegalArgumentException.class, () -> image().group("nope"));
        assertSame(none, none.includingAll(), "no groups: the set as it is");
        assertEquals(image(), image().including(List.of()));
    }

    @Test void aGroupsRolesAndNameAreTheSetsOwn() {
        var clash = new OptionalGroup("pup", "A helper", Kind.VISION, "llama.cpp", null, List.of(Part.of("vae", HELPER, "x.gguf")));
        assertThrows(IllegalArgumentException.class, () -> image().withOptional(clash), "a role the set has");
        assertThrows(IllegalArgumentException.class, () -> image().withOptional(helper("pup", "other.gguf")), "a name twice");
        assertThrows(IllegalArgumentException.class, () -> helper("Pup Two", "y.gguf"), "a name for a command line");
        assertThrows(IllegalArgumentException.class, () -> new OptionalGroup("pup", "A", Kind.VISION, "x", null, List.of()));
    }

    @Test void theSetsOtherCopiesKeepItsGroups() {
        ModelSet set = image();
        assertEquals(set.optional(), set.withLicense("L").withGated(true).withAliases("a").optional());
        assertEquals(set.optional(), set.without("vae", "-novae", " (no VAE)").optional());
    }
}
