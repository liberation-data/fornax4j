package org.fornax4j;

import org.fornax4j.api.Capability;
import org.fornax4j.api.Priority;
import org.fornax4j.gpu.GpuGate;
import org.fornax4j.gpu.WorkClass;

/**
 * Fornax4j's classes of GPU work, as the GPU gate ({@link GpuGate}, in fornax-gpu-arbiter, which knows nothing of
 * Fornax4j's types) schedules them: each use's class by default, and fornax-api's {@link Priority}, which a caller and a
 * Fornax4j Server's clients name, as the gate's {@link WorkClass}.
 */
public final class GpuClasses {
    private GpuClasses() {}

    /**
     * The class of an engine call made for {@code use} by default: speech is live; images, edits, video, songs and stems
     * are batch; everything else (chat, embeddings, a whole file's transcription) is interactive. A live transcription's
     * decodes are live, which the caller says, as their use is {@link Capability#TRANSCRIPTION} too. Nothing is
     * background by default: a caller lowers its own calls to it ({@link Priority#forCall}).
     */
    public static Priority priority(Capability use) {
        return switch (use) {
            case SPEECH -> Priority.LIVE;
            case IMAGE, IMAGE_EDIT, VIDEO, SONG, STEMS -> Priority.BATCH;
            default -> Priority.INTERACTIVE;
        };
    }

    /** {@code priority} as the gate's class: the same four, in the same order. */
    public static WorkClass of(Priority priority) {
        return switch (priority) {
            case LIVE -> WorkClass.LIVE;
            case INTERACTIVE -> WorkClass.INTERACTIVE;
            case BATCH -> WorkClass.BATCH;
            case BACKGROUND -> WorkClass.BACKGROUND;
        };
    }
}
