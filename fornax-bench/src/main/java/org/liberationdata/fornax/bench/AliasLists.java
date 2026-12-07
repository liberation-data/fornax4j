package org.liberationdata.fornax.bench;

import com.fasterxml.jackson.databind.JsonNode;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.ModelSet.Kind;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * The catalogue's lists in the README and the guides, written by {@link CatalogPage} between marker comments
 * ({@code <!-- catalogue:NAME -->} and {@code <!-- /catalogue:NAME -->}), so a catalogue change no longer means editing
 * three hand-kept lists, and two catalogue pull requests no longer conflict over them. Text outside the markers is
 * left as it is.
 */
final class AliasLists {
    private AliasLists() {}

    static final Path README = Path.of("README.md");
    static final Path MODELS_GUIDE = Path.of("website/src/content/docs/docs/guides/models.md");
    static final Path REFERENCE = Path.of("website/src/content/docs/docs/reference.md");
    /** Each doc and the blocks it must have, so a deleted marker pair fails rather than going stale unseen. */
    static final Map<Path, List<String>> DOCS = Map.of(README, List.of("aliases"), MODELS_GUIDE, List.of("kinds"),
            REFERENCE, List.of("ids"));

    /** A model this large or larger has its download size beside it in the guide's table. */
    static final long BIG = 10_000_000_000L;

    /**
     * {@code doc} with every catalogue block it has written afresh. Fails on a block that isn't known or isn't closed,
     * and when one of {@code required} isn't there.
     */
    static String render(String doc, List<String> required, List<ModelSet> sets, JsonNode catalog) {
        String eol = doc.contains("\r\n") ? "\r\n" : "\n";   // a doc checked out with CRLF keeps them
        return renderLf(doc.replace("\r\n", "\n"), required, sets, catalog).replace("\n", eol);
    }

    private static String renderLf(String doc, List<String> required, List<ModelSet> sets, JsonNode catalog) {
        for (String name : required)
            if (!doc.contains("<!-- catalogue:" + name + " -->"))
                throw new IllegalArgumentException("no <!-- catalogue:" + name + " --> block: put its markers back");
        Map<String, Long> sizes = new LinkedHashMap<>();
        for (JsonNode m : catalog.path("models")) sizes.put(m.path("id").asText(), m.path("downloadBytes").asLong());
        StringBuilder out = new StringBuilder();
        int at = 0;
        while (true) {
            int open = doc.indexOf("<!-- catalogue:", at);
            if (open < 0) break;
            int nameEnd = doc.indexOf(" -->", open);
            if (nameEnd < 0) throw new IllegalArgumentException("an unclosed marker comment at " + open);
            String name = doc.substring(open + "<!-- catalogue:".length(), nameEnd);
            String closer = "<!-- /catalogue:" + name + " -->";
            int close = doc.indexOf(closer, nameEnd);
            if (close < 0) throw new IllegalArgumentException("<!-- catalogue:" + name + " --> has no " + closer);
            // blank lines around the block, so Markdown ends the comment, and a table, where they do
            out.append(doc, at, nameEnd + 4).append("\n\n").append(block(name, sets, sizes)).append('\n').append(closer);
            at = close + closer.length();
        }
        return out.append(doc.substring(at)).toString();
    }

    /** One block's text, ending in a newline. */
    static String block(String name, List<ModelSet> sets, Map<String, Long> sizes) {
        return switch (name) {
            case "aliases" -> wrap("The aliases are Fornax's model catalogue (`ModelCatalog`), with their sizes and licenses on the"
                    + " [Models page](https://fornax4j.org/docs/models/): " + series(sets.stream().map(m -> "`" + m.id() + "`").toList()) + ".", 120);
            case "kinds" -> kinds(sets, sizes);
            case "ids" -> ids(sets);
            default -> throw new IllegalArgumentException("no catalogue block named " + name);
        };
    }

    /** The guide's table: a row per kind, its ids grouped by engine where a kind has more than one. */
    static String kinds(List<ModelSet> sets, Map<String, Long> sizes) {
        StringBuilder t = new StringBuilder("| Kind | Sets |\n|---|---|\n");
        for (Kind k : Kind.values()) {
            List<ModelSet> ofKind = sets.stream().filter(m -> m.kind() == k).toList();
            if (ofKind.isEmpty()) continue;
            Map<String, List<ModelSet>> byEngine = ofKind.stream().collect(Collectors.groupingBy(ModelSet::engine, LinkedHashMap::new, Collectors.toList()));
            List<String> groups = new ArrayList<>();
            byEngine.forEach((engine, ms) -> groups.add((byEngine.size() > 1 ? engine + ": " : "")
                    + ms.stream().map(m -> id(m, sizes)).collect(Collectors.joining(", "))));
            t.append("| `").append(k.name()).append("` | ").append(String.join("; ", groups)).append(" |\n");
        }
        return t.toString();
    }

    private static String id(ModelSet m, Map<String, Long> sizes) {
        List<String> notes = new ArrayList<>();
        long size = sizes.getOrDefault(m.id(), 0L);
        if (size >= BIG) notes.add("about " + Math.round(size / 1e9) + " GB");
        if (m.gated()) notes.add("gated");
        return "`" + m.id() + "`" + (notes.isEmpty() ? "" : " (" + String.join(", ", notes) + ")");
    }

    /** The reference's table: each id, its kind and its other names. */
    static String ids(List<ModelSet> sets) {
        StringBuilder t = new StringBuilder("| Id | Kind | Also |\n|---|---|---|\n");
        for (ModelSet m : sets)
            t.append("| `").append(m.id()).append("` | `").append(m.kind().name()).append("` | ")
                    .append(m.aliases().stream().map(a -> "`" + a + "`").collect(Collectors.joining(", "))).append(" |\n");
        return t.toString();
    }

    /** "a, b and c". */
    static String series(List<String> items) {
        if (items.size() < 2) return String.join("", items);
        return String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.getLast();
    }

    /** {@code text} broken at spaces into lines of at most {@code width} (a longer word gets a line of its own). */
    static String wrap(String text, int width) {
        StringBuilder out = new StringBuilder(), line = new StringBuilder();
        for (String word : text.split(" ")) {
            if (!line.isEmpty() && line.length() + 1 + word.length() > width) {
                out.append(line).append('\n');
                line.setLength(0);
            }
            if (!line.isEmpty()) line.append(' ');
            line.append(word);
        }
        return out.append(line).append('\n').toString();
    }
}
