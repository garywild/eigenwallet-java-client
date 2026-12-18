package eigenwallet.client;

import eigenwallet.client.trading.EigenwalletTradingApi;
import eigenwallet.client.trading.Order;
import eigenwallet.client.trading.OrderStore;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * Sells 0.5 XMR at 0.0042 BTC/XMR or better through an ASB, then cancels whatever is left after an hour.
 * Run it against a testnet ASB first.
 */
public final class Example {

    private Example() {
    }

    public static void main(String[] args) throws Exception {
        AsbRpcClient rpc = new AsbRpcClient(URI.create("http://127.0.0.1:9944"), System.getenv("ASB_RPC_PASSWORD"));
        // With the eigenwallet orchestrator, config.toml sits next to docker-compose.yml.
        Path orchestratorDir = Path.of("/opt/eigenwallet");
        AsbConfigFile config = new AsbConfigFile(orchestratorDir.resolve("config.toml"));
        AsbRestarter restarter = AsbRestarter.command(List.of("docker", "compose", "-f",
                orchestratorDir.resolve("docker-compose.yml").toString(), "restart", "asb"));
        OrderStore store = new OrderStore(Path.of("eigenwallet-orders.json"));

        try (EigenwalletTradingApi api = new EigenwalletTradingApi(rpc, config, restarter, store)) {
            System.out.println("XMR balance: " + Units.picoToXmr(rpc.moneroBalancePico()));
            System.out.println("Current quote: " + api.getQuote());

            api.addListener(order -> System.out.println("Update: " + order));
            Order order = api.sellXmr(new BigDecimal("0.5"), new BigDecimal("0.0042"));
            api.start(Duration.ofSeconds(30));

            Thread.sleep(Duration.ofHours(1).toMillis());

            for (Order open : api.getOpenOrders()) {
                System.out.println("Cancelling " + open);
                api.cancel(open.getId());
            }
            System.out.println("Final: " + api.getOrder(order.getId()).orElseThrow());
        }
    }
}
