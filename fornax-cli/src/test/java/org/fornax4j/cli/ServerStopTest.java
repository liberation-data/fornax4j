package org.fornax4j.cli;

import org.fornax4j.api.SharedServer;
import org.fornax4j.api.SharedServer.StopResult;
import org.fornax4j.api.SharedServer.StopResult.Outcome;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fornax server stop}'s words and exit codes, with a stand-in for {@link SharedServer#stop}, so nothing here can
 * reach a real server; and its command line, refused before anything is stopped. DetachTest stops a real detached
 * server with it.
 */
class ServerStopTest {
    /** The options each stop was given. */
    final List<SharedServer.Options> asked = new ArrayList<>();
    /** How each was asked to stop. */
    final List<SharedServer.Stop> how = new ArrayList<>();

    record Ran(int code, String out, String err) {}

    /** {@code fornax server stop args}, as Main runs it, its stop answering {@code r}. */
    Ran run(StopResult r, String... args) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int code;
        try {
            code = ServerStop.run(Args.parse(List.of(args), ServerStop.OPTIONS, ServerStop.FLAGS), (o, h) -> {
                asked.add(o);
                how.add(h);
                return r;
            }, new PrintStream(out, true, StandardCharsets.UTF_8));
        } catch (Main.Failure f) {
            code = f.code;
            err.writeBytes(f.getMessage().getBytes(StandardCharsets.UTF_8));
        }
        return new Ran(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test void stoppedIsExit0WithWhatWasDone() {
        Ran r = run(new StopResult(Outcome.STOPPED, 42, "stopped the Fornax4j server at http://127.0.0.1:54154 (pid "
                + "42)"));
        assertEquals(new Ran(0, "stopped the Fornax4j server at http://127.0.0.1:54154 (pid 42)\n", ""), r);
        assertNull(asked.get(0).dataDir(), "the shared server's, as apps find it");
        assertEquals(ServerStop.WAIT, asked.get(0).timeout());
    }

    @Test void notRunningIsExit0Too() {
        Ran r = run(new StopResult(Outcome.NOT_RUNNING, 0, "no Fornax4j server is running for /d"));
        assertEquals(new Ran(0, "no Fornax4j server is running for /d\n", ""), r);
    }

    @Test void notStoppedIsExit1SayingWhy() {
        Ran r = run(new StopResult(Outcome.COULD_NOT_STOP, 42, "it hadn't ended"));
        assertEquals(new Ran(1, "", "it hadn't ended"), r);
    }

    @Test void theDataDirAndTheWaitAreGiven() {
        run(new StopResult(Outcome.NOT_RUNNING, 0, "none"), "--data-dir", "/srv/fornax", "--wait", "90");
        assertEquals(Path.of("/srv/fornax"), asked.get(0).dataDir());
        assertEquals(Duration.ofSeconds(90), asked.get(0).timeout());
    }

    @Test void withoutWhenIdleItStopsNow() {
        run(new StopResult(Outcome.NOT_RUNNING, 0, "none"));
        assertNull(how.get(0).deadline(), "now");
    }

    @Test void whenIdleWaitsAnHourByDefault() {
        run(new StopResult(Outcome.STOPPED, 42, "stopped it"), "--when-idle");
        assertEquals(ServerStop.IDLE_DEADLINE, how.get(0).deadline());
        assertEquals(Duration.ofMinutes(60), ServerStop.IDLE_DEADLINE);
    }

    @Test void whenIdleTakesADeadlineInMinutes() {
        run(new StopResult(Outcome.STOPPED, 42, "stopped it"), "--when-idle", "--deadline", "15");
        assertEquals(Duration.ofMinutes(15), how.get(0).deadline());
    }

    /** A server from before it is exit 1, saying so; it isn't stopped. */
    @Test void aServerThatCantWaitForIdleIsExit1() {
        Ran r = run(new StopResult(Outcome.CANNOT_STOP_WHEN_IDLE, 42, "it can't wait until it is idle", "0.4.13"),
                "--when-idle");
        assertEquals(new Ran(1, "", "it can't wait until it is idle"), r);
    }

    /** A server from before stop (#1452): exit 1 with its words, as any server not stopped. */
    @Test void aServerThatPredatesStopIsExit1SayingWhy() {
        Ran r = run(new StopResult(Outcome.PREDATES_STOP, 42, "this server (version 0.4.10, pid 42) predates stop: stop "
                + "it with kill 42, or update Fornax4j", "0.4.10"));
        assertEquals(new Ran(1, "", "this server (version 0.4.10, pid 42) predates stop: stop it with kill 42, or "
                + "update Fornax4j"), r);
    }

    @Test void deadlineMistakesAreRefused() {
        var none = new StopResult(Outcome.NOT_RUNNING, 0, "none");
        for (String[] args : List.of(new String[]{"--deadline", "5"}, new String[]{"--when-idle", "--deadline", "0"},
                new String[]{"--when-idle", "--deadline", "soon"}, new String[]{"--when-idle", "--deadline", "10081"}))
            assertThrows(Args.UsageException.class, () -> run(none, args), String.join(" ", args));
        assertEquals(List.of(), asked);
    }

    @Test void mistakesAreRefusedBeforeAnythingIsStopped() {
        var none = new StopResult(Outcome.NOT_RUNNING, 0, "none");
        for (String[] args : List.of(new String[]{"now"}, new String[]{"--wait", "0"}, new String[]{"--wait", "soon"},
                new String[]{"--wait", "86401"}, new String[]{"--wait", "99999999999"}, new String[]{"--wait=-5"},
                new String[]{"--data-dir", " "}))
            assertThrows(Args.UsageException.class, () -> run(none, args), String.join(" ", args));
        assertEquals(List.of(), asked);
    }

    /** Through Main: its help, its usage mistakes as exit 2; and a mistake never reaches a server. */
    @Test void mainRunsItAsACommandOfItsOwn() {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var o = new PrintStream(out, true, StandardCharsets.UTF_8);
        var e = new PrintStream(err, true, StandardCharsets.UTF_8);
        assertEquals(0, Main.run(new String[]{"server", "stop", "--help"}, o, e));
        assertEquals(ServerStop.USAGE + "\n", out.toString(StandardCharsets.UTF_8));
        out.reset();
        assertEquals(0, Main.run(new String[]{"help", "server", "stop"}, o, e));
        assertEquals(ServerStop.USAGE + "\n", out.toString(StandardCharsets.UTF_8));
        assertEquals(2, Main.run(new String[]{"server", "stop", "--wait", "0"}, o, e));
        assertTrue(err.toString(StandardCharsets.UTF_8).startsWith("fornax server stop: --wait must be 1 to 86400 "
                + "seconds, not 0"), err.toString(StandardCharsets.UTF_8));
        err.reset();
        assertEquals(2, Main.run(new String[]{"server", "stop", "--port", "1"}, o, e), "server's options aren't stop's");
        assertTrue(Server.USAGE.contains("fornax server stop"), "fornax server --help names it");
        assertTrue(Main.usage().contains("server stop"), "and fornax --help");
    }

    @Test void noColorIsTakenOutAroundItsOptions() {
        assertArrayEquals(new String[]{"server", "stop", "--data-dir", "--no-color"},
                Main.withoutNoColor(new String[]{"server", "stop", "--data-dir", "--no-color"}));
        assertArrayEquals(new String[]{"server", "stop", "--wait", "5"},
                Main.withoutNoColor(new String[]{"server", "stop", "--no-color", "--wait", "5"}));
    }
}
