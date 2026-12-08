package org.liberationdata.fornax.internal;

import java.util.Locale;

/**
 * Byte counts as people read them, the way the Hub's downloads and fornax-llama's device labels show them.
 *
 * <p>Here, in fornax-core, because fornax-core's hub ({@code FornaxHub}) and fornax-llama's devices
 * ({@code Devices.Device.label()}) both say sizes this way.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class Sizes {
    private Sizes() {}

    /** "1.4 GB", "512 MB", "12 KB", "100 B", in powers of 1000 as disks are sold. */
    public static String bytes(long n) {
        if (n < 1000) return n + " B";
        String[] units = {"KB", "MB", "GB", "TB"};
        double v = n;
        int u = -1;
        while (v >= 1000 && u < units.length - 1) { v /= 1000; u++; }
        return String.format(Locale.ROOT, v < 10 ? "%.1f %s" : "%.0f %s", v, units[u]);
    }
}
