package eigenwallet.client.trading;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;

/**
 * Tuning for {@link EigenwalletTradingApi}.
 *
 * @param defaultMinSwapBtc   smallest single swap when an order doesn't say (ASB {@code min_buy_btc})
 * @param defaultMaxSwapBtc   largest single swap when an order doesn't say (ASB {@code max_buy_btc})
 * @param spreadBuffer        aim this fraction above the limit price, so small market moves between two
 *                            repricings don't push the quote under the limit (0.003 = 0.3%)
 * @param repriceTolerance    reprice when the quote is more than this fraction above the target price
 *                            (below the limit always reprices at once)
 * @param minRestartInterval  least time between two non-urgent ASB restarts
 * @param restartWaitTimeout  how long to wait after a restart until the ASB answers and can quote again
 * @param maxRestartDeferral  how long a restart may wait while a swap is between its start and the taker's BTC
 *                            lock (restarting then is allowed but needless risk); after this it restarts anyway
 */
public record TradingOptions(
        BigDecimal defaultMinSwapBtc,
        BigDecimal defaultMaxSwapBtc,
        BigDecimal spreadBuffer,
        BigDecimal repriceTolerance,
        Duration minRestartInterval,
        Duration restartWaitTimeout,
        Duration maxRestartDeferral) {

    public TradingOptions {
        Objects.requireNonNull(defaultMinSwapBtc);
        Objects.requireNonNull(defaultMaxSwapBtc);
        Objects.requireNonNull(spreadBuffer);
        Objects.requireNonNull(repriceTolerance);
        Objects.requireNonNull(minRestartInterval);
        Objects.requireNonNull(restartWaitTimeout);
        Objects.requireNonNull(maxRestartDeferral);
        if (defaultMinSwapBtc.compareTo(defaultMaxSwapBtc) > 0) {
            throw new IllegalArgumentException("defaultMinSwapBtc > defaultMaxSwapBtc");
        }
        if (spreadBuffer.signum() < 0 || repriceTolerance.signum() <= 0) {
            throw new IllegalArgumentException("spreadBuffer must be >= 0 and repriceTolerance > 0");
        }
    }

    public static TradingOptions defaults() {
        return new TradingOptions(
                new BigDecimal("0.001"),
                new BigDecimal("0.1"),
                new BigDecimal("0.003"),
                new BigDecimal("0.005"),
                Duration.ofMinutes(15),
                Duration.ofMinutes(5),
                Duration.ofMinutes(5));
    }

    public TradingOptions withSwapSize(BigDecimal minBtc, BigDecimal maxBtc) {
        return new TradingOptions(minBtc, maxBtc, spreadBuffer, repriceTolerance, minRestartInterval,
                restartWaitTimeout, maxRestartDeferral);
    }

    public TradingOptions withSpreadBuffer(BigDecimal buffer) {
        return new TradingOptions(defaultMinSwapBtc, defaultMaxSwapBtc, buffer, repriceTolerance,
                minRestartInterval, restartWaitTimeout, maxRestartDeferral);
    }

    public TradingOptions withRepriceTolerance(BigDecimal tolerance) {
        return new TradingOptions(defaultMinSwapBtc, defaultMaxSwapBtc, spreadBuffer, tolerance,
                minRestartInterval, restartWaitTimeout, maxRestartDeferral);
    }

    public TradingOptions withMinRestartInterval(Duration interval) {
        return new TradingOptions(defaultMinSwapBtc, defaultMaxSwapBtc, spreadBuffer, repriceTolerance, interval,
                restartWaitTimeout, maxRestartDeferral);
    }

    public TradingOptions withRestartWaitTimeout(Duration timeout) {
        return new TradingOptions(defaultMinSwapBtc, defaultMaxSwapBtc, spreadBuffer, repriceTolerance,
                minRestartInterval, timeout, maxRestartDeferral);
    }

    public TradingOptions withMaxRestartDeferral(Duration deferral) {
        return new TradingOptions(defaultMinSwapBtc, defaultMaxSwapBtc, spreadBuffer, repriceTolerance,
                minRestartInterval, restartWaitTimeout, deferral);
    }
}
