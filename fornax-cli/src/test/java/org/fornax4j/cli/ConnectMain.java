package org.fornax4j.cli;

import org.fornax4j.api.SharedServer;
import org.fornax4j.api.SharedServerException;

import java.nio.file.Path;
import java.time.Duration;

/**
 * An app that joins the shared server, for {@link SharedServerLaunchTest}: in a JVM of its own, so that it can quit
 * and leave the server it started. {@code ConnectMain <launcher> <timeout seconds>}: prints its options, connects
 * with the launcher as its bundled one, prints {@code pid N} and the server's version, and exits 0; or prints its
 * failure on stderr and exits 1.
 */
final class ConnectMain {
    private ConnectMain() {}

    public static void main(String[] args) {
        try {
            var options = SharedServer.Options.builder().serverCommand(Path.of(args[0]))
                    .timeout(Duration.ofSeconds(Long.parseLong(args[1]))).build();
            System.out.println(options);   // the versions checked: this client's, from its jar's manifest
            var s = SharedServer.connect(options);
            System.out.println("pid " + s.pid());
            System.out.println("version " + s.version());
            System.exit(0);
        } catch (SharedServerException e) {
            System.err.println(e.getClass().getSimpleName() + ": " + e.getMessage());
            System.exit(1);
        }
    }
}
