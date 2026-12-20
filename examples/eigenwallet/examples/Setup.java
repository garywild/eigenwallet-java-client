package eigenwallet.examples;

import eigenwallet.client.AsbConfigFile;
import eigenwallet.client.AsbRestarter;
import eigenwallet.client.AsbRpcClient;
import eigenwallet.client.RpcPassword;
import eigenwallet.client.TakerCli;
import eigenwallet.client.VaultGuard;
import eigenwallet.client.trading.EigenwalletTradingApi;
import eigenwallet.client.trading.OrderStore;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * The paths and settings shared by the example programs: the layout from {@code deploy/README.md} (ASB as a
 * systemd user service, keys in a gocryptfs vault, patched swap CLI in ~/eigenwallet-mainnet/taker).
 * Change them here once if yours differ.
 */
final class Setup {

    static final Path HOME = Path.of(System.getProperty("user.home"));
    static final URI ASB_RPC = URI.create(env("ASB_RPC_URL", "http://127.0.0.1:9944"));
    /** The ASB version you run; {@code Health} compares it with the latest release. */
    static final String ASB_VERSION = "5.2.0";

    static final Path VAULT = HOME.resolve("eigenwallet-vault");
    static final Path ASB_DATA = HOME.resolve(".local/share/xmr-btc-swap");
    static final Path ASB_CONFIG = HOME.resolve(".config/xmr-btc-swap/asb/mainnet/config.toml");
    /** Orders live in the vault: they hold swap ids and addresses. */
    static final Path ORDERS = VAULT.resolve("orders.json");
    private static final Path OLD_ORDERS = HOME.resolve("eigenwallet-mainnet/orders.json");

    static final Path SWAP_BIN = HOME.resolve("eigenwallet-mainnet/taker/swap");
    static final Path TAKER_DATA = HOME.resolve("eigenwallet-mainnet/taker-data");
    static final List<String> ELECTRUM = List.of(
            "ssl://electrum.blockstream.info:50002",
            "ssl://bitcoin.stackwallet.com:50002",
            "tcp://electrum.eigenwallet.org:22293");

    private Setup() {
    }

    /** Connects to the ASB; asks for the RPC password (dialog in Eclipse) unless it is set in the environment. */
    static AsbRpcClient rpc() {
        return RpcPassword.connect(ASB_RPC);
    }

    static VaultGuard vault() {
        return VaultGuard.gocryptfs(VAULT);
    }

    /** The trading API for your ASB, refusing to trade while the vault is locked. */
    static EigenwalletTradingApi api(AsbRpcClient rpc) {
        if (Files.exists(OLD_ORDERS) && !Files.exists(ORDERS)) {
            throw new IllegalStateException("Your orders are still in " + OLD_ORDERS + ". Move them into the vault "
                    + "first:  mv " + OLD_ORDERS + " " + ORDERS);
        }
        return new EigenwalletTradingApi(rpc, new AsbConfigFile(ASB_CONFIG),
                AsbRestarter.command(List.of("systemctl", "--user", "restart", "asb")), new OrderStore(ORDERS))
                .requireVault(vault(), ASB_DATA);
    }

    /** The patched swap CLI, over Tor (needed to reach makers that only have an onion address). */
    static TakerCli taker() {
        return new TakerCli(SWAP_BIN, false, TAKER_DATA, ELECTRUM, null, true, Duration.ofMinutes(10))
                .withVault(vault());
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }
}
