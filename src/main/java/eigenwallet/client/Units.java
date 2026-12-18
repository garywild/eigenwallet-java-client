package eigenwallet.client;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Conversions between whole coins and the integer units the ASB uses on the wire. */
public final class Units {

    /** Satoshis per BTC. */
    public static final long SATS_PER_BTC = 100_000_000L;
    /** Piconero per XMR. */
    public static final long PICO_PER_XMR = 1_000_000_000_000L;

    private Units() {
    }

    public static long btcToSats(BigDecimal btc) {
        return btc.movePointRight(8).setScale(0, RoundingMode.DOWN).longValueExact();
    }

    public static BigDecimal satsToBtc(long sats) {
        return BigDecimal.valueOf(sats).movePointLeft(8);
    }

    public static long xmrToPico(BigDecimal xmr) {
        return xmr.movePointRight(12).setScale(0, RoundingMode.DOWN).longValueExact();
    }

    public static BigDecimal picoToXmr(long pico) {
        return BigDecimal.valueOf(pico).movePointLeft(12);
    }
}
