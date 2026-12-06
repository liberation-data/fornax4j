package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.api.Capability;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.liberationdata.fornax.llama.ChatTemplates.NO_TOOL_FORMAT;
import static org.liberationdata.fornax.llama.ChatTemplates.THINKING;
import static org.liberationdata.fornax.llama.ChatTemplates.TOOLS_NATIVE;
import static org.liberationdata.fornax.llama.ChatTemplates.UNREADABLE;

/** What the engine's reading of a template means, and when a file is read again: with a stand-in for the engine. */
class ChatTemplatesTest {
    @TempDir Path dir;
    /** The files the stand-in was asked to read. */
    final List<Path> asked = new CopyOnWriteArrayList<>();

    /** Over a stand-in that reads each file as these bits. */
    ChatTemplates templates(int bits) {
        return new ChatTemplates(gguf -> {
            asked.add(gguf);
            return new ChatTemplates.Read(bits, bits == UNREADABLE ? "it doesn't parse" : null, true);
        });
    }

    @Test
    void theEnginesBitsAreTheTraits() {
        assertEquals(Set.of(Capability.TOOLS, Capability.THINKING), ChatTemplates.traits(TOOLS_NATIVE | THINKING, false));
        assertEquals(Set.of(Capability.TOOLS), ChatTemplates.traits(TOOLS_NATIVE, false));
        assertEquals(Set.of(), ChatTemplates.traits(NO_TOOL_FORMAT, false), "no tool format: no TOOLS");
        assertEquals(Set.of(Capability.THINKING), ChatTemplates.traits(NO_TOOL_FORMAT | THINKING, false));
        assertEquals(Set.of(), ChatTemplates.traits(UNREADABLE, false));
        assertEquals(Set.of(Capability.TOOLS), ChatTemplates.traits(NO_TOOL_FORMAT, true), "with a generic path it would");
        assertEquals(Set.of(), ChatTemplates.traits(UNREADABLE, true), "but never for a template that can't be read");
        assertFalse(ChatTemplates.GENERIC_TOOLS, "until #389 gives Fornax a generic tool path");
    }

    @Test
    void aFileIsReadOnceUntilItChanges() throws Exception {
        var t = templates(TOOLS_NATIVE | THINKING);
        Path f = Files.write(dir.resolve("qwen3.gguf"), new byte[] {1});
        assertEquals(Set.of(Capability.TOOLS, Capability.THINKING), t.traits(f));
        assertEquals(Set.of(Capability.TOOLS, Capability.THINKING), t.traits(f));
        assertEquals(1, asked.size(), "read once");
        Files.write(f, new byte[] {1, 2});
        t.traits(f);
        assertEquals(2, asked.size(), "another size");
        Files.setLastModifiedTime(f, FileTime.fromMillis(0));
        t.traits(f);
        assertEquals(3, asked.size(), "another modification time");
        t.traits(Files.copy(f, dir.resolve("copy.gguf")));
        assertEquals(4, asked.size(), "another file");
        t.traits(dir.resolve("gone.gguf"));
        t.traits(dir.resolve("gone.gguf"));
        assertEquals(6, asked.size(), "a file that isn't there is asked about each time");
    }

    /** A library that couldn't be loaded says nothing of the file: asked again, so a library there later reads it. */
    @Test
    void aReadingThatSaysNothingOfTheFileIsntKept() throws Exception {
        var t = new ChatTemplates(gguf -> {
            asked.add(gguf);
            return new ChatTemplates.Read(UNREADABLE, "the engine library can't be loaded: not built", false);
        });
        Path f = Files.write(dir.resolve("qwen3.gguf"), new byte[] {1});
        assertEquals(Set.of(), t.traits(f));
        assertEquals(Set.of(), t.traits(f));
        assertEquals(2, asked.size());
    }

    /** Tools are refused, naming the model, for a template without a tool-call format and for one that can't be read. */
    @Test
    void toolsAreRefusedForATemplateThatCantCallThem() throws Exception {
        Path f = Files.write(dir.resolve("tinyllama.gguf"), new byte[] {1});
        templates(TOOLS_NATIVE).checkTools("qwen3-0.6b", f);
        templates(TOOLS_NATIVE | THINKING).checkTools("qwen3-0.6b", f);
        var none = assertThrows(IllegalArgumentException.class,
                () -> templates(NO_TOOL_FORMAT | THINKING).checkTools("tinyllama", f));
        assertEquals("tinyllama can't call tools: its chat template has no tool-call format, so llama.cpp would drop the "
                + "tools. A model that can lists \"tools\" among its capabilities", none.getMessage());
        var unreadable = assertThrows(IllegalArgumentException.class, () -> templates(UNREADABLE).checkTools("broken", f));
        assertEquals("broken can't call tools: its chat template can't be read (it doesn't parse). "
                + "A model that can lists \"tools\" among its capabilities", unreadable.getMessage());
    }
}
