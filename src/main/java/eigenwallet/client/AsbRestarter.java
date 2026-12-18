package eigenwallet.client;

import java.time.Duration;
import java.util.List;

/**
 * Restarts the ASB so it picks up a changed {@code config.toml}.
 *
 * <p>The ASB resumes its unfinished swaps on start, so a restart does not break running swaps. It does take a
 * while before takers can reach it again (Tor and rendezvous registration), so restarts should be rare.
 */
@FunctionalInterface
public interface AsbRestarter {

    void restart();

    /**
     * Runs a shell command, for example:
     * <ul>
     *   <li>{@code List.of("docker", "compose", "-f", "/opt/eigenwallet/docker-compose.yml", "restart", "asb")}</li>
     *   <li>{@code List.of("systemctl", "--user", "restart", "asb")}</li>
     * </ul>
     */
    static AsbRestarter command(List<String> command) {
        return command(command, Duration.ofMinutes(2));
    }

    static AsbRestarter command(List<String> command, Duration timeout) {
        List<String> copy = List.copyOf(command);
        return () -> {
            ProcessRunner.Result result = ProcessRunner.run(copy, timeout);
            if (result.exitCode() != 0) {
                throw new EigenwalletException("ASB restart command failed (exit " + result.exitCode() + "): "
                        + result.output().strip());
            }
        };
    }
}
