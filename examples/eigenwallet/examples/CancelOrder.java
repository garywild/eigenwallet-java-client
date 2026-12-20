package eigenwallet.examples;

import eigenwallet.client.AsbRpcClient;
import eigenwallet.client.trading.EigenwalletTradingApi;
import eigenwallet.client.trading.Order;

import java.util.List;

/**
 * Cancels all open sell orders: the ASB stops quoting (max_buy_btc = 0) and is restarted. With no open orders it
 * still sets the quote to zero, to be sure. Swaps that already started run to the end.
 *
 * <p>Stop {@link SellXmr} or {@link ResumeOrders} first, so two programs do not change the same order. If a swap
 * has just started, the restart waits (at most 5 minutes) until the taker has locked the BTC.
 */
public final class CancelOrder {

    private CancelOrder() {
    }

    public static void main(String[] args) {
        AsbRpcClient rpc = Setup.rpc();
        try (EigenwalletTradingApi api = Setup.api(rpc)) {
            List<Order> open = api.getOpenOrders();
            if (open.isEmpty()) {
                System.out.println("No open orders; setting the quote to zero anyway.");
                api.stopQuoting();
            }
            for (Order o : open) {
                System.out.println("Cancelled: " + api.cancel(o.getId()));
            }
            System.out.println("Quote now: " + rpc.getCurrentQuote());
            rpc.getSwaps().stream().filter(s -> !s.completed())
                    .forEach(s -> System.out.println("Still running (leave the ASB on): " + s.swapId() + " "
                            + s.state()));
        }
    }
}
