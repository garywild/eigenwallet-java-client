package eigenwallet.examples;

import eigenwallet.client.AsbRpcClient;
import eigenwallet.client.trading.EigenwalletTradingApi;
import eigenwallet.client.trading.Order;

import java.math.BigDecimal;
import java.time.Duration;

/**
 * Sells exactly {@code XMR} XMR through your ASB, never below {@code LIMIT} BTC per XMR (at the market price when
 * that is higher), and keeps the order up to date until it is filled.
 *
 * <p>Keep this running while the order is open. If you stop it, the ASB keeps quoting; start {@link ResumeOrders}
 * to continue, or {@link CancelOrder} to stop.
 *
 * <p>Arguments (optional): {@code <xmr> <limit>}, for example {@code 0.2 0.0077}.
 */
public final class SellXmr {

    static final BigDecimal XMR = new BigDecimal("0.2");
    static final BigDecimal LIMIT = new BigDecimal("0.0077");   // BTC per XMR, the lowest price you accept
    static final BigDecimal MIN_SWAP_BTC = new BigDecimal("0.0005");
    static final BigDecimal MAX_SWAP_BTC = new BigDecimal("0.01");

    private SellXmr() {
    }

    public static void main(String[] args) throws Exception {
        BigDecimal xmr = args.length > 0 ? new BigDecimal(args[0]) : XMR;
        BigDecimal limit = args.length > 1 ? new BigDecimal(args[1]) : LIMIT;

        AsbRpcClient rpc = Setup.rpc();
        BigDecimal balance = rpc.moneroBalanceXmr();
        System.out.println("XMR on the ASB: " + balance.toPlainString());
        if (balance.compareTo(xmr.add(new BigDecimal("0.005"))) < 0) {
            System.out.println("Not enough XMR on the ASB for " + xmr.toPlainString() + " plus fees. Deposit to: "
                    + rpc.moneroAddress());
            return;
        }

        try (EigenwalletTradingApi api = Setup.api(rpc)) {
            api.addListener(o -> System.out.println("Update: " + o));
            Order order = api.sellXmrExact(xmr, limit, MIN_SWAP_BTC, MAX_SWAP_BTC);
            System.out.println("Order placed: " + order.getId());
            api.start(Duration.ofMinutes(1));
            ResumeOrders.waitUntilDone(api);
        }
    }
}
