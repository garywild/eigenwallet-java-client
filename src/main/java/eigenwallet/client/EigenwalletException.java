package eigenwallet.client;

/** Thrown when a call to the ASB, its config or the swap CLI fails. */
public class EigenwalletException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** What kind of failure this is, so callers can retry the temporary ones quietly. */
    public enum Reason {
        /** The ASB's RPC port does not answer: the ASB is not running (or the vault is locked). Temporary. */
        UNREACHABLE,
        /** The ASB answered but refused the password (HTTP 401). */
        UNAUTHORIZED,
        /** The ASB is running but not ready yet, for example its Monero wallet is still syncing. Temporary. */
        NOT_READY,
        /** The ASB returned a JSON-RPC error. */
        RPC_ERROR,
        /** Anything else. */
        OTHER
    }

    /** JSON-RPC error code, or {@code null} when the error did not come from the RPC server. */
    private final Integer rpcCode;
    private final Reason reason;

    public EigenwalletException(String message) {
        this(message, Reason.OTHER, null, null);
    }

    public EigenwalletException(String message, Throwable cause) {
        this(message, Reason.OTHER, null, cause);
    }

    public EigenwalletException(String message, Integer rpcCode, Throwable cause) {
        this(message, rpcCode == null ? Reason.OTHER : Reason.RPC_ERROR, rpcCode, cause);
    }

    public EigenwalletException(String message, Reason reason, Integer rpcCode, Throwable cause) {
        super(message, cause);
        this.reason = reason == null ? Reason.OTHER : reason;
        this.rpcCode = rpcCode;
    }

    public Integer getRpcCode() {
        return rpcCode;
    }

    public Reason getReason() {
        return reason;
    }

    /** {@code true} for failures that usually go away by themselves: ASB restarting or still syncing. */
    public boolean isTemporary() {
        return reason == Reason.UNREACHABLE || reason == Reason.NOT_READY;
    }
}
