package eigenwallet.client;

import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Restarts the ASB when it hangs: it keeps running, but stops answering quote requests (seen with a public Monero
 * node or Electrum server that stops answering). Takers then get no quote and cannot trade.
 *
 * <p>Every {@code interval} it asks for the current quote. After {@code failuresBeforeRestart} checks in a row where
 * the quote request <b>timed out</b>, it restarts the ASB, but only if
 * <ul>
 *   <li>no swap is running (a restart mid-swap is survivable but not needed), and</li>
 *   <li>the last restart by this watchdog is at least {@code minTimeBetweenRestarts} ago.</li>
 * </ul>
 * It does <i>not</i> restart for "Wallet is not synchronized" (the ASB is catching up after a start; a restart would
 * only start that again), a wrong password, or an ASB that is not running at all (a locked vault or a stopped
 * service; restarting cannot fix that).
 *
 * <pre>
 * AsbWatchdog watchdog = new AsbWatchdog(rpc, AsbRestarter.command(List.of("systemctl", "--user", "restart", "asb")));
 * watchdog.start();       // checks every 2 minutes on a background thread
 * ...
 * watchdog.close();
 * </pre>
 */
public final class AsbWatchdog implements AutoCloseable {

    /** What one check found or did. */
    public enum Result {
        /** The ASB answered with a quote. */
        OK,
        /** The quote request timed out; not enough times in a row yet to restart. */
        HANGING,
        /** The ASB was restarted. */
        RESTARTED,
        /** It hangs, but a swap is running, so it was not restarted. */
        NOT_RESTARTED_SWAP_RUNNING,
        /** It hangs, but the watchdog restarted it recently, so it waits. */
        NOT_RESTARTED_TOO_SOON,
        /** It hangs and its swaps could not be read, so it was not restarted to be safe. */
        NOT_RESTARTED_SWAPS_UNKNOWN,
        /** The ASB answers, but is not ready yet (for example its wallet is syncing). Left alone. */
        NOT_READY,
        /** The ASB does not run (or the vault is locked). Left alone. */
        NOT_RUNNING,
        /** Any other error, for example a wrong password. Left alone. */
        ERROR
    }

    private static final System.Logger LOG = System.getLogger(AsbWatchdog.class.getName());

    private final AsbRpcClient rpc;
    private final AsbRestarter restarter;
    private final Duration interval;
    private final int failuresBeforeRestart;
    private final Duration minTimeBetweenRestarts;
    private final Clock clock;

    private int timeoutsInARow;
    private Instant lastRestart = Instant.EPOCH;
    private int restarts;
    private ScheduledExecutorService scheduler;

    /** Checks every 2 minutes, restarts after 3 timeouts in a row, at most once per 15 minutes. */
    public AsbWatchdog(AsbRpcClient rpc, AsbRestarter restarter) {
        this(rpc, restarter, Duration.ofMinutes(2), 3, Duration.ofMinutes(15), Clock.systemUTC());
    }

    public AsbWatchdog(AsbRpcClient rpc, AsbRestarter restarter, Duration interval, int failuresBeforeRestart,
                       Duration minTimeBetweenRestarts, Clock clock) {
        this.rpc = Objects.requireNonNull(rpc);
        this.restarter = Objects.requireNonNull(restarter);
        this.interval = Objects.requireNonNull(interval);
        if (failuresBeforeRestart < 1) {
            throw new IllegalArgumentException("failuresBeforeRestart must be at least 1");
        }
        this.failuresBeforeRestart = failuresBeforeRestart;
        this.minTimeBetweenRestarts = Objects.requireNonNull(minTimeBetweenRestarts);
        this.clock = Objects.requireNonNull(clock);
    }

    /** One check; {@link #start()} calls this every interval. */
    public synchronized Result check() {
        try {
            rpc.getCurrentQuote();
            if (timeoutsInARow > 0) {
                LOG.log(System.Logger.Level.INFO, "ASB answers quote requests again");
            }
            timeoutsInARow = 0;
            return Result.OK;
        } catch (EigenwalletException e) {
            if (!timedOut(e)) {
                timeoutsInARow = 0;
                return switch (e.getReason()) {
                    case NOT_READY -> Result.NOT_READY;
                    case UNREACHABLE -> Result.NOT_RUNNING;
                    default -> {
                        LOG.log(System.Logger.Level.WARNING, "ASB watchdog: " + e.getMessage());
                        yield Result.ERROR;
                    }
                };
            }
        }

        timeoutsInARow++;
        if (timeoutsInARow < failuresBeforeRestart) {
            LOG.log(System.Logger.Level.INFO, "ASB did not answer a quote request (" + timeoutsInARow + " of "
                    + failuresBeforeRestart + " before a restart)");
            return Result.HANGING;
        }
        Instant now = clock.instant();
        if (Duration.between(lastRestart, now).compareTo(minTimeBetweenRestarts) < 0) {
            LOG.log(System.Logger.Level.WARNING, "ASB still does not answer quote requests, but it was restarted "
                    + "at " + lastRestart + "; not restarting again before " + lastRestart.plus(minTimeBetweenRestarts)
                    + ". Check: journalctl --user -u asb");
            return Result.NOT_RESTARTED_TOO_SOON;
        }
        List<AsbRpcClient.Swap> swaps;
        try {
            swaps = rpc.getSwaps();
        } catch (EigenwalletException e) {
            LOG.log(System.Logger.Level.WARNING, "ASB hangs, but its swaps cannot be read (" + e.getMessage()
                    + "); not restarting");
            return Result.NOT_RESTARTED_SWAPS_UNKNOWN;
        }
        List<String> running = swaps.stream().filter(s -> !s.completed()).map(AsbRpcClient.Swap::swapId).toList();
        if (!running.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "ASB hangs, but swap(s) " + running + " are running; not restarting");
            return Result.NOT_RESTARTED_SWAP_RUNNING;
        }
        LOG.log(System.Logger.Level.WARNING, "ASB did not answer " + timeoutsInARow
                + " quote requests in a row and no swap is running: restarting it");
        restarter.restart();
        restarts++;
        lastRestart = now;
        timeoutsInARow = 0;
        return Result.RESTARTED;
    }

    /** Starts checking every interval on a background thread. */
    public synchronized AsbWatchdog start() {
        if (scheduler == null) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "asb-watchdog");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    check();
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "ASB watchdog check failed", e);
                }
            }, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
        }
        return this;
    }

    /** How many times this watchdog restarted the ASB. */
    public synchronized int getRestarts() {
        return restarts;
    }

    @Override
    public synchronized void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    /** A quote request that got no answer in time, as opposed to an error the ASB did answer with. */
    static boolean timedOut(EigenwalletException e) {
        for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
            if (t instanceof HttpTimeoutException && !(t instanceof java.net.http.HttpConnectTimeoutException)) {
                return true;
            }
        }
        return false;
    }
}
