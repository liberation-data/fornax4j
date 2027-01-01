package org.fornax4j.api;

import org.fornax4j.api.ServerDiscovery.Challenge;
import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.api.SharedServer.Environment;
import org.fornax4j.api.SharedServer.StopResult;
import org.fornax4j.api.SharedServer.StopResult.Outcome;
import org.fornax4j.api.SharedServerException.ServerBusy;
import org.fornax4j.api.SharedServerException.StartTimedOut;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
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

    static StopResult stop(SharedServer.Options o, SharedServer.Stop how, Environment env) {
        throw new UnsupportedOperationException("not yet");
    }

    static StopResult stop(SharedServer.Options o, Environment env) {
        long deadline = System.nanoTime() + o.timeout().toNanos();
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

        HttpResponse<Void> reply;
        Challenge challenge = Challenge.of(s.token());
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT)
                .proxy(HttpClient.Builder.NO_PROXY).build()) {
            var request = HttpRequest.newBuilder(URI.create(s.url() + "/v1/shutdown")).timeout(REQUEST_TIMEOUT)
                    .header("Authorization", "Bearer " + s.token().reveal())
                    .header(ServerDiscovery.CHALLENGE_HEADER, challenge.header())
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            var sent = http.sendAsync(request, HttpResponse.BodyHandlers.discarding());
            try {
                reply = sent.get(REQUEST_TIMEOUT.toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException | ExecutionException e) {
                sent.cancel(true);
                Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
                return couldnt(s.pid(), who + " was asked to stop (POST /v1/shutdown) but didn't answer: "
                        + (cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName())
                        + "; try again");
            } catch (InterruptedException e) {
                sent.cancel(true);
                Thread.currentThread().interrupt();
                return couldnt(s.pid(), "interrupted asking " + who + " to stop");
            }
        }
        int status = reply.statusCode();
        if (!challenge.answeredBy(reply))   // it proved itself a moment ago: whatever answered this isn't it
            return couldnt(s.pid(), who + " didn't prove itself on the stop request (POST /v1/shutdown answered "
                    + status + " without the answer to its challenge): another program may have its port now, so look "
                    + "again");
        if (status == 404)
            return couldnt(s.pid(), "this server (version " + s.version() + ", pid " + s.pid() + ") predates stop: "
                    + "stop it with kill " + s.pid() + ", or update Fornax4j");
        if (status != 202)
            return couldnt(s.pid(), who + " refused to stop: POST /v1/shutdown answered " + status
                    + (status == 401 || status == 403 ? ", as it takes only the token in its server.json, which "
                    + "it didn't take from here" : ""));

        long waitStart = System.nanoTime(), wait = Math.max(deadline - waitStart, MIN_WAIT.toNanos());
        Path file = ServerDiscovery.file(data);
        while (names(file, s) || answers(s)) {
            if (System.nanoTime() - waitStart - wait >= 0)
                return couldnt(s.pid(), who + " agreed to stop, but was still there after " + seconds(Duration.ofNanos(
                        wait)) + ": it may still be finishing a model's load or call (its --shutdown-seconds bounds "
                        + "that), so look again soon");
            try {
                Thread.sleep(SharedServer.POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return couldnt(s.pid(), who + " agreed to stop; the wait for it to go was interrupted");
            }
        }
        return new StopResult(Outcome.STOPPED, s.pid(), "stopped " + who);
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

    private static String seconds(Duration d) {
        long s = Math.max(1, (d.toMillis() + 999) / 1000);
        return s + " s";
    }
}
