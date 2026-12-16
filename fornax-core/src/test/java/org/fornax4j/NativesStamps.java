package org.fornax4j;

import java.util.LinkedHashMap;
import java.util.Map;

/** Test jars' stamps ({@link BundledNatives#STAMP}): the one an engines' natives jar of this build carries. */
final class NativesStamps {
    private NativesStamps() {}

    /** The stamp a natives jar for {@code dir} built from {@code inputs} carries. */
    static String stamp(String version, String dir, String inputs) {
        return "Fornax4j natives " + version + ": llama.cpp, stable-diffusion.cpp, acestep.cpp, yue2.cpp, whisper.cpp and stems.cpp, for "
                + dir + ".\ninputs: " + inputs + "\n";
    }

    /** The stamp this build's natives jars carry for {@code dir}: the inputs fornax-core expects. */
    static String matching(String dir) {
        var e = BundledNatives.expected();
        return stamp(e.version(), dir, e.inputs());
    }

    /**
     * {@code entries} with this build's stamp added in each engines' natives folder among them ({@code <os>-<arch>-<backend>/}),
     * where there isn't one already; a folder of ONNX Runtime's ({@code <os>-<arch>/}) gets none, as its jars carry none.
     */
    static Map<String, String> stamped(Map<String, String> entries) {
        Map<String, String> out = new LinkedHashMap<>(entries);
        for (String name : entries.keySet()) {
            if (!name.startsWith(BundledNatives.ROOT)) continue;
            String rest = name.substring(BundledNatives.ROOT.length());
            int slash = rest.indexOf('/');
            if (slash < 0) continue;
            String dir = rest.substring(0, slash);
            if (dir.split("-").length < 3) continue;   // <os>-<arch> alone: no backend
            out.putIfAbsent(BundledNatives.ROOT + dir + "/" + BundledNatives.STAMP, matching(dir));
        }
        return out;
    }
}
