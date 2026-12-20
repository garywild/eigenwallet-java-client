package eigenwallet.examples;

import eigenwallet.client.AsbRpcClient;
import eigenwallet.client.trading.EigenwalletTradingApi;

/** Lists your orders, the ASB's current quote and its unfinished swaps. Changes nothing. */
public final class OpenOrders {

    private OpenOrders() {
    }

    public static void main(String[] args) {
        AsbRpcClient rpc = Setup.rpc();
        try (EigenwalletTradingApi api = Setup.api(rpc)) {
            System.out.println("Quote: " + rpc.getCurrentQuote());
            System.out.println("Orders:");
            api.getOrders().forEach(o -> System.out.println("  " + o));
            System.out.println("Unfinished swaps:");
            rpc.getSwaps().stream().filter(s -> !s.completed())
                    .forEach(s -> System.out.println("  " + s.swapId() + "  " + s.state()));
        }
    }
}
