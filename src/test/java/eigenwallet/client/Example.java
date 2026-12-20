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
 * Sells 0.5 XMR at 0.0042 BTC/XMR or better through an ASB run by the eigenwallet orchestrator (Docker), then
 * cancels whatever is left after an hour. For an ASB run as a systemd service, see the programs in examples/.
 */
public final class Example {

    private Example() {
    }

    public static void main(String[] args) throws Exception {
        // password from ASB_RPC_PASSWORD_FILE or ASB_RPC_PASSWORD, else asked for (dialog or terminal)
        AsbRpcClient rpc = RpcPassword.connect(URI.create("http://127.0.0.1:9944"));
        // With the eigenwallet orchestrator, config.toml sits next to docker-compose.yml.
        Path orchestratorDir = Path.of("/opt/eigenwallet");
        AsbConfigFile config = new AsbConfigFile(orchestratorDir.resolve("config.toml"));
        AsbRestarter restarter = AsbRestarter.command(List.of("docker", "compose", "-f",
                orchestratorDir.resolve("docker-compose.yml").toString(), "restart", "asb"));
        OrderStore store = new OrderStore(Path.of("eigenwallet-orders.json"));

        try (EigenwalletTradingApi api = new EigenwalletTradingApi(rpc, config, restarter, store)) {
            System.out.println("XMR balance: " + rpc.moneroBalanceXmr().toPlainString());
            System.out.println("Current quote: " + api.getQuote());

            api.addListener(order -> System.out.println("Update: " + order));
            Order order = api.sellXmrExact(new BigDecimal("0.5"), new BigDecimal("0.0042"));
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
