package org.fornax4j.av;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * What a Linux ELF file (64-bit, little-endian: x86_64 and aarch64) says it needs to run: its interpreter (the dynamic
 * loader, PT_INTERP), the libraries it links (DT_NEEDED) and where it looks for them (DT_RUNPATH, or DT_RPATH). Read
 * from the file, without loading it: how {@link SandboxLauncher} finds what the worker's JVM and ffmpeg's libraries need
 * to be read and run under Landlock. A file that isn't such an ELF file needs nothing.
 */
record Elf(Optional<String> interpreter, List<String> needed, List<String> runpath) {
    private static final int PT_LOAD = 1, PT_DYNAMIC = 2, PT_INTERP = 3;
    private static final long DT_NEEDED = 1, DT_STRTAB = 5, DT_RPATH = 15, DT_RUNPATH = 29;
    private static final Elf NOTHING = new Elf(Optional.empty(), List.of(), List.of());

    static Elf read(Path file) {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            if (ch.size() < 64 || ch.size() > Integer.MAX_VALUE) return NOTHING;
            ByteBuffer b = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size()).order(ByteOrder.LITTLE_ENDIAN);
            if (b.getInt(0) != 0x464c457f || b.get(4) != 2 || b.get(5) != 1) return NOTHING;   // \x7fELF, 64-bit, little-endian
            long phoff = b.getLong(0x20);
            int phentsize = Short.toUnsignedInt(b.getShort(0x36)), phnum = Short.toUnsignedInt(b.getShort(0x38));
            List<long[]> loads = new ArrayList<>();   // vaddr, offset, filesz
            String interp = null;
            long dynOff = -1, dynSize = 0;
            for (int i = 0; i < phnum; i++) {
                int at = Math.toIntExact(phoff + (long) i * phentsize);
                int type = b.getInt(at);
                long offset = b.getLong(at + 8), vaddr = b.getLong(at + 16), filesz = b.getLong(at + 32);
                if (type == PT_LOAD) loads.add(new long[] {vaddr, offset, filesz});
                else if (type == PT_INTERP) interp = string(b, offset);
                else if (type == PT_DYNAMIC) { dynOff = offset; dynSize = filesz; }
            }
            if (dynOff < 0) return new Elf(Optional.ofNullable(interp), List.of(), List.of());
            long strtab = -1;
            List<Long> needed = new ArrayList<>(), paths = new ArrayList<>();
            for (long at = dynOff; at + 16 <= dynOff + dynSize; at += 16) {
                long tag = b.getLong(Math.toIntExact(at)), value = b.getLong(Math.toIntExact(at + 8));
                if (tag == 0) break;
                if (tag == DT_STRTAB) strtab = value;
                else if (tag == DT_NEEDED) needed.add(value);
                else if (tag == DT_RUNPATH || tag == DT_RPATH) paths.add(value);
            }
            long strOff = -1;
            for (long[] l : loads) if (strtab >= l[0] && strtab < l[0] + l[2]) strOff = strtab - l[0] + l[1];
            if (strOff < 0) return new Elf(Optional.ofNullable(interp), List.of(), List.of());
            List<String> names = new ArrayList<>(), runpath = new ArrayList<>();
            for (long n : needed) names.add(string(b, strOff + n));
            for (long p : paths) for (String d : string(b, strOff + p).split(":")) if (!d.isEmpty()) runpath.add(d);
            return new Elf(Optional.ofNullable(interp), List.copyOf(names), List.copyOf(runpath));
        } catch (IOException | RuntimeException notAnElfWeCanRead) {
            return NOTHING;
        }
    }

    private static String string(ByteBuffer b, long offset) {
        int start = Math.toIntExact(offset), end = start;
        while (end < b.limit() && b.get(end) != 0) end++;
        byte[] s = new byte[end - start];
        b.get(start, s);
        return new String(s, StandardCharsets.UTF_8);
    }
}
