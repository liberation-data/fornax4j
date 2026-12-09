package org.liberationdata.fornax;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.liberationdata.fornax.LinuxMemory.number;

/**
 * GPU memory as amdgpu tells it, under {@code root} ({@code /}, or a test's copy): each card's {@code mem_info_*} in
 * sysfs, its own memory (VRAM) and the system's it may map (GTT). A card has memory of its own; an APU (Strix Halo) has
 * a small part of its own, and the system's up to the driver's limit. Beside a GPU whose memory can't be read there is
 * no telling, so then there is no room.
 */
record AmdGpus(Path root) implements GpuReader {
    @Override public Optional<Memory.Room> room(SystemReader.Reading reading) {
        Memory.Room system = reading.machine(), limited = reading.limited();
        List<Card> cards = cards();
        if (cards == null) return Optional.empty();
        if (cards.stream().allMatch(c -> c.kind == Kind.SHARING)) {   // its own small part of memory, and system memory up to the driver's limit
            long own = 0, ownTotal = 0, mapped = 0, mappedTotal = 0;
            for (Card c : cards) {
                own += c.vramFree;
                ownTotal += c.vramTotal;
                mapped = Math.max(mapped, c.gttFree);
                mappedTotal = Math.max(mappedTotal, c.gttTotal);
            }
            long easily = Math.min(limited.easily(), mapped);
            return Optional.of(new Memory.Room(own + Math.min(system.free(), mapped), ownTotal + Math.min(system.total(), mappedTotal),
                    own + easily, easily < Math.min(system.easily(), mapped)));
        }
        // With memory of its own, what doesn't fit there can stay in the system's: the most it could be is both.
        long free = 0, all = 0, own = 0;
        for (Card c : cards) {
            free += c.vramFree;
            all += c.vramTotal;
            if (c.kind != Kind.SHARING) own += c.vramFree;
        }
        return Optional.of(new Memory.Room(system.free() + free, system.total() + all, limited.easily() + free, limited.easily() < system.easily(),
                new Memory.Vram(free, all, own, cards.stream().noneMatch(c -> c.kind == Kind.UNREAD))));
    }

    /**
     * An APU's (Strix Halo's): its own small part and the most of the system's its driver lets it map (GTT), within
     * what is installed. Cards': their own memory, each card's, though a model's layers that don't fit there may run
     * from the system's (slowly): a budget past the cards would be one models spill out of. An APU beside cards isn't
     * counted: models go on the cards. Nothing beside a GPU whose memory or kind can't be read, or NVIDIA's.
     */
    @Override public Optional<MemoryReader.GpuShare> share(long installed, SystemReader system) {
        List<Card> cards = cards();
        if (cards == null || cards.stream().anyMatch(c -> c.kind == Kind.UNREAD)) return Optional.empty();
        if (cards.stream().allMatch(c -> c.kind == Kind.SHARING)) {
            long own = 0, mapped = 0;
            for (Card c : cards) {
                own += c.vramTotal;
                mapped = Math.max(mapped, c.gttTotal);
            }
            return Optional.of(new MemoryReader.GpuShare(Math.min(installed, own + mapped), true, "the GPU's share of it (VRAM and GTT)"));
        }
        long own = cards.stream().filter(c -> c.kind == Kind.CARD).mapToLong(Card::vramTotal).sum();
        return Optional.of(new MemoryReader.GpuShare(own, false, "the graphics card's own memory"));
    }

    /** The GPUs that have amdgpu's counters, or any of them. */
    @Override public List<MemoryReader.GpuCounters> counters() {
        return all().stream().filter(c -> c.vramUsed() != null || c.vramTotal() != null || c.gttUsed() != null || c.gttTotal() != null).toList();
    }

    @Override public Memory.Trust trust() { return Memory.Trust.FIRM; }

    /** Every GPU, card0 and on (card0-HDMI-A-1 is a connector), in order, with what it has of the counters; none when they can't be listed. */
    private List<MemoryReader.GpuCounters> all() {
        List<Path> cards;
        try (Stream<Path> all = Files.list(root.resolve("sys/class/drm"))) {
            cards = all.filter(c -> c.getFileName().toString().matches("card\\d+")).sorted().toList();
        } catch (IOException | java.io.UncheckedIOException e) {
            return List.of();
        }
        List<MemoryReader.GpuCounters> out = new ArrayList<>();
        for (Path card : cards) {
            Path dev = card.resolve("device");
            out.add(new MemoryReader.GpuCounters(card.getFileName().toString(), number(dev.resolve("mem_info_vram_used")),
                    number(dev.resolve("mem_info_vram_total")), number(dev.resolve("mem_info_gtt_used")), number(dev.resolve("mem_info_gtt_total"))));
        }
        return out;
    }

    /**
     * Each GPU's memory, in order; null where there is no telling: no GPU listed, one whose counters can't be read, or
     * NVIDIA's driver loaded, which needn't have a card in /sys (without nvidia-drm, as on a server). NVML isn't read yet.
     */
    private List<Card> cards() {
        if (Files.exists(root.resolve("proc/driver/nvidia"))) return null;
        List<Card> cards = new ArrayList<>();
        for (var c : all()) cards.add(card(c));
        return cards.isEmpty() || cards.contains(null) ? null : cards;
    }

    private enum Kind { CARD, SHARING, UNREAD }

    private record Card(Kind kind, long vramFree, long vramTotal, long gttFree, long gttTotal) {}

    /** A GPU's room; null for one whose memory can't be read. */
    private Card card(MemoryReader.GpuCounters c) {
        if (c.vramTotal() == null || c.vramUsed() == null || c.gttTotal() == null || c.gttUsed() == null) return null;
        return new Card(kind(root.resolve("sys/class/drm").resolve(c.card()).resolve("device")), Math.max(0, c.vramTotal() - c.vramUsed()),
                c.vramTotal(), Math.max(0, c.gttTotal() - c.gttUsed()), c.gttTotal());
    }

    /**
     * Whether the GPU's memory is the system's, from the header of the driver's metrics: format 1 is a card's, 2 and 3 an
     * APU's. Unread, or of another format, it counts as a card, whose room is the larger.
     */
    private static Kind kind(Path dev) {
        try (var in = Files.newInputStream(dev.resolve("gpu_metrics"))) {
            byte[] header = in.readNBytes(4);   // the size, 2 bytes, then the format's and the content's revisions
            return header.length < 4 ? Kind.UNREAD : switch (header[2]) {
                case 1 -> Kind.CARD;
                case 2, 3 -> Kind.SHARING;
                default -> Kind.UNREAD;
            };
        } catch (IOException e) {
            return Kind.UNREAD;
        }
    }
}
