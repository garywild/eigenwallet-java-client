package eigenwallet.client.trading;

import eigenwallet.client.AsbRpcClient;

import java.util.Locale;

/** How an ASB swap counts toward an order. */
public enum SwapOutcome {
    /** Still running; its BTC amount is reserved. */
    PENDING,
    /** Finished and the maker received BTC (redeemed, or punished the taker). */
    FILLED,
    /** Finished without the maker receiving BTC (aborted, refunded). */
    NOT_FILLED;

    /**
     * Classifies a swap by the state text the ASB reports ({@code AliceState}'s display strings in
     * {@code swap-machine/src/alice/mod.rs}).
     */
    public static SwapOutcome of(AsbRpcClient.Swap swap) {
        if (!swap.completed()) {
            return PENDING;
        }
        String state = swap.state() == null ? "" : swap.state().toLowerCase(Locale.ROOT);
        if (state.contains("redeemed") || state.contains("punished")) {
            return FILLED;
        }
        return NOT_FILLED;
    }
}
