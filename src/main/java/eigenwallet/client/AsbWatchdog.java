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
 * <p>It also watches the Tor onion service; takers connected in the last 15 minutes count as reachable, whatever Tor
 * reports (its status flaps on slow connections). When the ASB can only be reached over Tor (it announces no other address)
 * and its onion service has been unreachable for {@code onionUnreachableFor} (default 30 minutes; the descriptor
 * upload keeps failing, so no taker can find it), it restarts the ASB too, with the same two conditions and at most
 * once per {@code minTimeBetweenOnionRestarts} (default 1 hour). A restart makes Tor build fresh circuits, which
 * usually gets the descriptor published again.
 *
 * <p>It does <i>not</i> restart for "Wallet is not synchronized" (the ASB is catching up after a start; a restart would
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
        /** The ASB was restarted because it stopped answering quote requests. */
        RESTARTED,
        /** The ASB was restarted because its onion service stayed unreachable. */
        RESTARTED_ONION,
        /** The onion service is unreachable; not long enough yet to restart. */
        ONION_UNREACHABLE,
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

    private Duration onionUnreachableFor = Duration.ofMinutes(30);
    private Duration minTimeBetweenOnionRestarts = Duration.ofHours(1);

    private int timeoutsInARow;
    private Instant lastRestart = Instant.EPOCH;
    private Instant lastOnionRestart = Instant.EPOCH;
    private Instant onionUnreachableSince;
    private Instant lastTakerSeen;
    private boolean toldTakersDespiteTor;
    /** Takers seen this recently count as proof of reachability, whatever Tor reports. */
    private Duration takerEvidence = Duration.ofMinutes(15);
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

    /**
     * Sets when an unreachable onion service leads to a restart; {@code null} for {@code unreachableFor} turns the
     * onion check off.
     */
    public synchronized AsbWatchdog withOnionCheck(Duration unreachableFor, Duration minTimeBetweenRestarts) {
        this.onionUnreachableFor = unreachableFor;
        this.minTimeBetweenOnionRestarts = Objects.requireNonNull(minTimeBetweenRestarts);
        return this;
    }

    /** One check; {@link #start()} calls this every interval. */
    public synchronized Result check() {
        try {
            rpc.getCurrentQuote();
            if (timeoutsInARow > 0) {
                LOG.log(System.Logger.Level.INFO, "ASB answers quote requests again");
            }
            timeoutsInARow = 0;
            return checkOnion();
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
        restart(now);
        return Result.RESTARTED;
    }

    private void restart(Instant now) {
        restarter.restart();
        restarts++;
        lastRestart = now;
        timeoutsInARow = 0;
        onionUnreachableSince = null;
    }

    /** The ASB answers; checks whether takers can actually reach it over Tor. */
    private Result checkOnion() {
        if (onionUnreachableFor == null) {
            return Result.OK;
        }
        AsbRpcClient.OnionServiceStatus onion;
        List<String> addresses;
        try {
            onion = rpc.onionServiceStatus();
            addresses = rpc.multiaddresses();
        } catch (EigenwalletException e) {
            return Result.OK; // cannot tell; the quote works, so leave it
        }
        Instant now = clock.instant();
        try {
            if (rpc.takerConnections() > 0) {
                lastTakerSeen = now;
            }
        } catch (EigenwalletException e) {
            // cannot tell; go by Tor alone
        }
        boolean takersSeen = lastTakerSeen != null && Duration.between(lastTakerSeen, now).compareTo(takerEvidence) <= 0;
        boolean onlyOnion = !addresses.isEmpty() && addresses.stream().allMatch(a -> a.contains("/onion3/"));
        if (onion.reachable() || !onlyOnion || takersSeen) {
            if (onionUnreachableSince != null) {
                LOG.log(System.Logger.Level.INFO, "ASB reachable again (Tor: " + onion.state()
                        + (takersSeen ? ", takers connected" : "") + ")");
            }
            if (!onion.reachable() && onlyOnion && !toldTakersDespiteTor) {
                LOG.log(System.Logger.Level.INFO, "Tor reports " + onion.state() + ", but takers connected in the last "
                        + takerEvidence.toMinutes() + " min, so takers do reach the ASB");
                toldTakersDespiteTor = true;
            } else if (onion.reachable()) {
                toldTakersDespiteTor = false;
            }
            onionUnreachableSince = null;
            return Result.OK;
        }
        if (onionUnreachableSince == null) {
            onionUnreachableSince = now;
            LOG.log(System.Logger.Level.WARNING, "Tor onion service unreachable (" + onion.state() + ") and no taker "
                    + "connected in the last " + takerEvidence.toMinutes() + " min. Restarting the ASB if this lasts "
                    + onionUnreachableFor);
        }
        if (Duration.between(onionUnreachableSince, now).compareTo(onionUnreachableFor) < 0) {
            return Result.ONION_UNREACHABLE;
        }
        if (Duration.between(lastOnionRestart, now).compareTo(minTimeBetweenOnionRestarts) < 0) {
            return Result.NOT_RESTARTED_TOO_SOON;
        }
        List<AsbRpcClient.Swap> swaps;
        try {
            swaps = rpc.getSwaps();
        } catch (EigenwalletException e) {
            return Result.NOT_RESTARTED_SWAPS_UNKNOWN;
        }
        if (swaps.stream().anyMatch(s -> !s.completed())) {
            return Result.NOT_RESTARTED_SWAP_RUNNING;
        }
        LOG.log(System.Logger.Level.WARNING, "Tor onion service unreachable since " + onionUnreachableSince
                + " and no swap is running: restarting the ASB so Tor tries again");
        restart(now);
        lastOnionRestart = now;
        return Result.RESTARTED_ONION;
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
