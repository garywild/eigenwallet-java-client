package eigenwallet.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Runs an external command and collects its combined stdout/stderr. */
final class ProcessRunner {

    record Result(int exitCode, String output) {
    }

    private ProcessRunner() {
    }

    static Result run(List<String> command, Duration timeout) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            Thread reader = new Thread(() -> {
                try {
                    out.append(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // stream closed when the process ends
                }
            }, "process-output");
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                throw new EigenwalletException("Command timed out after " + timeout + ": " + command);
            }
            reader.join(2000);
            synchronized (out) {
                return new Result(process.exitValue(), out.toString());
            }
        } catch (IOException e) {
            throw new EigenwalletException("Cannot run " + command + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EigenwalletException("Interrupted while running " + command, e);
        }
    }
}
