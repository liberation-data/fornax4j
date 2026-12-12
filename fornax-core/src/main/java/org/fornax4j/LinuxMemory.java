package org.fornax4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The system's memory as Linux tells it, under {@code root} ({@code /}, or a test's copy): {@code /proc/meminfo}, what
 * ZFS's cache would give up, and the limits of this process's cgroup (v2), as in a container. What reads as free is
 * free, near enough, so its figure is {@link Memory.Trust#FIRM}.
 */
record LinuxMemory(Path root) implements SystemReader {
    @Override public Optional<Reading> read() {
        Long available = meminfo("MemAvailable"), total = meminfo("MemTotal");
        if (available == null || total == null) return Optional.empty();
        // ZFS gives its cache up: had, but not easily. Swap isn't counted: it may be zram, which is memory itself.
        long most = Math.min(total, available + zfsCache());
        var system = new Memory.Room(most, total, Math.min(most, available));
        return Optional.of(new Reading(system, inCgroup(system)));
    }

    @Override public OptionalLong installed() {
        Long total = meminfo("MemTotal");
        return total == null ? OptionalLong.empty() : OptionalLong.of(total);
    }

    @Override public Memory.Trust trust() { return Memory.Trust.FIRM; }

    /** The room within the limits of this process's cgroup (v2) and those above it, as in a container. */
    private Memory.Room inCgroup(Memory.Room room) {
        Path top = root.resolve("sys/fs/cgroup");
        String own = null;
        try {
            for (String line : Files.readAllLines(root.resolve("proc/self/cgroup"))) if (line.startsWith("0::/")) own = line.substring(4);
        } catch (IOException e) {
            return room;
        }
        if (own == null) return room;
        long free = room.free(), total = room.total(), easily = room.easily();
        Path group = top.resolve(own).normalize();
        if (!group.startsWith(top)) group = top;   // a path outside this namespace: the root is what we are in
        for (Path g = group; g.startsWith(top); g = g.getParent()) {
            Long max = number(g.resolve("memory.max")), used = number(g.resolve("memory.current"));   // "max" is no limit
            if (max == null) continue;
            total = Math.min(total, max);
            if (used == null) continue;
            long left = Math.max(0, max - used + reclaimable(g));
            free = Math.min(free, left);
            easily = Math.min(easily, left);
        }
        return new Memory.Room(Math.min(free, total), total, Math.min(easily, total));
    }

    /** The files' cache in a cgroup, which counts as used there and is given up when it is needed. */
    private static long reclaimable(Path group) {
        try {
            long n = 0;
            for (String line : Files.readAllLines(group.resolve("memory.stat")))
                if (line.startsWith("inactive_file ") || line.startsWith("active_file ")) n += Long.parseLong(line.substring(line.indexOf(' ') + 1).trim());
            return n;
        } catch (IOException | NumberFormatException e) {
            return 0;
        }
    }

    /** What ZFS's cache (the ARC) can shrink by, which MemAvailable leaves out; 0 without ZFS. */
    private long zfsCache() {
        long size = 0, least = 0;
        try {
            for (String line : Files.readAllLines(root.resolve("proc/spl/kstat/zfs/arcstats"))) {
                String[] f = line.trim().split("\\s+");   // name, type, data
                if (f.length != 3) continue;
                if (f[0].equals("size")) size = Long.parseLong(f[2]);
                else if (f[0].equals("c_min")) least = Long.parseLong(f[2]);
            }
        } catch (IOException | NumberFormatException e) {
            return 0;
        }
        return Math.max(0, size - least);
    }

    private Long meminfo(String name) {
        try {
            for (String line : Files.readAllLines(root.resolve("proc/meminfo")))
                if (line.startsWith(name + ":")) return Long.parseLong(line.replaceAll("\\D", "")) * 1024;
        } catch (IOException | NumberFormatException e) {
            return null;
        }
        return null;
    }

    /** A file's one number, as sysfs and cgroups give them; null for one that is missing or isn't a number ("max"). */
    static Long number(Path p) {
        try { return Long.parseLong(Files.readString(p).trim()); } catch (IOException | NumberFormatException e) { return null; }
    }
}
