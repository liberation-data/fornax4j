package org.fornax4j.av;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The worker's confinement, once, after its JVM and libraries are loaded and before it reads its first input
 * ({@link Confinement}). It runs on Linux only ({@link AudioDecoder#refusal}). The worker is confined already, from its JVM's first
 * instruction, by {@code fornax-av-sandbox} ({@link SandboxLauncher}): here it checks that it is, and refuses to decode
 * if not. Runs in the worker, but for {@link #unconfined}, which the application's process runs before it starts one.
 */
final class Sandbox {
    private static final System.Logger LOG = System.getLogger("org.fornax4j.av");
    private static String applied;   // what was done, once per process

    private Sandbox() {}

    /** What the worker did to confine itself: for messages and tests. */
    static synchronized String applied() { return applied; }

    /**
     * @param abi        on Linux, the Landlock ABI fornax-av-sandbox confined the worker at; -1 when it wasn't started
     *                   through it (then {@code unconfined} says why)
     * @param unconfined why the worker isn't confined, on Linux; empty when it is
     */
    static synchronized void apply(Shim shim, Confinement c, int abi, String unconfined) {
        if (applied != null) return;
        // what AudioDecoder refuses before it starts a worker, refused here too: nothing decodes unconfined elsewhere
        String refused = AudioDecoder.refusal(System.getProperty("os.name"));
        if (refused != null) throw new IllegalStateException(refused);
        if (!AudioDecoder.NO_PROCESSES.equals("jdk.lang.Process.launchMechanism=" + System.getProperty("jdk.lang.Process.launchMechanism")))
            throw new IllegalStateException("fornax-av's worker wasn't started with its guard against starting processes (-D" + AudioDecoder.NO_PROCESSES + ")");
        try {
            int r = (int) shim.limitMemory.invokeExact(c.maxAllocation(), c.nativeMemory());
            if (r != 0) throw new IllegalStateException("fornax-av's worker could not limit its memory: " + shim.lastError());
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
        applied = abi >= 4 ? landlocked(abi) : checkedUnconfined(c, unconfined);
    }

    /** The worker was started confined: it checks that it is, from the inside, and refuses to go on if it isn't. */
    private static String landlocked(int abi) {
        String loose = looseEnds();
        if (loose != null) throw new IllegalStateException("fornax-av's worker was started through " + SandboxLauncher.PROGRAM
                + " to be confined by Landlock, but isn't: " + loose + ". It refuses to decode.");
        return "Landlock ABI " + abi + ", every thread, from the JVM's start (" + SandboxLauncher.PROGRAM + ")";
    }

    /**
     * What a confined worker can do and mustn't, or null: listing / (no rule allows reading it), and binding a TCP
     * socket (Landlock denies it from ABI 4).
     */
    static String looseEnds() {
        try (var s = Files.newDirectoryStream(Path.of("/"))) {
            return "it can list / (" + s.iterator().hasNext() + ")";
        } catch (AccessDeniedException expected) {
            // confined
        } catch (IOException e) {
            return "listing / failed otherwise than denied (" + e + ")";
        }
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return "it can bind a TCP socket (port " + s.getLocalPort() + ")";
        } catch (IOException expected) {
            return String.valueOf(expected.getMessage()).contains("Permission denied") ? null : "binding a TCP socket failed otherwise than denied (" + expected + ")";
        }
    }

    /** Not started confined: the application's process allowed that (WARN), so the reason is passed on; else refuse. */
    private static String checkedUnconfined(Confinement c, String why) {
        if (c.whenUnconfined() != Confinement.Unconfined.WARN || why.isEmpty())
            throw new IllegalStateException("fornax-av refuses to decode unconfined: its worker wasn't started through " + SandboxLauncher.PROGRAM);
        return "none (" + why + ")";
    }

    /**
     * In the application's process, before it starts a worker that can't be confined, as {@code found} says: refuses
     * (an IllegalStateException), or logs a warning and returns why.
     */
    static String unconfined(boolean warn, SandboxLauncher.Abi found) {
        int abi = found.abi();
        String why = found.why() != null ? found.why() : abi < 0 ? "this kernel has no Landlock" : abi == 0 ? "Landlock is turned off in this kernel"
                : "this kernel's Landlock is ABI " + abi + ", and confining the network needs ABI 4 (Linux 6.7)";
        if (!warn) throw new IllegalStateException("fornax-av refuses to decode unconfined: " + why + ". Its worker is confined by Landlock, "
                + "started through " + SandboxLauncher.PROGRAM + ", which needs Linux 6.7 or later with Landlock on (ABI 4). Open the decoder with "
                + "Confinement.DEFAULT.withWhenUnconfined(Confinement.Unconfined.WARN) to decode without it.");
        LOG.log(System.Logger.Level.WARNING, "fornax-av's worker decodes WITHOUT Landlock: " + why + ". It is a separate process with a small "
                + "heap and memory limits, and nothing more confines it.");
        return why;
    }
}
