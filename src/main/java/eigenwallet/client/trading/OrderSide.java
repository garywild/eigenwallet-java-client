package eigenwallet.client.trading;

/**
 * Direction of an order on the XMR/BTC pair.
 *
 * <p>eigenwallet only lets the maker (ASB) sell XMR for BTC, so {@code SELL_XMR} (same as buying BTC) is the only
 * side that can be placed through the API.
 */
public enum OrderSide {
    /** Sell XMR, receive BTC. Same trade as buying BTC. */
    SELL_XMR
}
