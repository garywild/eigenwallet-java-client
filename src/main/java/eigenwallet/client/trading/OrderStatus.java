package eigenwallet.client.trading;

/** Life cycle of an {@link Order}. */
public enum OrderStatus {
    /** Stored, ASB not yet configured. */
    NEW,
    /** Maker: the ASB is quoting for this order. Taker: waiting for the BTC deposit and a maker at or below the limit. */
    OPEN,
    /** Maker: target reached, the ASB no longer quotes, running swaps are being waited for. Taker: the swap is running. */
    COMPLETING,
    /** Done: target reached and all swaps finished. */
    FILLED,
    /** Cancelled; swaps already started still run to the end and are still counted. */
    CANCELLED,
    /** Could not be set up (see the order's message). */
    FAILED
}
