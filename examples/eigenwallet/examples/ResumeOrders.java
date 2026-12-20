package eigenwallet.examples;

import eigenwallet.client.trading.EigenwalletTradingApi;
import eigenwallet.client.trading.Order;

import java.time.Duration;

/**
 * Picks up the open orders from orders.json again (for example after a reboot) and keeps them up to date until
 * they are done. Swaps that happened while nothing was running are counted too.
 */
public final class ResumeOrders {

    private ResumeOrders() {
    }

    public static void main(String[] args) throws Exception {
        try (EigenwalletTradingApi api = Setup.api(Setup.rpc())) {
            if (api.getOpenOrders().isEmpty()) {
                System.out.println("No open orders.");
                return;
            }
            api.addListener(o -> System.out.println("Update: " + o));
            api.getOpenOrders().forEach(o -> System.out.println("Open: " + o));
            api.start(Duration.ofMinutes(1));
            waitUntilDone(api);
        }
    }

    static void waitUntilDone(EigenwalletTradingApi api) throws InterruptedException {
        while (api.getOpenOrders().stream().anyMatch(Order::isOpen)) {
            Thread.sleep(60_000);
        }
        api.getOrders().stream().skip(Math.max(0, api.getOrders().size() - 3))
                .forEach(o -> System.out.println("Done: " + o));
    }
}
