package eigenwallet.client.trading;

/** Life cycle of an {@link Order}. */
public enum OrderStatus {
    /** Stored, ASB not yet configured. */
    NEW,
    /** The ASB is quoting for this order. */
    OPEN,
    /** The target is reached; the ASB no longer quotes, swaps still in progress are being waited for. */
    COMPLETING,
    /** Done: target reached and all swaps finished. */
    FILLED,
    /** Cancelled; swaps already started still run to the end and are still counted. */
    CANCELLED,
    /** Could not be set up (see the order's message). */
    FAILED
}
