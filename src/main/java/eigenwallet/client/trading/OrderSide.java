package eigenwallet.client.trading;

/**
 * Direction of an order on the XMR/BTC pair.
 *
 * <p>{@code SELL_XMR} runs on your ASB (maker). {@code BUY_XMR} runs through the patched {@code swap} CLI (taker),
 * which takes the cheapest maker at or below your limit.
 */
public enum OrderSide {
    /** Sell XMR, receive BTC. Same trade as buying BTC. Maker side (ASB). */
    SELL_XMR,
    /** Buy XMR, pay BTC. Same trade as selling BTC. Taker side (swap CLI). */
    BUY_XMR
}
