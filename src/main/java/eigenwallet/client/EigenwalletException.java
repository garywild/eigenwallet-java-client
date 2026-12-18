package eigenwallet.client;

/** Thrown when a call to the ASB, its config or the swap CLI fails. */
public class EigenwalletException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** JSON-RPC error code, or {@code null} when the error did not come from the RPC server. */
    private final Integer rpcCode;

    public EigenwalletException(String message) {
        this(message, null, null);
    }

    public EigenwalletException(String message, Throwable cause) {
        this(message, null, cause);
    }

    public EigenwalletException(String message, Integer rpcCode, Throwable cause) {
        super(message, cause);
        this.rpcCode = rpcCode;
    }

    public Integer getRpcCode() {
        return rpcCode;
    }
}
