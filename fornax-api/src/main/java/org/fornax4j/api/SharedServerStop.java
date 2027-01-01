package org.fornax4j.api;

import org.fornax4j.api.ServerDiscovery.Challenge;
import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.api.SharedServer.Environment;
import org.fornax4j.api.SharedServer.StopResult;
import org.fornax4j.api.SharedServer.StopResult.Outcome;
import org.fornax4j.api.SharedServerException.ServerBusy;
import org.fornax4j.api.SharedServerException.StartTimedOut;
import org.fornax4j.api.internal.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * {@link SharedServer#stop(SharedServer.Options)}'s work (#1383): the server found and proved as connect proves it, then
 * asked to stop itself, {@code POST /v1/shutdown} with the token from its {@code server.json}, the one credential the
 * server takes for it; then waited for until its {@code server.json} no longer names it and it no longer proves itself
 * at {@code /health}. Nothing is signalled, and no service manager is asked: the server ends itself, as at Ctrl-C.
 */
final class SharedServerStop {
    private SharedServerStop() {}

    /** The least the wait for the server to go is given, however much of the timeout finding it took. */
    static final Duration MIN_WAIT = Duration.ofSeconds(5);

    /** How long the stop request may take to be answered: the server answers it at once, before it closes. */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    /**
     * The longest a stop when idle waits between its looks at the server's {@code /health}: each is a line in the
     * server's log, and the wait may last its deadline, an hour or more (#1449).
     */
    static final Duration IDLE_POLL_MAX = Duration.ofSeconds(2);

    /**
     * How long a stop when idle waits before its next look, having waited {@code last}: twice that, up to
     * {@link #IDLE_POLL_MAX}. From {@link SharedServer#POLL}, so a server that is idle already is seen gone at once.
     */
    static Duration nextIdlePoll(Duration last) {
        Duration next = last.multipliedBy(2);
        return next.compareTo(IDLE_POLL_MAX) > 0 ? IDLE_POLL_MAX : next;
    }

    static StopResult stop(SharedServer.Options o, Environment env) { return stop(o, SharedServer.Stop.now(), env); }

    /**
     * {@link SharedServer#stop(SharedServer.Options, SharedServer.Stop)}'s work: as a stop now, but for a stop when
     * idle (#1449), the server's {@code /health} asked first whether it can, the stop request given its body, and the
     * wait for it to go as long as its deadline and then the timeout, and ended by the stop's cancel.
     */
    static StopResult stop(SharedServer.Options o, SharedServer.Stop how, Environment env) {
        long deadline = System.nanoTime() + o.timeout().toNanos();
        Duration idleFor = how.deadline();
        Path data;
        try {
            data = SharedServer.dataDir(o, env);
        } catch (RuntimeException e) {   // a shared server's config that isn't taken, or no account home
            return couldnt(0, "couldn't find the shared server's data directory: " + e.getMessage());
        }
        RunningServer s;
        try {
            s = SharedServer.find(data, o.timeout(), deadline).orElse(null);
        } catch (ServerBusy e) {
            // pid 0: it hasn't proved itself, so its pid is named only in the words, as StopResult#pid has it
            return couldnt(0, "the Fornax4j server at " + e.url() + " (pid " + e.pid() + ") is running for " + data
                    + " but didn't prove itself within " + seconds(o.timeout()) + ", too busy to answer; it wasn't "
                    + "asked to stop, as its token goes only to a server that has proved it holds it: try again");
        } catch (StartTimedOut e) {
            return couldnt(0, "a Fornax4j server is starting for " + data + " and hadn't served within "
                    + seconds(o.timeout()) + "; it wasn't stopped: try again once it serves");
        } catch (SharedServerException e) {   // interrupted
            return couldnt(0, e.getMessage());
        }
        if (s == null) return new StopResult(Outcome.NOT_RUNNING, 0, "no Fornax4j server is running for " + data);
        String who = "the Fornax4j server at " + s.url() + " (pid " + s.pid() + ")";
        if (idleFor != null) {
            Map<String, Object> health = health(s);
            if (health == null)
                return couldnt(s, who + " didn't answer GET /health, asked whether it can stop when idle; it wasn't "
                        + "asked to stop: try again");
            if (!Boolean.TRUE.equals(health.get("stop_when_idle")))
                return new StopResult(Outcome.CANNOT_STOP_WHEN_IDLE, s.pid(), who + " (version " + s.version()
                        + ") can't wait until it is idle: it is from before that, and would stop at once, so it wasn't "
                        + "asked to stop; stop it now, or update Fornax4j", s.version());
        }

        HttpResponse<Void> reply;
        Instant idleDeadline = idleFor == null ? null : Instant.now().plus(idleFor);
        Challenge challenge = Challenge.of(s.token());
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT)
                .proxy(HttpClient.Builder.NO_PROXY).build()) {
            var request = HttpRequest.newBuilder(URI.create(s.url() + "/v1/shutdown")).timeout(REQUEST_TIMEOUT)
                    .header("Authorization", "Bearer " + s.token().reveal())
                    .header(ServerDiscovery.CHALLENGE_HEADER, challenge.header())
                    .POST(idleDeadline == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(Json.write(Json.obj("when", "idle", "deadline",
                                    idleDeadline.toString()))))
                    .build();
            var sent = http.sendAsync(request, HttpResponse.BodyHandlers.discarding());
            try {
                reply = sent.get(REQUEST_TIMEOUT.toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException | ExecutionException e) {
                sent.cancel(true);
                Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
                return couldnt(s, who + " was asked to stop (POST /v1/shutdown) but didn't answer: "
                        + (cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName())
                        + "; try again");
            } catch (InterruptedException e) {
                sent.cancel(true);
                Thread.currentThread().interrupt();
                return couldnt(s, "interrupted asking " + who + " to stop");
            }
        }
        int status = reply.statusCode();
        if (!challenge.answeredBy(reply))   // it proved itself a moment ago: whatever answered this isn't it
            return couldnt(s, who + " didn't prove itself on the stop request (POST /v1/shutdown answered "
                    + status + " without the answer to its challenge): another program may have its port now, so look "
                    + "again");
        if (status == 404)
            return new StopResult(Outcome.PREDATES_STOP, s.pid(), "this server (version " + s.version() + ", pid "
                    + s.pid() + ") predates stop: stop it with kill " + s.pid() + ", or update Fornax4j", s.version());
        if (status != 202)
            return couldnt(s, who + " refused to stop: POST /v1/shutdown answered " + status
                    + (status == 401 || status == 403 ? ", as it takes only the token in its server.json, which "
                    + "it didn't take from here" : ""));

        // a stop when idle: its deadline, and then as long as a stop now is given, for its close
        long waitStart = System.nanoTime(), close = Math.max(deadline - waitStart, MIN_WAIT.toNanos());
        long wait = close + (idleFor == null ? 0 : idleFor.toNanos());
        Path file = ServerDiscovery.file(data);
        Duration pause = SharedServer.POLL;
        while (true) {
            boolean there;
            if (idleFor == null) there = names(file, s) || answers(s);
            else {
                Map<String, Object> health = health(s);
                there = names(file, s) || health != null;
                // answering without a stop asked for: another app's DELETE /v1/shutdown cancelled it
                if (health != null && !health.containsKey("stopping"))
                    return couldnt(s, who + " agreed to stop when idle, but its stop was cancelled (DELETE "
                            + "/v1/shutdown), and it runs on");
            }
            if (!there) break;
            if (System.nanoTime() - waitStart - wait >= 0)
                return couldnt(s, idleFor == null ? who + " agreed to stop, but was still there after "
                        + seconds(Duration.ofNanos(wait)) + ": it may still be finishing a model's load or call (its "
                        + "--shutdown-seconds bounds that), so look again soon"
                        : who + " agreed to stop when idle, but was still there " + seconds(Duration.ofNanos(close))
                        + " after its deadline: it may still be finishing a model's load or call (its "
                        + "--shutdown-seconds bounds that), so look again soon");
            try {
                Thread.sleep(pause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return couldnt(s, who + " agreed to stop; the wait for it to go was interrupted");
            }
            if (idleFor != null) pause = nextIdlePoll(pause);
        }
        return new StopResult(Outcome.STOPPED, s.pid(), "stopped " + who, s.version());
    }

    /**
     * {@code GET /health} of {@code s}, with the challenge and its token (which a server with API keys takes as one),
     * as a JSON object; null where it doesn't answer in time, doesn't prove itself, or answers no 200 with a JSON
     * object.
     */
    static Map<String, Object> health(RunningServer s) {
        Challenge challenge = Challenge.of(s.token());
        Duration timeout = ServerDiscovery.HEALTH_TIMEOUT;
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(timeout).proxy(HttpClient.Builder.NO_PROXY)
                .build()) {
            var request = HttpRequest.newBuilder(URI.create(s.url() + "/health")).timeout(timeout)
                    .header("Authorization", "Bearer " + s.token().reveal())
                    .header(ServerDiscovery.CHALLENGE_HEADER, challenge.header()).GET().build();
            var sent = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> reply;
            try { reply = sent.get(timeout.toNanos(), TimeUnit.NANOSECONDS); }
            catch (TimeoutException | ExecutionException e) { sent.cancel(true); return null; }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
            // an error's JSON (a 503 while its keys file can't be read) is no answer: it says nothing of a stop
            if (reply.statusCode() != 200 || !challenge.answeredBy(reply)) return null;
            try { return Json.map(Json.parse(reply.body())); }
            catch (RuntimeException e) { return null; }
        }
    }

    /** Whether {@code file} still names {@code s}, as its server left it. */
    private static boolean names(Path file, RunningServer s) {
        return ServerDiscovery.read(file).filter(r -> r.pid() == s.pid() && r.port() == s.port()
                && r.token().equals(s.token())).isPresent();
    }

    /** Whether {@code s} still proves itself at {@code /health}, whatever the process table says. */
    private static boolean answers(RunningServer s) {
        return ServerDiscovery.answers(s, x -> true, ServerDiscovery.HEALTH_TIMEOUT);
    }

    private static StopResult couldnt(long pid, String reason) {
        return new StopResult(Outcome.COULD_NOT_STOP, pid, reason);
    }

    /** Not stopped, {@code s} having proved itself: with its pid and version. */
    private static StopResult couldnt(RunningServer s, String reason) {
        return new StopResult(Outcome.COULD_NOT_STOP, s.pid(), reason, s.version());
    }

    private static String seconds(Duration d) {
        long s = Math.max(1, (d.toMillis() + 999) / 1000);
        return s + " s";
    }
}
