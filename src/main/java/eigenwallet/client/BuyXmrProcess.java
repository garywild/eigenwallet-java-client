package eigenwallet.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * A running {@code swap buy-xmr} (from the patched CLI, see {@code taker/README.md}).
 *
 * <p>Follows the CLI's JSON log output to report the swap id, the BTC deposit address, the chosen maker and the
 * final state. The process waits for BTC in its internal wallet, picks the cheapest maker at or below the
 * limit, and then runs the swap to the end.
 */
public class BuyXmrProcess implements AutoCloseable {

    /** Stages of a buy as seen from the log. */
    public enum Stage {
        /** Process started, context (Tor, wallets, peer discovery) initialising. */
        STARTING,
        /** Waiting for BTC in the internal wallet and/or for a maker at or below the limit. */
        WAITING,
        /** A maker was chosen and the swap is running. From here on, killing the process does not cancel. */
        SWAPPING,
        /** The swap finished (see {@link #getFinalState()}). */
        FINISHED,
        /** The process ended without a finished swap (see {@link #getError()}). */
        FAILED
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int TAIL_LINES = 200;

    private final Process process;
    private final Thread reader;
    private final List<Consumer<BuyXmrProcess>> listeners = new CopyOnWriteArrayList<>();
    private final Deque<String> tail = new ArrayDeque<>();

    private volatile Stage stage = Stage.STARTING;
    private volatile String swapId;
    private volatile String depositAddress;
    private volatile String makerPeerId;
    private volatile long lockedBtcSats;
    private volatile long priceSats;
    private volatile String finalState;
    private volatile String error;

    BuyXmrProcess(Process process) {
        this.process = Objects.requireNonNull(process);
        this.reader = new Thread(this::readOutput, "swap-buy-xmr-output");
        reader.setDaemon(true);
        reader.start();
    }

    public void addListener(Consumer<BuyXmrProcess> listener) {
        listeners.add(listener);
    }

    // ---------------------------------------------------------------- state

    public Stage getStage() {
        return stage;
    }

    public String getSwapId() {
        return swapId;
    }

    /** Send BTC here to fund the buy, or {@code null} until the CLI has logged it. */
    public String getDepositAddress() {
        return depositAddress;
    }

    public String getMakerPeerId() {
        return makerPeerId;
    }

    /** BTC locked into the swap, in satoshis (0 until the swap starts). */
    public long getLockedBtcSats() {
        return lockedBtcSats;
    }

    /** Price of the chosen maker in satoshis per XMR (0 until the swap starts). */
    public long getPriceSats() {
        return priceSats;
    }

    /** BobState text of the finished swap, for example {@code "xmr is redeemed"}. */
    public String getFinalState() {
        return finalState;
    }

    /** {@code true} when the swap finished with the XMR redeemed. */
    public boolean isSuccessful() {
        return finalState != null && finalState.contains("xmr is redeemed");
    }

    public String getError() {
        return error;
    }

    public boolean isAlive() {
        return process.isAlive();
    }

    /** The last log lines, for diagnostics. */
    public synchronized List<String> getRecentOutput() {
        return new ArrayList<>(tail);
    }

    /**
     * Waits for the process to end and for its last output to be handled (stage and listeners updated).
     * Returns {@code false} on timeout.
     */
    public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        if (!process.waitFor(timeout, unit)) {
            return false;
        }
        long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        reader.join(Math.max(1, remainingMillis));
        return !reader.isAlive();
    }

    /**
     * Stops the buy if no maker has been chosen yet; the BTC stays in the CLI's internal wallet.
     *
     * @throws IllegalStateException once the swap is running; then only a refund after the timelock is possible
     */
    public void cancel() {
        if (stage == Stage.SWAPPING) {
            throw new IllegalStateException("Swap " + swapId + " is already running and cannot be cancelled; "
                    + "use cancelAndRefund once the cancel timelock has expired");
        }
        if (process.isAlive()) {
            process.destroy();
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
    }

    /** Same as {@link #cancel()} when no swap is running; otherwise leaves the process alone. */
    @Override
    public void close() {
        if (stage != Stage.SWAPPING) {
            cancel();
        }
    }

    // ---------------------------------------------------------------- log parsing

    private void readOutput() {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                handleLine(line);
            }
        } catch (IOException ignored) {
            // stream closed
        }
        try {
            int exit = process.waitFor();
            if (stage != Stage.FINISHED) {
                if (error == null) {
                    error = "swap buy-xmr exited with code " + exit + (stage == Stage.SWAPPING
                            ? " while the swap was running; resume it with `swap resume --swap-id " + swapId + "`"
                            : "");
                }
                stage = Stage.FAILED;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        notifyListeners();
    }

    /** Handles one line of CLI output (package-private for tests). */
    void handleLine(String line) {
        synchronized (this) {
            tail.addLast(line);
            while (tail.size() > TAIL_LINES) {
                tail.removeFirst();
            }
        }
        JsonNode json;
        try {
            json = MAPPER.readTree(line);
        } catch (IOException e) {
            return; // not a JSON log line
        }
        if (json == null || !json.isObject()) {
            return;
        }
        JsonNode fields = json.has("fields") ? json.get("fields") : json;
        String message = text(fields, "message");
        String level = text(json, "level");
        boolean changed = false;

        String id = text(fields, "swap_id");
        if (id == null) {
            id = text(json.path("span"), "swap_id");
        }
        if (id != null && swapId == null) {
            swapId = id;
            changed = true;
        }
        String deposit = text(fields, "deposit_address");
        if (deposit != null && !deposit.equals(depositAddress)) {
            depositAddress = deposit;
            if (stage == Stage.STARTING) {
                stage = Stage.WAITING;
            }
            changed = true;
        }
        if ("Swap starting".equals(message)) {
            makerPeerId = text(fields, "seller_peer_id");
            lockedBtcSats = fields.path("btc_lock_amount_sat").asLong();
            priceSats = fields.path("price_sat").asLong();
            stage = Stage.SWAPPING;
            changed = true;
        } else if (message != null && message.startsWith("Swap completed")) {
            finalState = text(fields, "state");
            stage = Stage.FINISHED;
            changed = true;
        } else if ("ERROR".equalsIgnoreCase(level) && message != null) {
            error = message + (fields.has("error") ? ": " + fields.get("error").asText() : "");
            changed = true;
        }
        if (changed) {
            notifyListeners();
        }
    }

    private void notifyListeners() {
        for (Consumer<BuyXmrProcess> l : listeners) {
            try {
                l.accept(this);
            } catch (RuntimeException ignored) {
                // a listener must not break log reading
            }
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }
}
