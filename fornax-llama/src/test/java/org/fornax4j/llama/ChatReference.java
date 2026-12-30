package org.fornax4j.llama;

import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Options;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * llama.cpp's own replies to the questions a chat IT asks a model, as {@code scripts/chat-reference.sh} writes them
 * with llama-server ({@code chat/<name>.txt}), and the check that Fornax gives the same: the same GGUF through the same
 * chat template, greedy, so the same reasoning and the same answer over the first {@link #MAX_TOKENS} tokens. For a
 * model that reasons at length those tokens are all reasoning, and the answer compared is the empty one. Greedy
 * decoding on another GPU backend can differ by a token from the one the reference was made with; the references here
 * were made with llama-server on HIP (Granite 4.2 8B's on Vulkan, #1402), and Fornax matches the HIP ones on Vulkan
 * too, except where a backend's own reference ({@code chat/<name>.<backend>.txt}, from llama-server on that backend)
 * says otherwise: since llama.cpp b13264 (#1035) llama-server on Vulkan takes another word partway through
 * DeepSeek-R1-0528-Qwen3-8B's reasoning ("I remember" for HIP's "I know"), and Fornax with it. On the CPU alone a long
 * reply drifts from them (a model's reasoning takes another word partway), so the check is skipped there, saying so: the
 * CPU build is tested for running, not as a model's reference (#646).
 */
final class ChatReference {
    private ChatReference() {}

    /** The tokens each reply is cut to, the script's {@code max_tokens}. */
    static final int MAX_TOKENS = 48;

    /** One question and llama-server's reply to it: its reasoning (empty if none) and its answer. */
    record Reply(String question, String reasoning, String text) {}

    /**
     * The replies in {@code chat/<name>.<backend>.txt} where this backend has its own reference, else in
     * {@code chat/<name>.txt}, one a line: question, reasoning and answer, tab-separated and escaped.
     */
    static List<Reply> read(String name) {
        String path = path(name, backend());
        System.out.println(name + ": compared with " + path);
        try (InputStream in = ChatReference.class.getResourceAsStream(path)) {
            assertNotNull(in, "no reference for " + name + ": run scripts/chat-reference.sh");
            List<Reply> replies = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().map(l -> {
                String[] f = l.split("\t", -1);
                assertEquals(3, f.length, name + ": " + l);
                return new Reply(unescape(f[0]), unescape(f[1]), unescape(f[2]));
            }).toList();
            assertFalse(replies.isEmpty(), name);
            return replies;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /**
     * Asks {@code m} each question of {@code name}'s reference, greedy, and checks it answers as llama-server did; skipped
     * where the engine has no device but the CPU.
     */
    static void check(String name, LlamaModel m) {
        assumeFalse(cpuOnly(), "the references were made on a GPU, and greedy decoding on the CPU alone can take another "
                + "token partway: a GPU backend is checked against them");
        for (Reply want : read(name)) {
            var r = m.chat(List.of(Message.user(want.question())),
                    Options.DEFAULT.withTemperature(0).withMaxTokens(MAX_TOKENS));
            System.out.printf("%s: %s%n  reasoning: %s%n  answer: %s%n", name, want.question(), r.reasoning(), r.text());
            assertEquals(want.reasoning().strip(), r.reasoning().strip(), "the reasoning, for " + want.question());
            assertEquals(want.text().strip(), r.text().strip(), "the answer, for " + want.question());
        }
    }

    /** The resource of {@code name}'s reference for {@code backend}: its own where there is one, else the shared one. */
    static String path(String name, String backend) {
        String own = "/chat/" + name + "." + backend + ".txt";
        return ChatReference.class.getResource(own) != null ? own : "/chat/" + name + ".txt";
    }

    /** The backend of the first device that isn't the CPU, lower case ({@code vulkan}, {@code hip}, {@code metal}); {@code cpu} if none. */
    static String backend() {
        return Devices.list().stream().filter(d -> d.type() != Devices.Type.CPU).findFirst()
                .map(d -> d.backend().toLowerCase(java.util.Locale.ROOT)).orElse("cpu");
    }

    /** Whether the engine found no device but the CPU (a CPU build, or a GPU build with no usable GPU): {@link Devices#list}. */
    static boolean cpuOnly() {
        return Devices.list().stream().allMatch(d -> d.type() == Devices.Type.CPU);
    }

    private static String unescape(String s) {
        var out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 == s.length()) { out.append(c); continue; }
            char n = s.charAt(++i);
            out.append(n == 'n' ? '\n' : n == 'r' ? '\r' : n == 't' ? '\t' : n);
        }
        return out.toString();
    }
}
