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
 * @param restartWaitTimeout  how long to wait for the ASB RPC after a restart
 */
public record TradingOptions(
        BigDecimal defaultMinSwapBtc,
        BigDecimal defaultMaxSwapBtc,
        BigDecimal spreadBuffer,
        BigDecimal repriceTolerance,
        Duration minRestartInterval,
        Duration restartWaitTimeout) {

    public TradingOptions {
        Objects.requireNonNull(defaultMinSwapBtc);
        Objects.requireNonNull(defaultMaxSwapBtc);
        Objects.requireNonNull(spreadBuffer);
        Objects.requireNonNull(repriceTolerance);
        Objects.requireNonNull(minRestartInterval);
        Objects.requireNonNull(restartWaitTimeout);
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
                Duration.ofMinutes(5));
    }

    public TradingOptions withSwapSize(BigDecimal minBtc, BigDecimal maxBtc) {
        return new TradingOptions(minBtc, maxBtc, spreadBuffer, repriceTolerance, minRestartInterval,
                restartWaitTimeout);
    }

    public TradingOptions withSpreadBuffer(BigDecimal buffer) {
        return new TradingOptions(defaultMinSwapBtc, defaultMaxSwapBtc, buffer, repriceTolerance,
                minRestartInterval, restartWaitTimeout);
    }

    public TradingOptions withRepriceTolerance(BigDecimal tolerance) {
        return new TradingOptions(defaultMinSwapBtc, defaultMaxSwapBtc, spreadBuffer, tolerance,
                minRestartInterval, restartWaitTimeout);
    }

    public TradingOptions withMinRestartInterval(Duration interval) {
        return new TradingOptions(defaultMinSwapBtc, defaultMaxSwapBtc, spreadBuffer, repriceTolerance, interval,
                restartWaitTimeout);
    }

    public TradingOptions withRestartWaitTimeout(Duration timeout) {
        return new TradingOptions(defaultMinSwapBtc, defaultMaxSwapBtc, spreadBuffer, repriceTolerance,
                minRestartInterval, timeout);
    }
}
