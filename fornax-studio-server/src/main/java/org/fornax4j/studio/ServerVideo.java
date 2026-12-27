package org.fornax4j.studio;

import org.fornax4j.api.VideoProgress;

import java.util.Map;
import java.util.function.Consumer;

/**
 * A clip's progress on a server (fornax4j#1206), told to the page in the events a clip made here sends
 * ({@code StudioServer.video}), so that the page shows it alike: a {@code status} {@code loading} while the server
 * loads the model, then {@code loaded} with how long that took ({@code loadSeconds}), {@code generating} at its first
 * step, a {@code progress} for each step the server reports ({@code step}, {@code steps}, {@code stage},
 * {@code stages}, as a clip here counts them), and {@code encoding} while the server makes the mp4. Every status names
 * where it runs ({@code ranOn}). Waiting for its turn on the server, behind another client's clips, is a status
 * {@code queued} with its place in the line ({@code queuePosition}, from 1, or null where the server doesn't say),
 * which a clip here never sends: it waits for its model's lease without a word.
 *
 * <p>The server is polled about once a second (fornax-api's {@code VideoMaker}), so a step may go untold, and the server
 * doesn't time its steps: {@code secondsPerStep} is the time since this stage began, as last seen, over its steps
 * done, about a poll's worth off. The server's estimate of the time left comes as {@code remainingSeconds} (null where
 * it has none), which a clip here doesn't give.
 *
 * <p>Each event goes out with {@link Sse#stream}, which throws once the page has gone: fornax-api then fails the clip
 * and deletes its job, which stops the server's work, as a page leaving a clip made here stops it at its next step.
 */
final class ServerVideo implements Consumer<VideoProgress> {
    private final Sse sse;
    private final String model;
    private final Long sizeBytes;
    private final String ranOn;

    private VideoProgress.Phase phase;
    private int position;
    private int stage;
    /** When the model began to load, as first seen. */
    private long loadStart;
    /** When the stage being sampled began: as last seen before it was. */
    private long stageStart;
    /** When the job was last seen, in any phase. */
    private long lastSeen;

    /**
     * Tells {@code sse} of the clip {@code model} (Studio's id for it) makes on the server {@code ranOn}; {@code sizeBytes},
     * the model's size as the server lists it, said with its load, or null where it isn't known.
     */
    ServerVideo(Sse sse, String model, Long sizeBytes, String ranOn) {
        this.sse = sse;
        this.model = model;
        this.sizeBytes = sizeBytes;
        this.ranOn = ranOn;
        this.lastSeen = System.nanoTime();   // the job's posting: the start of whatever comes first
    }

    @Override public void accept(VideoProgress p) {
        long now = System.nanoTime();
        var was = phase;
        if (was == VideoProgress.Phase.LOADING && p.phase() != VideoProgress.Phase.LOADING)
            status(Json.obj("state", "loaded", "model", model, "loadSeconds", (now - loadStart) / 1e9));
        switch (p.phase()) {
            case QUEUED -> {
                if (was != p.phase() || position != p.queuePosition())
                    status(Json.obj("state", "queued", "queuePosition", p.queuePosition() > 0 ? p.queuePosition() : null));
            }
            case LOADING -> {
                if (was != p.phase()) {
                    loadStart = now;
                    status(Json.obj("state", "loading", "model", model, "sizeBytes", sizeBytes));
                }
            }
            case GENERATING -> {
                if (was != p.phase()) status(Json.obj("state", "generating"));
                if (was != p.phase() || p.stage() != stage) {
                    stage = p.stage();
                    stageStart = lastSeen;
                }
                if (p.step() > 0)
                    sse.stream("progress", Json.obj("step", p.step(), "steps", p.steps(),
                            "secondsPerStep", (now - stageStart) / 1e9 / p.step(), "stage", p.stage(), "stages", p.stages(),
                            "remainingSeconds", p.remaining() == null ? null : p.remaining().toMillis() / 1e3));
            }
            case ENCODING -> {
                if (was != p.phase()) status(Json.obj("state", "encoding"));
            }
        }
        phase = p.phase();
        position = p.queuePosition();
        lastSeen = now;
    }

    /** A status, with where it runs. */
    private void status(Map<String, Object> s) {
        s.put("ranOn", ranOn);
        sse.stream("status", s);
    }
}
